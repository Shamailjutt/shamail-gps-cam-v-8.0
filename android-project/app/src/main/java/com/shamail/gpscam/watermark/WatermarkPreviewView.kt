package com.shamail.gpscam.watermark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View
import com.shamail.gpscam.data.GpsSnapshot
import com.shamail.gpscam.data.WatermarkConfig
import com.shamail.gpscam.data.WatermarkStyle
import com.shamail.gpscam.data.WeatherSnapshot
import com.shamail.gpscam.weather.OpenMeteoWeatherProvider
import kotlin.math.ceil

class WatermarkPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var config: WatermarkConfig = WatermarkConfig()
    private var gps: GpsSnapshot = GpsSnapshot()
    private var logoBitmap: Bitmap? = null
    private var weatherSnapshot: WeatherSnapshot? = null
    private var nowMillis: Long = System.currentTimeMillis()

    fun updateState(
        newConfig: WatermarkConfig,
        newGps: GpsSnapshot,
        newLogo: Bitmap?,
        currentMillis: Long = System.currentTimeMillis(),
        newWeather: WeatherSnapshot? = null
    ) {
        val layoutMayChange =
            config.showWatermark != newConfig.showWatermark ||
            config.watermarkStyle != newConfig.watermarkStyle ||
            config.showMapThumbnail != newConfig.showMapThumbnail ||
            config.watermarkSize != newConfig.watermarkSize ||
            config.fontScale != newConfig.fontScale ||
            config.showOrgHeading != newConfig.showOrgHeading ||
            config.showLocationTitle != newConfig.showLocationTitle ||
            config.showFullAddress != newConfig.showFullAddress ||
            config.showCoordinates != newConfig.showCoordinates ||
            config.showDateTime != newConfig.showDateTime ||
            config.showAccuracy != newConfig.showAccuracy ||
            config.showLogo != newConfig.showLogo ||
            config.premiumBottomMessageEnabled != newConfig.premiumBottomMessageEnabled ||
            config.premiumBottomMessage != newConfig.premiumBottomMessage ||
            config.premiumShowWeather != newConfig.premiumShowWeather ||
            config.premiumShowHumidity != newConfig.premiumShowHumidity ||
            config.premiumShowWindSpeed != newConfig.premiumShowWindSpeed ||
            config.premiumShowAltitude != newConfig.premiumShowAltitude ||
            config.premiumTemperatureUnit != newConfig.premiumTemperatureUnit ||
            config.premiumAltitudeUnit != newConfig.premiumAltitudeUnit

        config = newConfig
        gps = newGps
        logoBitmap = newLogo
        nowMillis = currentMillis
        if (newWeather != null && newWeather.hasData) {
            weatherSnapshot = newWeather
        }

        if (config.watermarkStyle == WatermarkStyle.GPS_MAP_CAMERA) {
            WatermarkRenderer.ensureMapCameraLogoLoaded(context)
            if (gps.hasFix && SatelliteMapThumbnailProvider.getCached(gps.latitude, gps.longitude) == null) {
                SatelliteMapThumbnailProvider.fetchAsync(context, gps.latitude, gps.longitude) {
                    invalidate()
                }
            }
        } else if (config.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM) {
            GpsCamPremiumRenderer.ensureLogoLoaded(context)
            if (gps.hasFix) {
                if (SatelliteMapThumbnailProvider.getCached(gps.latitude, gps.longitude) == null) {
                    SatelliteMapThumbnailProvider.fetchAsync(context, gps.latitude, gps.longitude) {
                        invalidate()
                    }
                }
                val cachedWeather = OpenMeteoWeatherProvider.getCachedCurrent(gps.latitude, gps.longitude)
                if (cachedWeather != null && cachedWeather.hasData) {
                    weatherSnapshot = cachedWeather
                } else if (newWeather == null || !newWeather.hasData) {
                    OpenMeteoWeatherProvider.fetchCurrentAsync(context, gps.latitude, gps.longitude) { fetched ->
                        if (fetched != null && fetched.hasData) {
                            weatherSnapshot = fetched
                            requestLayout()
                            invalidate()
                        }
                    }
                }
            } else {
                weatherSnapshot = null
            }
        }

        if (layoutMayChange) {
            requestLayout()
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val specWidth = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(240)
        if (!config.showWatermark) {
            setMeasuredDimension(specWidth, resolveSize(0, heightMeasureSpec))
            return
        }
        val activeWeather = if (config.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM) {
            resolvedWeatherForGps()
        } else {
            null
        }
        val neededHeight = WatermarkRenderer.drawWatermarkOverlay(
            canvas = null,
            containerWidth = specWidth.toFloat(),
            containerHeight = 0f,
            config = config,
            gps = gps,
            logoBitmap = logoBitmap,
            nowMillis = nowMillis,
            anchorToBottom = false,
            weather = activeWeather
        )
        val resolvedHeight = resolveSize(ceil(neededHeight).toInt().coerceAtLeast(48), heightMeasureSpec)
        setMeasuredDimension(specWidth, resolvedHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!config.showWatermark) return
        val needsMap =
            config.watermarkStyle == WatermarkStyle.GPS_MAP_CAMERA ||
            config.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM
        val mapThumb = if (needsMap && gps.hasFix) {
            SatelliteMapThumbnailProvider.getCached(gps.latitude, gps.longitude)
        } else {
            null
        }
        val activeWeather = if (config.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM) {
            resolvedWeatherForGps()
        } else {
            null
        }
        WatermarkRenderer.drawWatermarkOverlay(
            canvas = canvas,
            containerWidth = width.toFloat(),
            containerHeight = height.toFloat(),
            config = config,
            gps = gps,
            logoBitmap = logoBitmap,
            nowMillis = nowMillis,
            anchorToBottom = false,
            mapThumbnailBitmap = mapThumb,
            weather = activeWeather
        )
    }

    private fun resolvedWeatherForGps(): WeatherSnapshot? {
        if (!gps.hasFix) return null
        val cached = OpenMeteoWeatherProvider.getCachedCurrent(gps.latitude, gps.longitude)
        if (cached != null && cached.hasData) return cached
        return weatherSnapshot
    }
}
