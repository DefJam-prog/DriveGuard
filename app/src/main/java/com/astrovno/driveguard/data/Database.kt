package com.astrovno.driveguard.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.*
import com.astrovno.driveguard.domain.*
import javax.inject.Inject
import javax.inject.Singleton

@Entity(tableName = "trips")
data class TripEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val start: Long, val end: Long,
    val seconds: Long, val meters: Double, val maxMps: Float, val demo: Boolean = false,
    val finished: Boolean = false, val interrupted: Boolean = false) {
    fun summary() = TripSummaryUiModel(id, start, end, seconds, meters, maxMps, demo)
}
@Entity(tableName = "track", foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)], indices = [Index("tripId")])
data class TrackPoint(@PrimaryKey(autoGenerate = true) val id: Long = 0, val tripId: Long, val latitude: Double, val longitude: Double, val time: Long)
@Entity(tableName = "events")
data class EventEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val tripId: Long?, val title: String, val time: Long, val source: String, val details: String, val demo: Boolean = false)
@Entity(tableName = "speed_cameras", indices = [Index("expiresAt"), Index(value = ["osmId"], unique = true), Index(value = ["latitude", "longitude"]), Index(value = ["remoteId"], unique = true)])
data class SpeedCameraEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val latitude: Double,
    val longitude: Double,
    /** FIXED or MOBILE. */
    val type: String,
    /** Null means both directions; otherwise compass bearing in degrees. */
    val directionDegrees: Int?,
    val createdAt: Long,
    val expiresAt: Long?,
    /** Posted speed limit in km/h, null when unknown. */
    val speedLimitKmh: Int? = null,
    /** OpenStreetMap node id; null for user-added cameras. */
    val osmId: Long? = null,
    /** True for records imported from the bundled OSM GeoJSON snapshot. */
    val bundledOsm: Boolean = false,
    /** Id on the DriveGuard camera server for shared temporary cameras; null for local-only ones. */
    val remoteId: String? = null,
    /** False for a shared camera that other drivers have not confirmed yet. */
    val verified: Boolean = true,
    /** Hidden after drivers reported that the camera does not exist; kept so OSM refreshes cannot bring it back. */
    val hidden: Boolean = false,
    /** Separate limit for trucks (OSM maxspeed:hgv), km/h; null when there is none. */
    val truckSpeedLimitKmh: Int? = null
)
/** One grid square of cameras on a zoomed-out map. */
data class CameraGridCell(val gy: Long, val gx: Long, val latitude: Double, val longitude: Double, val count: Int)
@Entity(tableName = "truck_restrictions")
data class TruckRestrictionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val latitude: Double,
    val longitude: Double,
    /** BRIDGE_HEIGHT in metres or WEIGHT_LIMIT in tonnes. */
    val type: String,
    val value: Double,
    val createdAt: Long
)
@Entity(tableName = "osm_truck_restrictions", indices = [Index(value = ["osmWayId", "tagKey"], unique = true), Index(value = ["latitude", "longitude"])])
data class OsmTruckRestrictionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val osmWayId: Long,
    val latitude: Double,
    val longitude: Double,
    /** BRIDGE_HEIGHT or WEIGHT_LIMIT; the original OSM tag is retained below. */
    val type: String,
    val tagKey: String,
    val rawValue: String,
    /** Canonical metres or metric tonnes; null when the OSM value cannot be parsed. */
    val value: Double?,
    val roadName: String?,
    val importedAt: Long
)
@Dao interface TripDao {
    @Query("SELECT * FROM trips WHERE finished = 1 ORDER BY start DESC") fun observeTrips(): Flow<List<TripEntity>>
    @Query("SELECT * FROM events ORDER BY time DESC") fun observeEvents(): Flow<List<EventEntity>>
    @Query("SELECT * FROM track WHERE tripId = :id ORDER BY time") fun track(id: Long): Flow<List<TrackPoint>>
    @Insert suspend fun insert(trip: TripEntity): Long
    @Update suspend fun update(trip: TripEntity)
    @Insert suspend fun insert(point: TrackPoint)
    @Insert suspend fun insert(event: EventEntity)
    @Query("DELETE FROM trips WHERE id = :id") suspend fun deleteTrip(id: Long)
    @Query("DELETE FROM events WHERE tripId = :id") suspend fun deleteEvents(id: Long)
    @Query("DELETE FROM trips WHERE finished = 1") suspend fun clearTrips()
    @Query("DELETE FROM events") suspend fun clearEvents()
    @Query("DELETE FROM trips WHERE finished = 1 AND start < :before") suspend fun expireTrips(before: Long)
    @Query("DELETE FROM events WHERE time < :before") suspend fun expireEvents(before: Long)
    @Query("UPDATE trips SET finished = 1, interrupted = 1 WHERE finished = 0") suspend fun recoverInterrupted()
    @Transaction suspend fun delete(id: Long) { deleteEvents(id); deleteTrip(id) }
    @Transaction suspend fun clear() { clearEvents(); clearTrips() }
    @Transaction suspend fun expire(before: Long) { expireEvents(before); expireTrips(before) }
}
@Dao interface SpeedCameraDao {
    /**
     * OSM cameras inside the bounding box (served by the latitude/longitude index) plus all
     * user-added cameras, which are few and stay visible wherever the user is.
     */
    @Query("SELECT * FROM speed_cameras WHERE hidden = 0 AND (osmId IS NOT NULL OR remoteId IS NOT NULL) AND latitude BETWEEN :south AND :north AND longitude BETWEEN :west AND :east " +
        "UNION ALL SELECT * FROM speed_cameras WHERE hidden = 0 AND osmId IS NULL AND remoteId IS NULL")
    fun observeBounds(south: Double, west: Double, north: Double, east: Double): Flow<List<SpeedCameraEntity>>
    /** Number of active cameras in the whole database. */
    @Query("SELECT COUNT(*) FROM speed_cameras WHERE hidden = 0 AND (expiresAt IS NULL OR expiresAt > :now)")
    fun observeActiveCount(now: Long): Flow<Int>
    /** Every active camera inside the map's visible area (no extra user cameras), capped for safety. */
    @Query("SELECT * FROM speed_cameras WHERE hidden = 0 AND latitude BETWEEN :south AND :north AND longitude BETWEEN :west AND :east AND (expiresAt IS NULL OR expiresAt > :now) LIMIT :limit")
    fun observeInBounds(south: Double, west: Double, north: Double, east: Double, now: Long, limit: Int): Flow<List<SpeedCameraEntity>>
    /** Cameras in the visible area aggregated into a grid of [cell]-degree squares, for zoomed-out maps. */
    @Query("SELECT CAST(ROUND(latitude / :cell) AS INTEGER) AS gy, CAST(ROUND(longitude / :cell) AS INTEGER) AS gx, " +
        "AVG(latitude) AS latitude, AVG(longitude) AS longitude, COUNT(*) AS count FROM speed_cameras " +
        "WHERE hidden = 0 AND latitude BETWEEN :south AND :north AND longitude BETWEEN :west AND :east AND (expiresAt IS NULL OR expiresAt > :now) GROUP BY gy, gx")
    fun observeGrid(south: Double, west: Double, north: Double, east: Double, cell: Double, now: Long): Flow<List<CameraGridCell>>
    @Query("SELECT * FROM speed_cameras WHERE hidden = 0 AND (expiresAt IS NULL OR expiresAt > :now) ORDER BY createdAt DESC") suspend fun active(now: Long): List<SpeedCameraEntity>
    @Insert suspend fun insert(camera: SpeedCameraEntity): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertOsm(cameras: List<SpeedCameraEntity>): List<Long>
    @Query("DELETE FROM speed_cameras WHERE osmId IS NOT NULL AND bundledOsm = 0 AND hidden = 0 AND remoteId IS NULL AND (latitude < :south OR latitude > :north OR longitude < :west OR longitude > :east)")
    suspend fun trimOsmCache(south: Double, west: Double, north: Double, east: Double)
    @Query("DELETE FROM speed_cameras WHERE id = :id") suspend fun delete(id: Long)
    @Query("DELETE FROM speed_cameras WHERE bundledOsm = 1 AND remoteId IS NULL AND hidden = 0") suspend fun deleteBundledForReimport()
    @Query("DELETE FROM speed_cameras WHERE expiresAt IS NOT NULL AND expiresAt <= :now") suspend fun expire(now: Long)
    @Query("UPDATE speed_cameras SET expiresAt = :expiresAt WHERE id = :id AND type = 'MOBILE'") suspend fun confirm(id: Long, expiresAt: Long): Int
    @Query("SELECT * FROM speed_cameras WHERE id = :id LIMIT 1") suspend fun find(id: Long): SpeedCameraEntity?
    @Query("UPDATE speed_cameras SET latitude = :latitude, longitude = :longitude WHERE id = :id") suspend fun move(id: Long, latitude: Double, longitude: Double): Int
    @Query("UPDATE speed_cameras SET type = :type, directionDegrees = :directionDegrees, speedLimitKmh = :speedLimitKmh, expiresAt = :expiresAt WHERE id = :id")
    suspend fun updateDetails(id: Long, type: String, directionDegrees: Int?, speedLimitKmh: Int?, expiresAt: Long?): Int
    @Query("SELECT * FROM speed_cameras WHERE remoteId = :remoteId LIMIT 1") suspend fun findRemote(remoteId: String): SpeedCameraEntity?
    @Query("UPDATE speed_cameras SET remoteId = :remoteId WHERE id = :id") suspend fun setRemoteId(id: Long, remoteId: String): Int
    @Query("DELETE FROM speed_cameras WHERE remoteId = :remoteId") suspend fun deleteRemote(remoteId: String)
    @Query("UPDATE speed_cameras SET latitude = :latitude, longitude = :longitude, directionDegrees = :directionDegrees, " +
        "speedLimitKmh = :speedLimitKmh, expiresAt = :expiresAt, verified = :verified WHERE remoteId = :remoteId")
    suspend fun updateRemote(remoteId: String, latitude: Double, longitude: Double, directionDegrees: Int?, speedLimitKmh: Int?, expiresAt: Long?, verified: Boolean): Int
    @Query("SELECT * FROM speed_cameras WHERE osmId = :osmId LIMIT 1") suspend fun findOsm(osmId: Long): SpeedCameraEntity?
    /** Links an OSM camera to its review on the server. */
    @Query("UPDATE speed_cameras SET remoteId = :remoteId, verified = :verified, hidden = :hidden WHERE osmId = :osmId")
    suspend fun setOsmReview(osmId: Long, remoteId: String, verified: Boolean, hidden: Boolean): Int
    /** The review of an OSM camera ended: it is a normal OSM camera again. */
    @Query("UPDATE speed_cameras SET remoteId = NULL, verified = 1, hidden = 0 WHERE remoteId = :remoteId AND osmId IS NOT NULL")
    suspend fun clearOsmReview(remoteId: String): Int
    @Query("UPDATE speed_cameras SET hidden = 1 WHERE id = :id") suspend fun hide(id: Long)
    @Query("SELECT * FROM speed_cameras WHERE hidden = 0 AND latitude BETWEEN :south AND :north AND longitude BETWEEN :west AND :east AND (expiresAt IS NULL OR expiresAt > :now)")
    suspend fun near(south: Double, west: Double, north: Double, east: Double, now: Long): List<SpeedCameraEntity>
    @Query("UPDATE speed_cameras SET verified = 1, expiresAt = MAX(COALESCE(expiresAt, 0), :expiresAt) WHERE id = :id") suspend fun markVerified(id: Long, expiresAt: Long)
}
@Dao interface TruckRestrictionDao {
    @Query("SELECT * FROM truck_restrictions ORDER BY createdAt DESC") fun observeAll(): Flow<List<TruckRestrictionEntity>>
    @Insert suspend fun insert(restriction: TruckRestrictionEntity): Long
    @Query("DELETE FROM truck_restrictions WHERE id = :id") suspend fun delete(id: Long)
    @Query("UPDATE truck_restrictions SET latitude = :latitude, longitude = :longitude WHERE id = :id") suspend fun move(id: Long, latitude: Double, longitude: Double): Int
    @Query("UPDATE truck_restrictions SET value = :value WHERE id = :id") suspend fun updateValue(id: Long, value: Double): Int
}
@Dao interface OsmTruckRestrictionDao {
    @Query("SELECT * FROM osm_truck_restrictions WHERE latitude BETWEEN :south AND :north AND longitude BETWEEN :west AND :east ORDER BY id")
    fun observeBounds(south: Double, west: Double, north: Double, east: Double): Flow<List<OsmTruckRestrictionEntity>>
    @Query("SELECT * FROM osm_truck_restrictions WHERE latitude BETWEEN :south AND :north AND longitude BETWEEN :west AND :east ORDER BY id")
    suspend fun bounds(south: Double, west: Double, north: Double, east: Double): List<OsmTruckRestrictionEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertAll(rows: List<OsmTruckRestrictionEntity>): List<Long>
    @Query("SELECT COUNT(*) FROM osm_truck_restrictions") suspend fun count(): Int
    @Query("DELETE FROM osm_truck_restrictions") suspend fun clearAll()
}
@Database(entities = [TripEntity::class, TrackPoint::class, EventEntity::class, SpeedCameraEntity::class, TruckRestrictionEntity::class, OsmTruckRestrictionEntity::class], version = 14, exportSchema = true)
abstract class DriveGuardDatabase : RoomDatabase() { abstract fun trips(): TripDao; abstract fun cameras(): SpeedCameraDao; abstract fun truckRestrictions(): TruckRestrictionDao; abstract fun osmTruckRestrictions(): OsmTruckRestrictionDao }
@Singleton class HistoryRepository @Inject constructor(val dao: TripDao) {
    val trips = dao.observeTrips()
    val events = dao.observeEvents()
    suspend fun delete(id: Long) = dao.delete(id)
    suspend fun clear() = dao.clear()
}
/** Offline packages need a provider explicitly permitting downloads. No bulk tile requests. */
data class OfflineRegion(val id: String, val name: String, val bytes: Long, val version: String, val updatedAt: Long, val progress: Float, val error: String?)
interface OfflineMapRepository { val regions: Flow<List<OfflineRegion>> }
class UnconfiguredOfflineMapRepository : OfflineMapRepository { override val regions = kotlinx.coroutines.flow.flowOf(emptyList<OfflineRegion>()) }

/** Parses numeric OSM clearance and weight values into metres and metric tonnes. */
object OsmRestrictionValue {
    fun parse(raw: String, type: TruckRestrictionKind): Double? {
        val s = raw.trim().lowercase().replace(',', '.')
        if (s.isBlank() || s in setOf("none", "unsigned", "default", "unknown", "no")) return null
        if (type == TruckRestrictionKind.BRIDGE_HEIGHT) {
            val feetInches = Regex("^(\\d+(?:\\.\\d+)?)\\s*'\\s*(\\d+(?:\\.\\d+)?)?\\s*(?:\\\"|in)?").find(s)
            if (feetInches != null) {
                val ft = feetInches.groupValues[1].toDoubleOrNull() ?: return null
                val inch = feetInches.groupValues.getOrNull(2)?.toDoubleOrNull() ?: 0.0
                return (ft * 0.3048 + inch * 0.0254).takeIf { it > 0 }
            }
            val number = Regex("[-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)").find(s)?.value?.toDoubleOrNull() ?: return null
            return when {
                "ft" in s || "feet" in s -> number * 0.3048
                "in" in s || "inch" in s || "\\\"" in s -> number * 0.0254
                else -> number
            }.takeIf { it > 0 }
        }
        val number = Regex("[-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)").find(s)?.value?.toDoubleOrNull() ?: return null
        return when {
            "lbs" in s || "lb" in s -> number * 0.00045359237
            "st" in s -> number * 0.90718474
            "lt" in s -> number * 1.01604691
            "kg" in s -> number / 1000.0
            else -> number
        }.takeIf { it > 0 }
    }
}

/** Keep only static, broadly applicable German truck signs in the bundled offline package. */
object OsmTruckRestrictionFilter {
    private val heightKeys = setOf("maxheight", "maxheight:hgv", "maxheight:hgv:signed", "maxheight:signed", "maxheight:physical")
    private val weightKeys = setOf("maxweight", "maxweight:hgv", "maxweight:signed", "maxweightrating", "maxweightrating:hgv")

    fun accepts(kind: TruckRestrictionKind, tagKey: String, value: Double?): Boolean {
        val numeric = value ?: return false
        if (tagKey.contains("conditional", ignoreCase = true)) return false
        return when (kind) {
            TruckRestrictionKind.BRIDGE_HEIGHT -> tagKey in heightKeys && numeric in 3.0..3.9
            TruckRestrictionKind.WEIGHT_LIMIT -> tagKey in weightKeys && kotlin.math.abs(numeric - 16.0) < 0.000001
        }
    }
}

@Singleton class OsmTruckRestrictionRepository @Inject constructor(
    private val dao: OsmTruckRestrictionDao,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context
) {
    fun around(latitude: Double, longitude: Double, radiusMeters: Double): Flow<List<OsmTruckRestrictionEntity>> {
        val bounds = bounds(latitude, longitude, radiusMeters)
        return dao.observeBounds(bounds.south, bounds.west, bounds.north, bounds.east)
    }
    suspend fun nearby(latitude: Double, longitude: Double, radiusMeters: Double): List<OsmTruckRestrictionEntity> {
        val bounds = bounds(latitude, longitude, radiusMeters)
        return dao.bounds(bounds.south, bounds.west, bounds.north, bounds.east)
    }
    private fun bounds(latitude: Double, longitude: Double, radiusMeters: Double): RestrictionBounds {
        val latDelta = radiusMeters / 111_320.0
        val lonDelta = radiusMeters / (111_320.0 * kotlin.math.abs(kotlin.math.cos(Math.toRadians(latitude))).coerceAtLeast(0.1))
        return RestrictionBounds(
            south = (latitude - latDelta).coerceAtLeast(-90.0),
            north = (latitude + latDelta).coerceAtMost(90.0),
            west = (longitude - lonDelta).coerceAtLeast(-180.0),
            east = (longitude + lonDelta).coerceAtMost(180.0)
        )
    }
    private data class RestrictionBounds(val south: Double, val west: Double, val north: Double, val east: Double)
    private val importScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    init { importScope.launch { importBundledSnapshotOnce() } }

    private suspend fun importBundledSnapshotOnce() = withContext(Dispatchers.IO) {
        if (runCatching { appContext.assets.open(OSM_TRUCK_RESTRICTIONS_ASSET).close() }.isFailure) return@withContext
        val prefs = appContext.getSharedPreferences("osm_truck_restriction_snapshot", android.content.Context.MODE_PRIVATE)
        val snapshotVersion = "osm-de-filtered-20261124-v2"
        if (prefs.getString("snapshot_version", null) == snapshotVersion) return@withContext
        try {
            // Replace the previous broad snapshot/cache so out-of-filter records cannot linger.
            dao.clearAll()
            val timestamp = System.currentTimeMillis()
            val batch = ArrayList<OsmTruckRestrictionEntity>(500)
            var sawFeatures = false
            android.util.JsonReader(java.io.InputStreamReader(appContext.assets.open(OSM_TRUCK_RESTRICTIONS_ASSET), Charsets.UTF_8)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "features" -> {
                            sawFeatures = true
                            reader.beginArray()
                            while (reader.hasNext()) {
                                var osmWayId = -1L
                                var type = ""
                                var tagKey = ""
                                var rawValue = ""
                                var roadName: String? = null
                                var lon = Double.NaN
                                var lat = Double.NaN
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "properties" -> {
                                            reader.beginObject()
                                            while (reader.hasNext()) {
                                                when (reader.nextName()) {
                                                    "osmWayId" -> osmWayId = reader.nextLong()
                                                    "restrictionType" -> type = reader.nextString()
                                                    "tagKey" -> tagKey = reader.nextString()
                                                    "rawValue" -> rawValue = reader.nextString()
                                                    "roadName" -> roadName = if (reader.peek() == android.util.JsonToken.NULL) { reader.nextNull(); null } else reader.nextString()
                                                    else -> reader.skipValue()
                                                }
                                            }
                                            reader.endObject()
                                        }
                                        "geometry" -> {
                                            reader.beginObject()
                                            while (reader.hasNext()) {
                                                if (reader.nextName() == "coordinates") {
                                                    reader.beginArray()
                                                    if (reader.hasNext()) lon = reader.nextDouble()
                                                    if (reader.hasNext()) lat = reader.nextDouble()
                                                    while (reader.hasNext()) reader.skipValue()
                                                    reader.endArray()
                                                } else reader.skipValue()
                                            }
                                            reader.endObject()
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                                val kind = runCatching { TruckRestrictionKind.valueOf(type) }.getOrNull()
                                if (osmWayId > 0L && kind != null && tagKey.isNotBlank() && rawValue.isNotBlank() &&
                                    lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) {
                                    val parsedValue = OsmRestrictionValue.parse(rawValue, kind)
                                    if (!OsmTruckRestrictionFilter.accepts(kind, tagKey, parsedValue)) continue
                                    batch += OsmTruckRestrictionEntity(osmWayId = osmWayId, latitude = lat, longitude = lon,
                                        type = kind.name, tagKey = tagKey, rawValue = rawValue,
                                        value = parsedValue, roadName = roadName, importedAt = timestamp)
                                    if (batch.size >= 500) { dao.insertAll(batch.toList()); batch.clear() }
                                }
                            }
                            reader.endArray()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            check(sawFeatures) { "OSM restriction GeoJSON has no features array" }
            if (batch.isNotEmpty()) dao.insertAll(batch.toList())
            prefs.edit().putString("snapshot_version", snapshotVersion).putInt("record_count", dao.count()).commit()
        } catch (failure: Exception) {
            android.util.Log.e("DriveGuard", "Could not import bundled OSM truck restriction snapshot", failure)
        }
    }
    private fun distanceMeters(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val result = FloatArray(1)
        android.location.Location.distanceBetween(aLat, aLon, bLat, bLon, result)
        return result[0].toDouble()
    }
    companion object {
        const val OSM_TRUCK_RESTRICTIONS_ASSET = "osm-truck-restrictions.geojson"
    }
}

@Singleton class TruckRestrictionRepository @Inject constructor(private val dao: TruckRestrictionDao) {
    val restrictions = dao.observeAll()
    suspend fun add(latitude: Double, longitude: Double, type: TruckRestrictionKind, value: Double): Long {
        require(value.isFinite() && value > 0)
        val maximum = if (type == TruckRestrictionKind.BRIDGE_HEIGHT) 10.0 else 100.0
        require(value <= maximum)
        return dao.insert(TruckRestrictionEntity(latitude = latitude, longitude = longitude, type = type.name, value = value, createdAt = System.currentTimeMillis()))
    }
    suspend fun delete(id: Long) = dao.delete(id)
    suspend fun move(id: Long, latitude: Double, longitude: Double) {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        require(dao.move(id, latitude, longitude) == 1)
    }
    suspend fun updateValue(id: Long, type: TruckRestrictionKind, value: Double) {
        require(value.isFinite() && value > 0 && value <= if (type == TruckRestrictionKind.BRIDGE_HEIGHT) 10.0 else 100.0)
        require(dao.updateValue(id, value) == 1)
    }
}

/**
 * Turns a stream of positions into camera query centres: a new centre is emitted only after
 * moving more than [SpeedCameraRepository.AROUND_REFRESH_DISTANCE_M] from the previous one,
 * so the ±5 km bounding-box query is not re-run on every GPS fix.
 */
fun kotlinx.coroutines.flow.Flow<Pair<Double, Double>>.cameraQueryCentres(): kotlinx.coroutines.flow.Flow<Pair<Double, Double>> =
    scan<Pair<Double, Double>, Pair<Double, Double>?>(null) { anchor, point ->
        if (anchor == null) return@scan point
        val moved = FloatArray(1)
        android.location.Location.distanceBetween(anchor.first, anchor.second, point.first, point.second, moved)
        if (moved[0] > SpeedCameraRepository.AROUND_REFRESH_DISTANCE_M) point else anchor
    }.filterNotNull().distinctUntilChanged()

@Singleton class SpeedCameraRepository @Inject constructor(
    private val dao: SpeedCameraDao,
    private val sync: CameraSyncClient,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context
) {
    /** Cameras within a square of ±[radiusMeters] around the point, plus user-added cameras. */
    fun around(latitude: Double, longitude: Double, radiusMeters: Double = AROUND_RADIUS_M): Flow<List<SpeedCameraEntity>> {
        val latDelta = radiusMeters / 111_320.0
        val lonDelta = radiusMeters / (111_320.0 * kotlin.math.abs(kotlin.math.cos(Math.toRadians(latitude))).coerceAtLeast(0.1))
        return dao.observeBounds(
            south = (latitude - latDelta).coerceAtLeast(-90.0),
            west = (longitude - lonDelta).coerceAtLeast(-180.0),
            north = (latitude + latDelta).coerceAtMost(90.0),
            east = (longitude + lonDelta).coerceAtMost(180.0)
        )
    }
    /** Total number of active cameras in the database (not only the nearby ones). */
    val activeCount: Flow<Int> = dao.observeActiveCount(System.currentTimeMillis())
    fun inBounds(south: Double, west: Double, north: Double, east: Double, limit: Int) =
        dao.observeInBounds(south, west, north, east, System.currentTimeMillis(), limit)
    fun grid(south: Double, west: Double, north: Double, east: Double, cell: Double) =
        dao.observeGrid(south, west, north, east, cell, System.currentTimeMillis())
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = okhttp3.OkHttpClient.Builder()
        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    private var lastOsmSyncAt = 0L
    private var lastOsmSyncLat: Double? = null
    private var lastOsmSyncLon: Double? = null
    init {
        cleanupScope.launch { importBundledOsmSnapshotOnce() }
        cleanupScope.launch {
            while (isActive) {
                runCatching { dao.expire(System.currentTimeMillis()) }
                delay(60_000)
            }
        }
    }
    private suspend fun importBundledOsmSnapshotOnce() = withContext(Dispatchers.IO) {
        val prefs = contextPrefs()
        // Bump when the snapshot or its parsing changes (v2: country speed codes, mph, ranges).
        val snapshotVersion = "2026-11-25T13:09:00Z+maxspeed-v3-hgv"
        if (prefs.getString("snapshot_version", null) == snapshotVersion) return@withContext
        try {
            // Re-import bundled rows so their fields are parsed again; keep ones under review or hidden.
            if (prefs.getString("snapshot_version", null) != null) dao.deleteBundledForReimport()
            // Stream the 16 MB snapshot instead of loading it into a String/JSONObject tree.
            val timestamp = System.currentTimeMillis()
            val batch = ArrayList<SpeedCameraEntity>(OSM_IMPORT_BATCH_SIZE)
            var imported = 0
            var sawFeatures = false
            android.util.JsonReader(java.io.InputStreamReader(appContext.assets.open(OSM_SNAPSHOT_ASSET), Charsets.UTF_8)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() != "features") { reader.skipValue(); continue }
                    sawFeatures = true
                    reader.beginArray()
                    while (reader.hasNext()) {
                        var featureId: String? = null
                        var propertyId: String? = null
                        var highway: String? = null
                        var maxspeed: String? = null
                        var maxspeedHgv: String? = null
                        var direction: String? = null
                        var lon = Double.NaN
                        var lat = Double.NaN
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "id" -> featureId = reader.nextPrimitiveOrNull()
                                "properties" -> if (reader.peek() != android.util.JsonToken.BEGIN_OBJECT) reader.skipValue() else {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "@id" -> propertyId = reader.nextPrimitiveOrNull()
                                            "highway" -> highway = reader.nextPrimitiveOrNull()
                                            "maxspeed" -> maxspeed = reader.nextPrimitiveOrNull()
                                            "maxspeed:hgv" -> maxspeedHgv = reader.nextPrimitiveOrNull()
                                            "direction" -> direction = reader.nextPrimitiveOrNull()
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                }
                                "geometry" -> if (reader.peek() != android.util.JsonToken.BEGIN_OBJECT) reader.skipValue() else {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        if (reader.nextName() == "coordinates" && reader.peek() == android.util.JsonToken.BEGIN_ARRAY) {
                                            reader.beginArray()
                                            if (reader.hasNext() && reader.peek() == android.util.JsonToken.NUMBER) lon = reader.nextDouble()
                                            if (reader.hasNext() && reader.peek() == android.util.JsonToken.NUMBER) lat = reader.nextDouble()
                                            while (reader.hasNext()) reader.skipValue()
                                            reader.endArray()
                                        } else reader.skipValue()
                                    }
                                    reader.endObject()
                                }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        if (highway != "speed_camera") continue
                        val osmId = (propertyId ?: featureId)?.substringAfterLast('/')?.toLongOrNull()?.takeIf { it > 0L } ?: continue
                        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
                        val speed = MaxSpeed.parse(maxspeed)
                        batch += SpeedCameraEntity(latitude = lat, longitude = lon, type = "FIXED", directionDegrees = parseOsmDirection(direction.orEmpty()),
                            createdAt = timestamp, expiresAt = null, speedLimitKmh = speed, osmId = osmId, bundledOsm = true,
                            truckSpeedLimitKmh = MaxSpeed.parse(maxspeedHgv))
                        if (batch.size >= OSM_IMPORT_BATCH_SIZE) {
                            dao.insertOsm(batch.toList())
                            imported += batch.size
                            batch.clear()
                        }
                    }
                    reader.endArray()
                }
                reader.endObject()
            }
            check(sawFeatures) { "OSM GeoJSON has no features array" }
            if (batch.isNotEmpty()) {
                dao.insertOsm(batch.toList())
                imported += batch.size
            }
            prefs.edit().putString("snapshot_version", snapshotVersion).putInt("imported_count", imported).commit()
        } catch (failure: Exception) {
            android.util.Log.e("DriveGuard", "Could not import bundled OSM camera snapshot", failure)
        }
    }
    /** Reads a string or number as text; null/booleans/objects yield null (and are consumed). */
    private fun android.util.JsonReader.nextPrimitiveOrNull(): String? = when (peek()) {
        android.util.JsonToken.STRING, android.util.JsonToken.NUMBER -> nextString()
        else -> { skipValue(); null }
    }
    private fun contextPrefs() =appContext.getSharedPreferences("osm_camera_snapshot", android.content.Context.MODE_PRIVATE)
    /** Refresh nearby OSM records without polling the public API on every GPS fix. */
    suspend fun syncOsmNear(latitude: Double, longitude: Double) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val oldLat = lastOsmSyncLat
        val oldLon = lastOsmSyncLon
        if (lastOsmSyncAt > 0L && oldLat != null && oldLon != null) {
            val moved = FloatArray(1)
            android.location.Location.distanceBetween(oldLat, oldLon, latitude, longitude, moved)
            if (now - lastOsmSyncAt < OSM_MIN_SYNC_INTERVAL_MS || moved[0] < OSM_MIN_SYNC_DISTANCE_M) return@withContext
        }
        // Throttle retries too, so an API outage does not trigger one request per GPS fix.
        lastOsmSyncAt = now
        lastOsmSyncLat = latitude
        lastOsmSyncLon = longitude
        val latDelta = OSM_QUERY_RADIUS_M / 111_000.0
        val lonScale = kotlin.math.max(0.2, kotlin.math.abs(kotlin.math.cos(Math.toRadians(latitude))))
        val lonDelta = OSM_QUERY_RADIUS_M / (111_000.0 * lonScale)
        val south = (latitude - latDelta).coerceAtLeast(-90.0)
        val north = (latitude + latDelta).coerceAtMost(90.0)
        val west = (longitude - lonDelta).coerceAtLeast(-180.0)
        val east = (longitude + lonDelta).coerceAtMost(180.0)
        val query = "[out:json][timeout:25];node[\"highway\"=\"speed_camera\"]($south,$west,$north,$east);out body;"
        val request = okhttp3.Request.Builder()
            .url(OVERPASS_ENDPOINT)
            .header("User-Agent", "DriveGuard/1.0 (OpenStreetMap camera lookup)")
            .post(okhttp3.FormBody.Builder().add("data", query).build())
            .build()
        val response = http.newCall(request).execute()
        val payload = response.use {
            check(it.isSuccessful) { "Overpass HTTP ${it.code}" }
            it.body?.string() ?: error("Empty Overpass response")
        }
        val elements = org.json.JSONObject(payload).optJSONArray("elements") ?: org.json.JSONArray()
        val timestamp = System.currentTimeMillis()
        val batch = ArrayList<SpeedCameraEntity>(elements.length())
        for (i in 0 until elements.length()) {
            val element = elements.optJSONObject(i) ?: continue
            if (element.optString("type") != "node") continue
            val id = element.optLong("id", -1L).takeIf { it > 0L } ?: continue
            val lat = element.optDouble("lat", Double.NaN)
            val lon = element.optDouble("lon", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
            val tags = element.optJSONObject("tags") ?: org.json.JSONObject()
            val speed = MaxSpeed.parse(tags.optString("maxspeed"))
            val direction = parseOsmDirection(tags.optString("direction"))
            batch += SpeedCameraEntity(latitude = lat, longitude = lon, type = "FIXED", directionDegrees = direction,
                createdAt = timestamp, expiresAt = null, speedLimitKmh = speed, osmId = id,
                truckSpeedLimitKmh = MaxSpeed.parse(tags.optString("maxspeed:hgv")))
        }
        if (batch.isNotEmpty()) dao.insertOsm(batch)
        val cacheLatDelta = 30_000.0 / 111_000.0
        val cacheLonDelta = 30_000.0 / (111_000.0 * lonScale)
        dao.trimOsmCache(
            (latitude - cacheLatDelta).coerceAtLeast(-90.0),
            (longitude - cacheLonDelta).coerceAtLeast(-180.0),
            (latitude + cacheLatDelta).coerceAtMost(90.0),
            (longitude + cacheLonDelta).coerceAtMost(180.0)
        )
    }
    private fun parseOsmDirection(raw: String): Int? {
        raw.trim().toIntOrNull()?.let { return it.takeIf { degrees -> degrees in 0..359 } }
        return when (raw.trim().lowercase()) {
            "n", "north" -> 0
            "ne", "northeast" -> 45
            "e", "east" -> 90
            "se", "southeast" -> 135
            "s", "south" -> 180
            "sw", "southwest" -> 225
            "w", "west" -> 270
            "nw", "northwest" -> 315
            else -> null
        }
    }
    /**
     * Saves a camera locally and, when [shareFrom] (the phone's own position, which the server
     * checks against the camera point) is given, shares it with other drivers. Mobile cameras are
     * public after confirmations and last 6 h; fixed ones are public at once and stay under review
     * until five other drivers confirm them.
     */
    suspend fun add(latitude: Double, longitude: Double, type: String, directionDegrees: Int?, speedLimitKmh: Int?,
                    shareFrom: Pair<Double, Double>? = null, shareHeading: Int? = null): Long {
        require(type == "FIXED" || type == "MOBILE")
        require(speedLimitKmh == null || speedLimitKmh in 10..200)
        val now = System.currentTimeMillis()
        dao.expire(now)
        val id = dao.insert(SpeedCameraEntity(latitude = latitude, longitude = longitude, type = type,
            directionDegrees = directionDegrees, createdAt = now, speedLimitKmh = speedLimitKmh,
            expiresAt = if (type == "MOBILE") now + MOBILE_TTL_MS else null))
        if (shareFrom != null) cleanupScope.launch {
            runCatching {
                val remote = sync.report(type, latitude, longitude, directionDegrees, speedLimitKmh, shareFrom.first, shareFrom.second, shareHeading)
                // The server may merge the report into a camera we already have from sync.
                if (dao.findRemote(remote.id) != null) dao.delete(id) else dao.setRemoteId(id, remote.id)
            }.onFailure { android.util.Log.w("DriveGuard", "Camera report not shared", it) }
        }
        return id
    }

    /** The driver's answer to "is this camera still there?". */
    suspend fun confirmCamera(id: Long, present: Boolean, shareFrom: Pair<Double, Double>? = null) {
        val camera = dao.find(id) ?: return
        val remoteId = camera.remoteId
        // Only mobile cameras and shared cameras under review are ever asked about.
        if (camera.type != "MOBILE" && remoteId == null) return
        if (remoteId != null) {
            sync.rememberAnswer(remoteId, present)
            if (shareFrom != null) cleanupScope.launch {
                runCatching { sync.vote(remoteId, present, shareFrom.first, shareFrom.second) }
                    .onFailure { android.util.Log.w("DriveGuard", "Camera vote not shared", it) }
            }
        }
        when {
            present && camera.type == "MOBILE" -> dao.markVerified(id, System.currentTimeMillis() + MOBILE_TTL_MS)
            present -> dao.markVerified(id, 0L)
            // An OSM camera is hidden, not deleted, so OSM refreshes cannot bring it back.
            camera.osmId != null -> dao.hide(id)
            else -> dao.delete(id)
        }
    }

    enum class MissingReport { NOT_FOUND, SHARED, LOCAL_ONLY }
    /**
     * "Report a camera that does not exist": the nearest camera within [MISSING_REPORT_RADIUS_M]
     * of the point is hidden for this driver and sent to review, where other drivers are asked.
     */
    suspend fun reportMissing(latitude: Double, longitude: Double, shareFrom: Pair<Double, Double>?): MissingReport = withContext(Dispatchers.IO) {
        val latDelta = MISSING_REPORT_RADIUS_M / 111_320.0
        val lonDelta = MISSING_REPORT_RADIUS_M / (111_320.0 * kotlin.math.abs(kotlin.math.cos(Math.toRadians(latitude))).coerceAtLeast(0.1))
        val distance = FloatArray(1)
        val camera = dao.near(latitude - latDelta, longitude - lonDelta, latitude + latDelta, longitude + lonDelta, System.currentTimeMillis())
            .map { c -> android.location.Location.distanceBetween(latitude, longitude, c.latitude, c.longitude, distance); c to distance[0] }
            .filter { it.second <= MISSING_REPORT_RADIUS_M }
            .minByOrNull { it.second }?.first ?: return@withContext MissingReport.NOT_FOUND
        val remoteId = camera.remoteId
        val osmId = camera.osmId
        var shared = false
        if (shareFrom != null) {
            shared = runCatching {
                when {
                    osmId != null -> sync.dispute(osmId, camera.latitude, camera.longitude, shareFrom.first, shareFrom.second)
                        .also { sync.rememberAnswer(it.id, false) }
                    remoteId != null -> sync.vote(remoteId, false, shareFrom.first, shareFrom.second)
                    else -> null
                } != null
            }.onFailure { android.util.Log.w("DriveGuard", "Missing-camera report not shared", it) }.getOrDefault(false)
        }
        remoteId?.let { sync.rememberAnswer(it, false) }
        if (osmId != null) dao.hide(camera.id) else dao.delete(camera.id)
        if (shared) MissingReport.SHARED else MissingReport.LOCAL_ONLY
    }

    private val syncLock = kotlinx.coroutines.sync.Mutex()
    /**
     * Pulls shared cameras: the public ones of the surrounding region (incremental, by cursor)
     * and the unconfirmed mobile ones close to the driver so they can be confirmed.
     */
    suspend fun syncShared(latitude: Double, longitude: Double) = withContext(Dispatchers.IO) {
        if (!syncLock.tryLock()) return@withContext
        try {
            val area = CameraSyncProtocol.syncArea(latitude, longitude)
            // A new region starts from scratch: older cameras there were never downloaded.
            var since = if (sync.cursorArea == area.key) sync.cursor else 0L
            for (page in 0 until 5) {
                val result = sync.changes(since, area)
                result.cameras.forEach { applyRemote(it) }
                since = result.cursor
                sync.cursorArea = area.key
                sync.cursor = since
                if (!result.more) break
            }
            sync.pending(latitude, longitude).forEach { applyRemote(it) }
        } finally { syncLock.unlock() }
    }

    private suspend fun applyRemote(remote: RemoteCamera) {
        val now = System.currentTimeMillis()
        val answer = sync.answer(remote.id)
        if (remote.type == "OSM") {
            val osmId = remote.osmId ?: return
            // Review closed or expired: the OSM camera is a normal camera again.
            if (remote.deleted || remote.expiresAt <= now) { dao.clearOsmReview(remote.id); return }
            dao.findOsm(osmId) ?: return
            // Asked on every pass while the review is open; hidden when the review hid it or we said it is gone.
            dao.setOsmReview(osmId, remote.id, verified = false, hidden = remote.hidden || answer == false)
            return
        }
        if (remote.deleted || remote.hidden || remote.expiresAt <= now) { dao.deleteRemote(remote.id); return }
        if (answer == false) return
        if (!remote.latitude.isFinite() || remote.latitude !in -90.0..90.0 || remote.longitude !in -180.0..180.0) return
        val direction = remote.directionDegrees?.takeIf { it in 0..359 }
        val speed = remote.speedLimitKmh?.takeIf { it in 10..200 }
        val fixed = remote.type == "FIXED"
        // Drivers (the reporter too) are asked on every pass until the camera is settled: a fixed one
        // permanent and undisputed, a mobile one confirmed by enough other drivers. The server counts
        // repeat answers from one device once.
        val verified = if (fixed) remote.permanent && remote.denials == 0 else remote.verified
        val expiresAt = if (fixed && remote.permanent) null else remote.expiresAt
        val existing = dao.findRemote(remote.id)
        if (existing != null) {
            dao.updateRemote(remote.id, remote.latitude, remote.longitude, direction, speed, expiresAt, verified)
        } else {
            dao.insertOsm(listOf(SpeedCameraEntity(latitude = remote.latitude, longitude = remote.longitude,
                type = if (fixed) "FIXED" else "MOBILE", directionDegrees = direction, createdAt = remote.createdAt,
                expiresAt = expiresAt, speedLimitKmh = speed, remoteId = remote.id, verified = verified)))
        }
    }
    suspend fun delete(id: Long) = dao.delete(id)
    suspend fun move(id: Long, latitude: Double, longitude: Double) {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        require(dao.move(id, latitude, longitude) == 1)
    }
    suspend fun updateDetails(id: Long, type: CameraKind, directionDegrees: Int?, speedLimitKmh: Int?) {
        require(directionDegrees == null || directionDegrees in 0..359)
        require(speedLimitKmh == null || speedLimitKmh in 10..200)
        val current = dao.find(id) ?: error("Camera not found")
        val expiresAt = when (type) {
            CameraKind.FIXED -> null
            CameraKind.MOBILE -> if (current.type == CameraKind.MOBILE.name) current.expiresAt else System.currentTimeMillis() + MOBILE_TTL_MS
        }
        require(dao.updateDetails(id, type.name, directionDegrees, speedLimitKmh, expiresAt) == 1)
    }
    suspend fun active() = dao.active(System.currentTimeMillis())
    companion object {
        /** Half-size of the camera query square around the current position. */
        const val AROUND_RADIUS_M = 5_000.0
        /** Re-query the square only after moving this far from the last query centre. */
        const val AROUND_REFRESH_DISTANCE_M = 1_500f
        private const val MOBILE_TTL_MS = 6 * 60 * 60_000L
        /** How far from the reported point a non-existent camera is looked for. */
        const val MISSING_REPORT_RADIUS_M = 100f
        private const val OSM_IMPORT_BATCH_SIZE = 500
        private const val OSM_SNAPSHOT_ASSET = "osm-speed-cameras.geojson"
        private const val OSM_MIN_SYNC_INTERVAL_MS = 5 * 60_000L
        private const val OSM_MIN_SYNC_DISTANCE_M = 5_000f
        private const val OSM_QUERY_RADIUS_M = 12_000.0
        private const val OVERPASS_ENDPOINT = "https://overpass-api.de/api/interpreter"
    }
}
