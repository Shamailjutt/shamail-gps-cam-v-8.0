package com.shamail.gpscam.weather

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.shamail.gpscam.data.AltitudeUnit
import com.shamail.gpscam.data.GpsSnapshot
import com.shamail.gpscam.data.TemperatureUnit
import com.shamail.gpscam.data.WeatherSnapshot
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Free Open-Meteo weather provider (no API key required).
 * - Uses /v1/forecast for live/current coordinates.
 * - Uses /v1/archive (or recent past_days forecast) ONLY when a photo has reliable capture date/time + coordinates.
 * - Never invents or hardcodes weather values when offline or unavailable.
 */
object OpenMeteoWeatherProvider {

    private const val DISK_CACHE_DIR = "open_meteo_cache"
    private const val LIVE_TTL_MS = 15 * 60 * 1000L
    private const val FAILURE_COOLDOWN_MS = 20_000L
    private const val MAX_DISK_CACHE_FILES = 64

    private val memoryCache = object : LruCache<String, WeatherSnapshot>(48) {}
    private val recentFailures = ConcurrentHashMap<String, Long>()
    private val inFlightKeys = ConcurrentHashMap.newKeySet<String>()
    private val executor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun hasValidCoordinates(lat: Double, lon: Double): Boolean {
        if (!lat.isFinite() || !lon.isFinite()) return false
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return false
        if (abs(lat) < 1e-7 && abs(lon) < 1e-7) return false
        return true
    }

    private fun currentCacheKey(lat: Double, lon: Double): String {
        return String.format(Locale.US, "cur_%.3f_%.3f", lat, lon)
    }

    private fun historicalCacheKey(lat: Double, lon: Double, targetMillis: Long): String {
        val hourBucket = targetMillis / 3_600_000L
        return String.format(Locale.US, "hist_%.3f_%.3f_%d", lat, lon, hourBucket)
    }

    fun getCachedCurrent(lat: Double, lon: Double): WeatherSnapshot? {
        if (!hasValidCoordinates(lat, lon)) return null
        val key = currentCacheKey(lat, lon)
        val cached = memoryCache.get(key) ?: return null
        val age = System.currentTimeMillis() - cached.fetchedAtMillis
        return if (cached.hasData && age in 0..LIVE_TTL_MS) cached else null
    }

    fun getCachedHistorical(lat: Double, lon: Double, targetMillis: Long): WeatherSnapshot? {
        if (!hasValidCoordinates(lat, lon) || targetMillis <= 0L) return null
        val key = historicalCacheKey(lat, lon, targetMillis)
        return memoryCache.get(key)?.takeIf { it.hasData }
    }

    fun fetchCurrentAsync(
        context: Context,
        lat: Double,
        lon: Double,
        onComplete: (WeatherSnapshot?) -> Unit
    ) {
        if (!hasValidCoordinates(lat, lon)) return
        getCachedCurrent(lat, lon)?.let { cached ->
            onComplete(cached)
            return
        }

        val key = currentCacheKey(lat, lon)
        val now = System.currentTimeMillis()
        val lastFail = recentFailures[key]
        if (lastFail != null && now - lastFail < FAILURE_COOLDOWN_MS) return
        if (!inFlightKeys.add(key)) return

        val appCtx = context.applicationContext
        executor.execute {
            try {
                val result = getOrFetchCurrentBlocking(appCtx, lat, lon)
                mainHandler.post { onComplete(result) }
            } finally {
                inFlightKeys.remove(key)
            }
        }
    }

    fun getOrFetchCurrentBlocking(
        context: Context,
        lat: Double,
        lon: Double
    ): WeatherSnapshot? {
        if (!hasValidCoordinates(lat, lon)) return null
        getCachedCurrent(lat, lon)?.let { return it }

        val key = currentCacheKey(lat, lon)
        readDiskCache(context, key, maxAgeMs = LIVE_TTL_MS)?.let { disk ->
            memoryCache.put(key, disk)
            return disk
        }

        val now = System.currentTimeMillis()
        val lastFail = recentFailures[key]
        if (lastFail != null && now - lastFail < FAILURE_COOLDOWN_MS) {
            return null
        }

        val fetched = fetchCurrentFromNetwork(lat, lon)
        if (fetched != null && fetched.hasData) {
            recentFailures.remove(key)
            memoryCache.put(key, fetched)
            writeDiskCache(context, key, fetched)
            return fetched
        }

        recentFailures[key] = now
        return null
    }

    /**
     * Fetches historical weather for gallery-imported photos that have a reliable capture timestamp
     * and valid GPS coordinates. Returns an unavailable snapshot if offline, out of range, or empty.
     */
    fun getOrFetchHistoricalBlocking(
        context: Context,
        lat: Double,
        lon: Double,
        targetMillis: Long
    ): WeatherSnapshot {
        val unavailable = WeatherSnapshot(
            hasData = false,
            isHistorical = true,
            latitude = lat,
            longitude = lon,
            statusLabel = "Weather Unavailable"
        )
        if (!hasValidCoordinates(lat, lon)) return unavailable
        // Year 2000 minimum sanity check & reject future dates > 1 hour ahead
        if (targetMillis < 946_684_800_000L || targetMillis > System.currentTimeMillis() + 3_600_000L) {
            return unavailable
        }

        val ageMs = System.currentTimeMillis() - targetMillis
        if (abs(ageMs) <= 3_600_000L) {
            return getOrFetchCurrentBlocking(context, lat, lon) ?: unavailable
        }

        getCachedHistorical(lat, lon, targetMillis)?.let { return it }

        val key = historicalCacheKey(lat, lon, targetMillis)
        readDiskCache(context, key, maxAgeMs = Long.MAX_VALUE)?.let { disk ->
            memoryCache.put(key, disk)
            return disk
        }

        val now = System.currentTimeMillis()
        val lastFail = recentFailures[key]
        if (lastFail != null && now - lastFail < FAILURE_COOLDOWN_MS) {
            return unavailable
        }

        val daysAgo = (ageMs / 86_400_000L).coerceAtLeast(0L)
        val fetched = if (daysAgo <= 7L) {
            fetchHourlyFromForecastOrArchive(lat, lon, targetMillis, useForecastEndpoint = true)
                ?: fetchHourlyFromForecastOrArchive(lat, lon, targetMillis, useForecastEndpoint = false)
        } else {
            fetchHourlyFromForecastOrArchive(lat, lon, targetMillis, useForecastEndpoint = false)
        }

        return if (fetched != null && fetched.hasData) {
            recentFailures.remove(key)
            memoryCache.put(key, fetched)
            writeDiskCache(context, key, fetched)
            fetched
        } else {
            recentFailures[key] = now
            unavailable
        }
    }

    private fun fetchCurrentFromNetwork(lat: Double, lon: Double): WeatherSnapshot? {
        val urlStr = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.6f&longitude=%.6f&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m&wind_speed_unit=kmh&timezone=auto",
            lat,
            lon
        )
        val jsonText = executeHttpGet(urlStr) ?: return null
        return runCatching {
            val root = JSONObject(jsonText)
            val current = root.optJSONObject("current") ?: return@runCatching null
            if (!current.has("temperature_2m") || current.isNull("temperature_2m")) {
                return@runCatching null
            }
            val tempC = current.getDouble("temperature_2m")
            val humidity = if (current.has("relative_humidity_2m") && !current.isNull("relative_humidity_2m")) {
                current.optInt("relative_humidity_2m", -1)
            } else -1
            val code = if (current.has("weather_code") && !current.isNull("weather_code")) {
                current.optInt("weather_code", -1)
            } else -1
            val windKmh = if (current.has("wind_speed_10m") && !current.isNull("wind_speed_10m")) {
                current.optDouble("wind_speed_10m", -1.0)
            } else -1.0

            WeatherSnapshot(
                hasData = true,
                temperatureCelsius = tempC,
                weatherCode = code,
                conditionLabel = mapWmoCodeToCondition(code),
                humidityPercent = humidity,
                windSpeedKmh = windKmh,
                isHistorical = false,
                isCurrentFallback = false,
                fetchedAtMillis = System.currentTimeMillis(),
                latitude = lat,
                longitude = lon,
                statusLabel = ""
            )
        }.getOrNull()
    }

    private fun fetchHourlyFromForecastOrArchive(
        lat: Double,
        lon: Double,
        targetMillis: Long,
        useForecastEndpoint: Boolean
    ): WeatherSnapshot? {
        val utcFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
        val dateStr = utcFmt.format(Date(targetMillis))
        val baseUrl = if (useForecastEndpoint) {
            "https://api.open-meteo.com/v1/forecast"
        } else {
            "https://archive-api.open-meteo.com/v1/archive"
        }
        val urlStr = String.format(
            Locale.US,
            "%s?latitude=%.6f&longitude=%.6f&start_date=%s&end_date=%s&hourly=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m&wind_speed_unit=kmh&timezone=auto",
            baseUrl,
            lat,
            lon,
            dateStr,
            dateStr
        )
        val jsonText = executeHttpGet(urlStr) ?: return null
        return runCatching {
            val root = JSONObject(jsonText)
            val tzId = root.optString("timezone", "").ifBlank { TimeZone.getDefault().id }
            val tz = runCatching { TimeZone.getTimeZone(tzId) }.getOrDefault(TimeZone.getDefault())
            val hourly = root.optJSONObject("hourly") ?: return@runCatching null
            val times = hourly.optJSONArray("time") ?: return@runCatching null
            val temps = hourly.optJSONArray("temperature_2m") ?: return@runCatching null
            val hums = hourly.optJSONArray("relative_humidity_2m")
            val codes = hourly.optJSONArray("weather_code")
            val winds = hourly.optJSONArray("wind_speed_10m")

            val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).apply {
                timeZone = tz
            }
            var bestIdx = -1
            var bestDiff = Long.MAX_VALUE
            for (i in 0 until times.length()) {
                if (temps.isNull(i)) continue
                val tStr = times.optString(i, "")
                val tMs = runCatching { parser.parse(tStr)?.time }.getOrNull() ?: continue
                val diff = abs(tMs - targetMillis)
                if (diff < bestDiff) {
                    bestDiff = diff
                    bestIdx = i
                }
            }
            if (bestIdx < 0 || temps.isNull(bestIdx)) return@runCatching null

            val tempC = temps.getDouble(bestIdx)
            val humidity = if (hums != null && bestIdx < hums.length() && !hums.isNull(bestIdx)) {
                hums.optInt(bestIdx, -1)
            } else -1
            val code = if (codes != null && bestIdx < codes.length() && !codes.isNull(bestIdx)) {
                codes.optInt(bestIdx, -1)
            } else -1
            val windKmh = if (winds != null && bestIdx < winds.length() && !winds.isNull(bestIdx)) {
                winds.optDouble(bestIdx, -1.0)
            } else -1.0

            WeatherSnapshot(
                hasData = true,
                temperatureCelsius = tempC,
                weatherCode = code,
                conditionLabel = mapWmoCodeToCondition(code),
                humidityPercent = humidity,
                windSpeedKmh = windKmh,
                isHistorical = true,
                isCurrentFallback = false,
                fetchedAtMillis = System.currentTimeMillis(),
                latitude = lat,
                longitude = lon,
                statusLabel = "Historical"
            )
        }.getOrNull()
    }

    private fun executeHttpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 5000
                requestMethod = "GET"
                doInput = true
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                return null
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun readDiskCache(context: Context, key: String, maxAgeMs: Long): WeatherSnapshot? {
        return runCatching {
            val file = File(File(context.cacheDir, DISK_CACHE_DIR), "$key.json")
            if (!file.exists()) return null
            val obj = JSONObject(file.readText())
            val snap = jsonToWeather(obj)
            if (!snap.hasData) return null
            if (maxAgeMs != Long.MAX_VALUE) {
                val age = System.currentTimeMillis() - snap.fetchedAtMillis
                if (age < 0 || age > maxAgeMs) return null
            }
            snap
        }.getOrNull()
    }

    private fun writeDiskCache(context: Context, key: String, snap: WeatherSnapshot) {
        runCatching {
            val dir = File(context.cacheDir, DISK_CACHE_DIR)
            if (!dir.exists()) dir.mkdirs()
            File(dir, "$key.json").writeText(weatherToJson(snap).toString())
            val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return@runCatching
            if (files.size > MAX_DISK_CACHE_FILES) {
                files.drop(MAX_DISK_CACHE_FILES).forEach { runCatching { it.delete() } }
            }
        }
    }

    fun weatherToJson(weather: WeatherSnapshot?): JSONObject {
        val w = weather ?: WeatherSnapshot()
        return JSONObject().apply {
            put("hasData", w.hasData)
            put("temperatureCelsius", w.temperatureCelsius)
            put("weatherCode", w.weatherCode)
            put("conditionLabel", w.conditionLabel)
            put("humidityPercent", w.humidityPercent)
            put("windSpeedKmh", w.windSpeedKmh)
            put("isHistorical", w.isHistorical)
            put("isCurrentFallback", w.isCurrentFallback)
            put("fetchedAtMillis", w.fetchedAtMillis)
            put("latitude", w.latitude)
            put("longitude", w.longitude)
            put("statusLabel", w.statusLabel)
        }
    }

    fun jsonToWeather(obj: JSONObject?): WeatherSnapshot {
        if (obj == null) return WeatherSnapshot()
        return WeatherSnapshot(
            hasData = obj.optBoolean("hasData", false),
            temperatureCelsius = obj.optDouble("temperatureCelsius", 0.0),
            weatherCode = obj.optInt("weatherCode", -1),
            conditionLabel = obj.optString("conditionLabel", ""),
            humidityPercent = obj.optInt("humidityPercent", -1),
            windSpeedKmh = obj.optDouble("windSpeedKmh", -1.0),
            isHistorical = obj.optBoolean("isHistorical", false),
            isCurrentFallback = obj.optBoolean("isCurrentFallback", false),
            fetchedAtMillis = obj.optLong("fetchedAtMillis", 0L),
            latitude = obj.optDouble("latitude", 0.0),
            longitude = obj.optDouble("longitude", 0.0),
            statusLabel = obj.optString("statusLabel", "")
        )
    }

    fun mapWmoCodeToCondition(code: Int): String {
        return when (code) {
            0 -> "Clear Sky"
            1 -> "Mainly Clear"
            2 -> "Partly Cloudy"
            3 -> "Cloudy"
            45, 48 -> "Foggy"
            51, 53, 55, 56, 57 -> "Drizzle"
            61, 63, 65, 66, 67 -> "Rainy"
            71, 73, 75, 77, 85, 86 -> "Snowy"
            80, 81, 82 -> "Rain Showers"
            95, 96, 99 -> "Thunderstorm"
            else -> ""
        }
    }

    fun formatTemperature(tempCelsius: Double, unit: TemperatureUnit): String {
        return when (unit) {
            TemperatureUnit.CELSIUS -> "${tempCelsius.roundToInt()}°C"
            TemperatureUnit.FAHRENHEIT -> "${((tempCelsius * 9.0 / 5.0) + 32.0).roundToInt()}°F"
        }
    }

    fun formatWindSpeed(windKmh: Double): String {
        if (!windKmh.isFinite() || windKmh < 0.0) return "Unavailable"
        return "${windKmh.roundToInt()} km/h"
    }

    fun formatAltitude(gps: GpsSnapshot, unit: AltitudeUnit): String {
        if (!gps.hasAltitude || !gps.altitudeMeters.isFinite()) {
            return "Unavailable"
        }
        return when (unit) {
            AltitudeUnit.METRES -> "${gps.altitudeMeters.roundToInt()} m"
            AltitudeUnit.FEET -> "${(gps.altitudeMeters * 3.28084).roundToInt()} ft"
        }
    }
}
