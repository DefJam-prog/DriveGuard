package com.astrovno.driveguard.ui
import com.astrovno.driveguard.core.L10n

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.astrovno.driveguard.data.*
import com.astrovno.driveguard.domain.*
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

@HiltViewModel class DriveGuardViewModel @Inject constructor(val session: TripSessionManager, private val preferences: SettingsRepository, private val historyRepository: HistoryRepository, private val cameraRepository: SpeedCameraRepository, private val truckRestrictionRepository: TruckRestrictionRepository, private val osmTruckRestrictionRepository: OsmTruckRestrictionRepository, private val cameraSync: CameraSyncClient, private val roadTemperatureClient: RoadTemperatureClient) : ViewModel() {
    val trip = session.state
    val settings = session.settings
    val trips = historyRepository.trips.catch { session.error(L10n.text("Не удалось загрузить историю")); emit(emptyList()) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val history = historyRepository.trips.map { HistoryUiState(it.map(TripEntity::summary), false) }.catch { emit(HistoryUiState(loading = false, error = L10n.text("История недоступна"))) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HistoryUiState())
    val events = historyRepository.events.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val cameras = session.state
        .map { state -> state.location?.let { it.latitude to it.longitude } ?: (51.0 to 10.0) }
        .cameraQueryCentres()
        .flatMapLatest { (lat, lon) -> cameraRepository.around(lat, lon) }
        .map { rows -> rows.filter { it.expiresAt == null || it.expiresAt > System.currentTimeMillis() }.map { row ->
        SpeedCameraUiModel(row.id, row.latitude, row.longitude, runCatching { CameraKind.valueOf(row.type) }.getOrDefault(CameraKind.FIXED), row.directionDegrees, row.createdAt, row.expiresAt, row.speedLimitKmh,
            underReview = row.remoteId != null && !row.verified, truckSpeedLimitKmh = row.truckSpeedLimitKmh)
    } }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    /** Total number of cameras in the database, for "База камер · N". */
    val cameraCount = cameraRepository.activeCount.catch { emit(0) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    private val mapViewport = MutableStateFlow<MapViewport?>(null)
    /** Called by the map when it stops moving. */
    fun setMapViewport(south: Double, west: Double, north: Double, east: Double, zoom: Double) {
        mapViewport.value = MapViewport(south, west, north, east, zoom)
    }
    /**
     * Cameras for the map: every camera in the visible area when zoomed in, or grid clusters
     * (aggregated in SQL) when zoomed out, so the whole database can be browsed without loading
     * tens of thousands of points into memory.
     */
    val mapCameras: StateFlow<MapCameraLayer> = mapViewport.filterNotNull()
        .debounce(250)
        .flatMapLatest { v ->
            // Pad by a quarter of the view so small pans don't re-query.
            val padLat = (v.north - v.south) * .25
            val padLon = (v.east - v.west) * .25
            val s = (v.south - padLat).coerceAtLeast(-90.0); val n = (v.north + padLat).coerceAtMost(90.0)
            val w = (v.west - padLon).coerceAtLeast(-180.0); val e = (v.east + padLon).coerceAtMost(180.0)
            if (v.zoom >= MAP_POINTS_MIN_ZOOM) cameraRepository.inBounds(s, w, n, e, MAP_POINTS_LIMIT).map { rows ->
                MapCameraLayer(cameras = rows.map { row ->
                    SpeedCameraUiModel(row.id, row.latitude, row.longitude, runCatching { CameraKind.valueOf(row.type) }.getOrDefault(CameraKind.FIXED), row.directionDegrees, row.createdAt, row.expiresAt, row.speedLimitKmh)
                })
            } else {
                // About 48 screen pixels per grid cell at this zoom.
                val cell = 48.0 * 360.0 / (256.0 * Math.pow(2.0, v.zoom))
                cameraRepository.grid(s, w, n, e, cell).map { cells ->
                    MapCameraLayer(clusters = cells.map { CameraClusterUiModel(it.latitude, it.longitude, it.count) })
                }
            }
        }
        .catch { emit(MapCameraLayer()) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MapCameraLayer())
    /** This phone's anonymous server id (Settings -> About). */
    fun deviceId(): String = cameraSync.deviceId
    /**
     * Traffic heatmap (test mode), refreshed every 30 s for the visible map area. Only the master
     * device gets data: the server answers 403 to everybody else, and the flag (also set by the
     * server) keeps other phones from even asking.
     */
    val trafficHeatmap: StateFlow<List<TrafficCell>> = combine(cameraSync.trafficHeatmapAllowed, mapViewport.filterNotNull().debounce(500)) { allowed, v -> allowed to v }
        .flatMapLatest { (allowed, v) ->
            if (!allowed) flowOf(emptyList()) else flow {
                // Pad by a quarter of the view; the server caps the box at 5 x 8 degrees.
                val cLat = (v.north + v.south) / 2; val cLon = (v.east + v.west) / 2
                val hLat = minOf((v.north - v.south) * .75, 2.4); val hLon = minOf((v.east - v.west) * .75, 3.9)
                while (true) {
                    val result = runCatching {
                        cameraSync.trafficHeatmap((cLat - hLat).coerceAtLeast(-90.0), (cLon - hLon).coerceAtLeast(-180.0),
                            (cLat + hLat).coerceAtMost(90.0), (cLon + hLon).coerceAtMost(180.0))
                    }
                    result.onSuccess { emit(it) }
                    if ((result.exceptionOrNull() as? CameraSyncException)?.status == 403) { emit(emptyList()); break }
                    kotlinx.coroutines.delay(30_000)
                }
            }
        }
        .catch { emit(emptyList()) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val truckRestrictions = truckRestrictionRepository.restrictions.map { rows -> rows.mapNotNull { row ->
        val type = runCatching { TruckRestrictionKind.valueOf(row.type) }.getOrNull() ?: return@mapNotNull null
        TruckRestrictionUiModel(row.id, row.latitude, row.longitude, type, row.value, row.createdAt)
    } }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private val restrictionMapCell = session.state
        .map { state -> state.location?.let { it.latitude to it.longitude } ?: (51.0 to 10.0) }
        .map { (lat, lon) ->
            (kotlin.math.floor(lat / 0.02) * 0.02 + 0.01) to
                (kotlin.math.floor(lon / 0.03) * 0.03 + 0.015)
        }
        .distinctUntilChanged()
    val osmTruckRestrictions = restrictionMapCell.flatMapLatest { (lat, lon) ->
        osmTruckRestrictionRepository.around(lat, lon, 9_000.0)
    }.map { rows -> rows.mapNotNull { row ->
        val type = runCatching { TruckRestrictionKind.valueOf(row.type) }.getOrNull() ?: return@mapNotNull null
        TruckRestrictionUiModel(-row.id, row.latitude, row.longitude, type, row.value, row.importedAt,
            osmWayId = row.osmWayId, tagKey = row.tagKey, rawValue = row.rawValue, roadName = row.roadName)
    } }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    fun track(id: Long) = historyRepository.dao.track(id)
    fun set(key: String, value: Boolean) { viewModelScope.launch { runCatching { preferences.set(key, value) }.onFailure { session.error(L10n.text("Не удалось сохранить настройку")) } } }
    fun set(key: String, value: Int) { viewModelScope.launch { runCatching { preferences.set(key, value) }.onFailure { session.error(L10n.text("Не удалось сохранить настройку")) } } }
    fun set(key: String, value: Float) { viewModelScope.launch { runCatching { preferences.set(key, value) }.onFailure { session.error(L10n.text("Не удалось сохранить настройку")) } } }
    fun set(key: String, value: String) { viewModelScope.launch { runCatching { preferences.set(key, value) }.onFailure { session.error(L10n.text("Не удалось сохранить настройку")) } } }
    fun delete(id: Long) { viewModelScope.launch { runCatching { historyRepository.delete(id) }.onFailure { session.error(L10n.text("Не удалось удалить поездку")) } } }
    fun clear() { viewModelScope.launch { runCatching { historyRepository.clear() }.onFailure { session.error(L10n.text("Не удалось очистить историю")) } } }
    fun addCamera(latitude: Double, longitude: Double, type: CameraKind, directionDegrees: Int?, speedLimitKmh: Int?) {
        // A mobile camera is shared only while driving (the server checks the phone is near it).
        val shareFrom = trip.value.location?.takeIf { trip.value.active && settings.value.cameraSync }?.let { it.latitude to it.longitude }
        val heading = trip.value.location?.bearing?.takeIf { it.isFinite() }?.let { ((it.toInt() % 360) + 360) % 360 }
        viewModelScope.launch { runCatching { cameraRepository.add(latitude, longitude, type.name, directionDegrees, speedLimitKmh, shareFrom, heading) }
            .onFailure { session.error(L10n.text("Не удалось сохранить камеру")) } }
    }
    fun deleteCamera(id: Long) { viewModelScope.launch { runCatching { cameraRepository.delete(id) }.onFailure { session.error(L10n.text("Не удалось удалить камеру")) } } }
    fun moveCamera(id: Long, latitude: Double, longitude: Double) {
        viewModelScope.launch { runCatching { require(!trip.value.active); cameraRepository.move(id, latitude, longitude) }
            .onFailure { session.error(L10n.text("Не удалось изменить положение камеры")) } }
    }
    fun editCamera(id: Long, type: CameraKind, directionDegrees: Int?, speedLimitKmh: Int?) {
        viewModelScope.launch { runCatching { require(!trip.value.active); cameraRepository.updateDetails(id, type, directionDegrees, speedLimitKmh) }
            .onFailure { session.error(L10n.text("Не удалось изменить камеру")) } }
    }
    fun confirmCamera(id: Long, present: Boolean) = session.confirmCameraPresence(id, present)
    /** "Report a camera that does not exist" at the driver's position; [onResult] gets a message to show. */
    fun reportMissingCamera(latitude: Double, longitude: Double, onResult: (String) -> Unit) {
        val shareFrom = (latitude to longitude).takeIf { settings.value.cameraSync }
        viewModelScope.launch {
            val message = runCatching { cameraRepository.reportMissing(latitude, longitude, shareFrom) }.fold(
                onSuccess = { result -> when (result) {
                    SpeedCameraRepository.MissingReport.NOT_FOUND -> L10n.text("В радиусе 100 м нет камеры из базы.")
                    SpeedCameraRepository.MissingReport.SHARED -> L10n.text("Камера скрыта и отправлена на проверку. Если ещё два водителя подтвердят, что её нет, она исчезнет у всех.")
                    SpeedCameraRepository.MissingReport.LOCAL_ONLY -> L10n.text("Камера скрыта на этом телефоне. Чтобы её проверили другие водители, включите «Обмен мобильными камерами» и подключитесь к интернету.")
                } },
                onFailure = { L10n.text("Не удалось отправить сообщение о камере") })
            onResult(message)
        }
    }
    /**
     * Connection lamp: true while the DriveGuard server answers. /health is checked at once and
     * then every 30 s while the screen is visible (it sends no data, so it runs even with camera
     * sharing off); every real sync request updates it too.
     */
    val serverOnline: StateFlow<Boolean> = merge(
        cameraSync.online,
        flow { while (true) { emit(cameraSync.ping()); kotlinx.coroutines.delay(30_000) } }
    ).distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    /**
     * Estimated road surface temperature for the bubble next to the speedometer (Open-Meteo via the
     * DriveGuard server). Refetched every 10 min and when the driver enters another ~11 km grid cell;
     * the previous value stays on screen while the new cell loads. null hides the bubble.
     */
    private var lastRoadTemperature: RoadTemperature? = null
    val roadTemperature: StateFlow<RoadTemperature?> = session.state
        .map { state -> state.location?.let { RoadTemperatureProtocol.cell(it.latitude, it.longitude) } }
        .filterNotNull()
        .distinctUntilChanged()
        .flatMapLatest { cell -> flow {
            while (true) {
                roadTemperatureClient.fetch(cell)?.let { lastRoadTemperature = it }
                emit(lastRoadTemperature?.takeIf { RoadTemperatureProtocol.isFresh(it, System.currentTimeMillis()) })
                kotlinx.coroutines.delay(if (lastRoadTemperature == null) 2 * 60_000L else RoadTemperatureProtocol.REFRESH_MS)
            }
        } }
        .catch { emit(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    fun addTruckRestriction(latitude: Double, longitude: Double, type: TruckRestrictionKind, value: Double) {
        viewModelScope.launch { runCatching { truckRestrictionRepository.add(latitude, longitude, type, value) }
            .onFailure { session.error(L10n.text("Не удалось сохранить ограничение грузовика")) } }
    }
    fun deleteTruckRestriction(id: Long) {
        viewModelScope.launch { runCatching { truckRestrictionRepository.delete(id) }
            .onFailure { session.error(L10n.text("Не удалось удалить ограничение грузовика")) } }
    }
    fun moveTruckRestriction(id: Long, latitude: Double, longitude: Double) {
        viewModelScope.launch { runCatching { require(!trip.value.active); truckRestrictionRepository.move(id, latitude, longitude) }
            .onFailure { session.error(L10n.text("Не удалось изменить положение ограничения")) } }
    }
    fun editTruckRestriction(id: Long, type: TruckRestrictionKind, value: Double) {
        viewModelScope.launch { runCatching { require(!trip.value.active); truckRestrictionRepository.updateValue(id, type, value) }
            .onFailure { session.error(L10n.text("Не удалось изменить ограничение")) } }
    }
}

data class MapViewport(val south: Double, val west: Double, val north: Double, val east: Double, val zoom: Double)
data class CameraClusterUiModel(val latitude: Double, val longitude: Double, val count: Int)
data class MapCameraLayer(val cameras: List<SpeedCameraUiModel> = emptyList(), val clusters: List<CameraClusterUiModel> = emptyList()) {
    val total: Int get() = cameras.size + clusters.sumOf { it.count }
}
private const val MAP_POINTS_MIN_ZOOM = 9.5
private const val MAP_POINTS_LIMIT = 5_000
