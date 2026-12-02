package com.astrovno.driveguard.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.astrovno.driveguard.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Anonymous device identity: an EC P-256 key pair that never leaves the Android Keystore.
 * The device id is derived from the public key, so no account or personal data is involved.
 */
@Singleton class DeviceIdentity @Inject constructor() {
    private val keyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private fun privateKey(): PrivateKey {
        (keyStore.getKey(ALIAS, null) as? PrivateKey)?.let { return it }
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
        )
        return generator.generateKeyPair().private
    }

    /** X.509 SubjectPublicKeyInfo DER of the device key. */
    val publicKeyDer: ByteArray by lazy { privateKey(); keyStore.getCertificate(ALIAS).publicKey.encoded }
    val deviceId: String by lazy { CameraSyncProtocol.deviceId(publicKeyDer) }

    fun sign(message: ByteArray): String = Signature.getInstance("SHA256withECDSA").run {
        initSign(privateKey())
        update(message)
        Base64.encodeToString(sign(), Base64.NO_WRAP)
    }

    private companion object { const val ALIAS = "driveguard_camera_sync" }
}

/** Pure helpers shared with unit tests; must match server/src/auth.js. */
object CameraSyncProtocol {
    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    fun deviceId(spki: ByteArray) = hex(sha256(spki)).take(32)
    fun canonical(method: String, pathWithQuery: String, timestamp: Long, nonce: String, body: ByteArray) =
        "${method.uppercase()}\n$pathWithQuery\n$timestamp\n$nonce\n${hex(sha256(body))}"

    /** Coarse sync area (whole degrees) so that many devices share one cacheable query. */
    fun syncArea(latitude: Double, longitude: Double): SyncArea {
        val south = kotlin.math.floor(latitude - 1.0).coerceAtLeast(-90.0)
        val north = kotlin.math.ceil(latitude + 1.0).coerceAtMost(90.0)
        val west = kotlin.math.floor(longitude - 2.0).coerceAtLeast(-180.0)
        val east = kotlin.math.ceil(longitude + 2.0).coerceAtMost(180.0)
        return SyncArea(south.toInt(), west.toInt(), north.toInt(), east.toInt())
    }
    data class SyncArea(val south: Int, val west: Int, val north: Int, val east: Int) {
        val key get() = "$south,$west,$north,$east"
    }
}

/** JSON of the traffic endpoints (server/src/traffic.js). */
object TrafficProtocol {
    fun answer(root: JSONObject) = CameraSyncClient.TrafficAnswer(
        warnings = root.optJSONArray("warnings")?.let { a -> (0 until a.length()).map { warning(a.getJSONObject(it)) } }.orEmpty(),
        cleared = root.optJSONArray("cleared")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
        heatmap = root.optBoolean("heatmap")
    )
    fun warning(j: JSONObject) = com.astrovno.driveguard.domain.TrafficWarning(
        id = j.getString("id"), latitude = j.getDouble("lat"), longitude = j.getDouble("lon"),
        heading = if (j.isNull("heading")) null else j.optInt("heading"), distanceM = j.optDouble("distanceM"),
        avgSpeedKmh = j.optInt("avgSpeedKmh"), thresholdKmh = j.optInt("thresholdKmh"), devices = j.optInt("devices")
    )
    fun cells(root: JSONObject) = root.getJSONArray("cells").let { a ->
        (0 until a.length()).map { i -> a.getJSONObject(i).let { j ->
            com.astrovno.driveguard.domain.TrafficCell(
                latitude = j.getDouble("lat"), longitude = j.getDouble("lon"),
                heading = if (j.isNull("heading")) null else j.optInt("heading"),
                devices = j.optInt("devices"), slowDevices = j.optInt("slowDevices"), avgSpeedKmh = j.optInt("avgSpeedKmh"),
                thresholdKmh = j.optInt("thresholdKmh"), status = j.optString("status"), intensity = j.optDouble("intensity")
            )
        } }
    }
}

data class RemoteCamera(
    val id: String, val latitude: Double, val longitude: Double, val directionDegrees: Int?, val speedLimitKmh: Int?,
    val createdAt: Long, val expiresAt: Long, val verified: Boolean, val deleted: Boolean,
    /** MOBILE, FIXED, or OSM (a review of an OpenStreetMap camera, see [osmId]). */
    val type: String = "MOBILE", val permanent: Boolean = false, val hidden: Boolean = false,
    val denials: Int = 0, val osmId: Long? = null
) {
    companion object {
        fun from(json: JSONObject) = RemoteCamera(
            id = json.getString("id"),
            latitude = json.getDouble("lat"), longitude = json.getDouble("lon"),
            directionDegrees = if (json.isNull("direction")) null else json.optInt("direction"),
            speedLimitKmh = if (json.isNull("speedLimit")) null else json.optInt("speedLimit"),
            createdAt = json.optLong("createdAt"), expiresAt = json.optLong("expiresAt"),
            verified = json.optBoolean("verified"), deleted = json.optBoolean("deleted"),
            type = json.optString("type", "MOBILE"), permanent = json.optBoolean("permanent"), hidden = json.optBoolean("hidden"),
            denials = json.optInt("denials"), osmId = if (json.has("osmId") && !json.isNull("osmId")) json.optLong("osmId") else null
        )
    }
}

class CameraSyncException(val status: Int, val code: String) : Exception("Camera sync HTTP $status $code")

/** HTTP client for the DriveGuard camera server. Every write is signed with [DeviceIdentity]. */
@Singleton class CameraSyncClient @Inject constructor(
    private val identity: DeviceIdentity,
    @ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences("camera_sync", Context.MODE_PRIVATE)
    private val registerLock = Mutex()
    private val random = SecureRandom()
    private val json = "application/json".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val baseUrl = BuildConfig.CAMERA_SYNC_URL.trimEnd('/')

    /** Server clock minus device clock, learned from responses, so signatures survive a wrong phone clock. */
    private var clockOffsetMs: Long
        get() = prefs.getLong("clock_offset", 0L)
        set(value) { prefs.edit().putLong("clock_offset", value).apply() }

    suspend fun report(type: String, latitude: Double, longitude: Double, directionDegrees: Int?, speedLimitKmh: Int?,
                       reporterLat: Double, reporterLon: Double, reporterHeading: Int? = null): RemoteCamera {
        val body = JSONObject().put("lat", latitude).put("lon", longitude).put("type", type)
            .put("direction", directionDegrees ?: JSONObject.NULL).put("speedLimit", speedLimitKmh ?: JSONObject.NULL)
            .put("reporterLat", reporterLat).put("reporterLon", reporterLon)
            // Travel direction: the server places a mobile camera at the first reported point along the road.
            .put("heading", reporterHeading ?: JSONObject.NULL)
        return RemoteCamera.from(signed("POST", "/v1/cameras", body).getJSONObject("camera"))
    }

    /** "This OpenStreetMap camera does not exist": opens or joins its review on the server. */
    suspend fun dispute(osmId: Long, latitude: Double, longitude: Double, reporterLat: Double, reporterLon: Double): RemoteCamera {
        val body = JSONObject().put("osmId", osmId).put("lat", latitude).put("lon", longitude)
            .put("reporterLat", reporterLat).put("reporterLon", reporterLon)
        return RemoteCamera.from(signed("POST", "/v1/disputes", body).getJSONObject("camera"))
    }

    suspend fun vote(remoteId: String, present: Boolean, reporterLat: Double, reporterLon: Double): RemoteCamera? {
        val body = JSONObject().put("present", present).put("reporterLat", reporterLat).put("reporterLon", reporterLon)
        return signed("POST", "/v1/cameras/$remoteId/votes", body).optJSONObject("camera")?.let(RemoteCamera::from)
    }

    /** Unconfirmed cameras near the driver, so they can be confirmed or rejected. */
    suspend fun pending(latitude: Double, longitude: Double): List<RemoteCamera> {
        val path = "/v1/cameras/pending?lat=${"%.5f".format(java.util.Locale.US, latitude)}&lon=${"%.5f".format(java.util.Locale.US, longitude)}"
        return signed("GET", path, null).getJSONArray("cameras").let { a -> (0 until a.length()).map { RemoteCamera.from(a.getJSONObject(it)) } }
    }

    /** This phone's anonymous id, shown in Settings -> About so it can be made the master device. */
    val deviceId: String get() = identity.deviceId

    /** Answer to a traffic sample (test mode). [heatmap] is true only for the master device. */
    data class TrafficAnswer(
        val warnings: List<com.astrovno.driveguard.domain.TrafficWarning>, val cleared: List<String>, val heatmap: Boolean
    )

    /** Sends one speed sample; the server answers with jams ahead in this direction and "all clear". */
    suspend fun trafficSample(latitude: Double, longitude: Double, speedKmh: Double, heading: Int?, limitKmh: Int?): TrafficAnswer {
        val body = JSONObject().put("lat", latitude).put("lon", longitude)
            .put("speedKmh", Math.round(speedKmh * 10) / 10.0)
            .put("heading", heading ?: JSONObject.NULL).put("limitKmh", limitKmh ?: JSONObject.NULL)
        return TrafficProtocol.answer(signed("POST", "/v1/traffic/samples", body)).also { setHeatmapAllowed(it.heatmap) }
    }

    private val heatmapAllowedState = kotlinx.coroutines.flow.MutableStateFlow(prefs.getBoolean("traffic_heatmap", false))
    /**
     * True only on the master device, as last told by the server (it decides, from its
     * TRAFFIC_MASTER_DEVICES setting). Remembered so the map can show the heatmap outside a trip.
     */
    val trafficHeatmapAllowed: kotlinx.coroutines.flow.StateFlow<Boolean> = heatmapAllowedState
    private fun setHeatmapAllowed(value: Boolean) {
        if (heatmapAllowedState.value == value) return
        heatmapAllowedState.value = value
        prefs.edit().putBoolean("traffic_heatmap", value).apply()
    }

    /** Heatmap cells in a box. The server returns 403 for every device except the master. */
    suspend fun trafficHeatmap(south: Double, west: Double, north: Double, east: Double): List<com.astrovno.driveguard.domain.TrafficCell> {
        val f = { v: Double -> "%.4f".format(java.util.Locale.US, v) }
        val path = "/v1/traffic/heatmap?south=${f(south)}&west=${f(west)}&north=${f(north)}&east=${f(east)}"
        return try {
            TrafficProtocol.cells(signed("GET", path, null))
        } catch (e: CameraSyncException) {
            if (e.status == 403) setHeatmapAllowed(false)
            throw e
        }
    }

    data class Page(val cameras: List<RemoteCamera>, val cursor: Long, val more: Boolean)

    /** Public change feed of confirmed cameras (and deletions) in [area] after [since]. */
    suspend fun changes(since: Long, area: CameraSyncProtocol.SyncArea): Page = withContext(Dispatchers.IO) {
        val url = "$baseUrl/v1/cameras?since=$since&south=${area.south}&west=${area.west}&north=${area.north}&east=${area.east}"
        tracked { http.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()).execute() }.use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw CameraSyncException(response.code, runCatching { JSONObject(text).optString("error") }.getOrDefault(""))
            val root = JSONObject(text)
            val array = root.getJSONArray("cameras")
            Page((0 until array.length()).map { RemoteCamera.from(array.getJSONObject(it)) }, root.getLong("cursor"), root.optBoolean("more"))
        }
    }

    private suspend fun ensureRegistered() = registerLock.withLock {
        if (prefs.getString("registered_id", null) == identity.deviceId) return@withLock
        val body = JSONObject().put("publicKey", Base64.encodeToString(identity.publicKeyDer, Base64.NO_WRAP))
        integrityToken()?.let { body.put("integrityToken", it) }
        send("POST", "/v1/devices", body.toString().toByteArray())
        prefs.edit().putString("registered_id", identity.deviceId).apply()
    }

    /** Play Integrity token bound to this device key; null when not configured or unavailable. */
    private suspend fun integrityToken(): String? {
        val project = BuildConfig.PLAY_INTEGRITY_PROJECT_NUMBER
        if (project == 0L) return null
        val nonce = Base64.encodeToString(CameraSyncProtocol.sha256(identity.publicKeyDer), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        return runCatching {
            suspendCancellableCoroutine<String?> { cont ->
                com.google.android.play.core.integrity.IntegrityManagerFactory.create(context)
                    .requestIntegrityToken(
                        com.google.android.play.core.integrity.IntegrityTokenRequest.builder()
                            .setNonce(nonce).setCloudProjectNumber(project).build()
                    )
                    .addOnSuccessListener { cont.resume(it.token()) }
                    .addOnFailureListener { cont.resume(null) }
            }
        }.getOrNull()
    }

    private suspend fun signed(method: String, path: String, body: JSONObject?): JSONObject {
        ensureRegistered()
        val bytes = body?.toString()?.toByteArray() ?: ByteArray(0)
        return try {
            send(method, path, bytes)
        } catch (e: CameraSyncException) {
            when (e.code) {
                // The server forgot us (or the key changed): register again once.
                "unregistered" -> { prefs.edit().remove("registered_id").apply(); ensureRegistered(); send(method, path, bytes) }
                "clock_skew" -> send(method, path, bytes)
                else -> throw e
            }
        }
    }

    private suspend fun send(method: String, path: String, body: ByteArray): JSONObject = withContext(Dispatchers.IO) {
        val timestamp = System.currentTimeMillis() + clockOffsetMs
        val nonce = ByteArray(16).also(random::nextBytes).let(CameraSyncProtocol::hex)
        val signature = identity.sign(CameraSyncProtocol.canonical(method, path, timestamp, nonce, body).toByteArray())
        val builder = Request.Builder().url(baseUrl + path)
            .header("User-Agent", USER_AGENT)
            .header("X-DG-Device", identity.deviceId)
            .header("X-DG-Time", timestamp.toString())
            .header("X-DG-Nonce", nonce)
            .header("X-DG-Signature", signature)
        if (method == "GET") builder.get() else builder.method(method, body.toRequestBody(json))
        tracked { http.newCall(builder.build()).execute() }.use { response ->
            val text = response.body?.string().orEmpty()
            val root = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (root.has("serverTime")) clockOffsetMs = root.getLong("serverTime") - System.currentTimeMillis()
            if (!response.isSuccessful) throw CameraSyncException(response.code, root.optString("error")).also { if (response.code >= 500) onlineState.value = false }
            root
        }
    }

    /**
     * The driver's own answers about shared cameras ("still there" / "gone"), kept for 30 days so
     * the same camera is not asked about again and a dismissed one is not downloaded again.
     */
    fun rememberAnswer(remoteId: String, present: Boolean) {
        val now = System.currentTimeMillis()
        val kept = answerEntries(now).filterNot { it.startsWith("$remoteId|") } + "$remoteId|$now|${if (present) 1 else 0}"
        prefs.edit().putStringSet("answers", kept.toSet()).apply()
    }
    /** true = "still there", false = "gone", null = not answered. */
    fun answer(remoteId: String): Boolean? = answerEntries(System.currentTimeMillis())
        .firstOrNull { it.startsWith("$remoteId|") }?.substringAfterLast('|')?.let { it == "1" }
    private fun answerEntries(now: Long) = prefs.getStringSet("answers", emptySet()).orEmpty()
        .filter { it.split('|').getOrNull(1)?.toLongOrNull()?.let { at -> at > now - 30 * 86400_000L } == true }

    private val onlineState = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** True while the last request reached the DriveGuard server; false after a network failure. */
    val online: kotlinx.coroutines.flow.StateFlow<Boolean> = onlineState

    /** Cheap reachability check for the connection lamp. */
    suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            http.newCall(Request.Builder().url("$baseUrl/health").header("User-Agent", USER_AGENT).get().build()).execute().use { it.isSuccessful }
        }.getOrDefault(false).also { onlineState.value = it }
    }

    /** Runs an HTTP call and records whether the server was reachable. */
    private inline fun <T> tracked(block: () -> T): T = try {
        block().also { onlineState.value = true }
    } catch (e: CameraSyncException) {
        // The server answered (with an error), so it is reachable; 5xx means it is not healthy.
        onlineState.value = e.status < 500; throw e
    } catch (e: java.io.IOException) {
        onlineState.value = false; throw e
    }
    var cursorArea: String?
        get() = prefs.getString("cursor_area", null)
        set(value) { prefs.edit().putString("cursor_area", value).apply() }
    var cursor: Long
        get() = prefs.getLong("cursor", 0L)
        set(value) { prefs.edit().putLong("cursor", value).apply() }

    private companion object { const val USER_AGENT = "DriveGuard/1.0 (camera sync)" }
}
