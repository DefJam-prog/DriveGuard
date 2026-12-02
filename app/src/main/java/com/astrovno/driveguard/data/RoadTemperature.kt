package com.astrovno.driveguard.data

import com.astrovno.driveguard.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Estimated road surface temperature near the driver.
 *
 * Source: Open-Meteo (free, no key, data under CC BY 4.0, "Weather data by Open-Meteo.com").
 * It is NOT a road sensor reading: Open-Meteo's `soil_temperature_0cm` is the weather model's
 * ground-surface temperature for a ~10 km grid cell. Sunlit asphalt is warmer and bridges on clear
 * nights are colder, so the UI shows it as an estimate.
 */
data class RoadTemperature(val surfaceC: Double, val airC: Double?, val fetchedAt: Long)

/** Pure helpers shared with unit tests; the grid matches server/src/roadtemp.js. */
object RoadTemperatureProtocol {
    const val GRID_DEG = 0.1
    /** Refetch interval; the server caches each cell for 15 minutes. */
    const val REFRESH_MS = 10 * 60_000L
    /** Older values are hidden rather than shown as if current. */
    const val MAX_AGE_MS = 90 * 60_000L

    data class Cell(val latitude: Double, val longitude: Double) {
        val key: String get() = "%.2f,%.2f".format(Locale.US, latitude, longitude)
    }

    /** Centre of the 0.1° cell (~11 km) around a point; only this coarse position leaves the phone. */
    fun cell(latitude: Double, longitude: Double): Cell {
        fun centre(v: Double) = ((floor(v / GRID_DEG) * GRID_DEG + GRID_DEG / 2) * 100).roundToInt() / 100.0
        return Cell(centre(latitude), centre(longitude))
    }

    /** Linear interpolation of an hourly series ([timesSec] in Unix seconds) at [nowMs]; null outside it. */
    fun interpolate(timesSec: LongArray, values: DoubleArray, nowMs: Long): Double? {
        val now = nowMs / 1000.0
        for (i in 0 until minOf(timesSec.size, values.size) - 1) {
            if (timesSec[i] <= now && now <= timesSec[i + 1]) {
                val a = values[i]; val b = values[i + 1]
                if (a.isNaN() || b.isNaN()) return null
                val f = (now - timesSec[i]) / (timesSec[i + 1] - timesSec[i]).toDouble()
                return ((a + (b - a) * f) * 10).roundToInt() / 10.0
            }
        }
        return null
    }

    fun isFresh(value: RoadTemperature?, nowMs: Long) = value != null && nowMs - value.fetchedAt in 0..MAX_AGE_MS

    /** Whole degrees with a real minus sign, e.g. "−3°", "+2°", "0°" (Fahrenheit for mph users). */
    fun label(surfaceC: Double, fahrenheit: Boolean = false): String {
        val v = (if (fahrenheit) surfaceC * 9 / 5 + 32 else surfaceC).roundToInt()
        return when {
            v < 0 -> "−${-v}°"
            v > 0 && !fahrenheit -> "+$v°"
            else -> "$v°"
        }
    }

    /** Ice is possible on the road at or below this estimated surface temperature. */
    const val ICE_RISK_C = 1.0

    fun openMeteoUrl(cell: Cell) = "https://api.open-meteo.com/v1/forecast?latitude=${"%.2f".format(Locale.US, cell.latitude)}" +
        "&longitude=${"%.2f".format(Locale.US, cell.longitude)}" +
        "&hourly=soil_temperature_0cm,temperature_2m&timeformat=unixtime&timezone=GMT&forecast_days=1&past_days=1"
}

/**
 * Asks the DriveGuard server (which caches Open-Meteo per grid cell) and, when it cannot be reached,
 * Open-Meteo directly with the same coarse cell.
 */
@Singleton class RoadTemperatureClient @Inject constructor() {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
    private val baseUrl = BuildConfig.CAMERA_SYNC_URL.trimEnd('/')

    suspend fun fetch(cell: RoadTemperatureProtocol.Cell): RoadTemperature? = withContext(Dispatchers.IO) {
        runCatching { fromServer(cell) }.getOrNull() ?: runCatching { fromOpenMeteo(cell) }.getOrNull()
    }

    private fun get(url: String): JSONObject? =
        http.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()).execute().use { response ->
            if (!response.isSuccessful) null else JSONObject(response.body?.string().orEmpty())
        }

    private fun fromServer(cell: RoadTemperatureProtocol.Cell): RoadTemperature? {
        val json = get("$baseUrl/v1/road-temperature?lat=${"%.2f".format(Locale.US, cell.latitude)}&lon=${"%.2f".format(Locale.US, cell.longitude)}") ?: return null
        if (!json.has("surfaceC") || json.isNull("surfaceC")) return null
        return RoadTemperature(
            surfaceC = json.getDouble("surfaceC"),
            airC = if (json.isNull("airC")) null else json.optDouble("airC").takeUnless { it.isNaN() },
            // The server's fetch time, so a stale server value is aged correctly.
            fetchedAt = json.optLong("fetchedAt", System.currentTimeMillis())
        )
    }

    private fun fromOpenMeteo(cell: RoadTemperatureProtocol.Cell): RoadTemperature? {
        val hourly = get(RoadTemperatureProtocol.openMeteoUrl(cell))?.optJSONObject("hourly") ?: return null
        val time = hourly.getJSONArray("time")
        val times = LongArray(time.length()) { time.getLong(it) }
        fun series(name: String) = hourly.optJSONArray(name)?.let { a -> DoubleArray(a.length()) { if (a.isNull(it)) Double.NaN else a.getDouble(it) } }
        val now = System.currentTimeMillis()
        val surface = RoadTemperatureProtocol.interpolate(times, series("soil_temperature_0cm") ?: return null, now) ?: return null
        val air = series("temperature_2m")?.let { RoadTemperatureProtocol.interpolate(times, it, now) }
        return RoadTemperature(surface, air, now)
    }

    private companion object { const val USER_AGENT = "DriveGuard/1.0 (road temperature)" }
}
