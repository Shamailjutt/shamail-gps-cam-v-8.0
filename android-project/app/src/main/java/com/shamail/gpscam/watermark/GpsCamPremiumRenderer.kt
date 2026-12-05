package com.shamail.gpscam.watermark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import com.shamail.gpscam.R
import com.shamail.gpscam.data.CoordFormat
import com.shamail.gpscam.data.GpsSnapshot
import com.shamail.gpscam.data.WatermarkConfig
import com.shamail.gpscam.data.WatermarkPosition
import com.shamail.gpscam.data.WatermarkSize
import com.shamail.gpscam.data.WeatherSnapshot
import com.shamail.gpscam.weather.OpenMeteoWeatherProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Isolated renderer for the THIRD watermark template: WatermarkStyle.GPS_CAM_PREMIUM.
 * Completely separate from CLASSIC_CARD (Original GPS Cam) and GPS_MAP_CAMERA.
 */
object GpsCamPremiumRenderer {

    @Volatile
    private var cachedPremiumLogoBitmap: Bitmap? = null

    @Volatile
    private var premiumLogoChecked: Boolean = false

    fun ensureLogoLoaded(context: Context): Bitmap? {
        val existing = cachedPremiumLogoBitmap
        if (existing != null && !existing.isRecycled) return existing
        if (!premiumLogoChecked) {
            premiumLogoChecked = true
            cachedPremiumLogoBitmap = runCatching {
                BitmapFactory.decodeResource(context.resources, R.drawable.gps_cam_premium_logo)
            }.getOrNull()
        }
        return cachedPremiumLogoBitmap
    }

    enum class MetricKind {
        COORDINATES,
        ALTITUDE,
        WEATHER,
        HUMIDITY,
        WIND
    }

    data class MetricColumn(
        val kind: MetricKind,
        val rect: RectF,
        val labelLayout: StaticLayout,
        val primaryLayout: StaticLayout,
        val secondaryLayout: StaticLayout?,
        val weatherCode: Int = -1,
        val weatherHasData: Boolean = false
    )

    data class MeasuredPremiumLayout(
        val outerMargin: Float,
        val unit: Float,
        val cornerRadius: Float,
        val cardRect: RectF,
        val leftColDividerX: Float,
        val mapRect: RectF,
        val scanBoxRect: RectF,
        val scanQrRect: RectF?,
        val scanCaptionLayout: StaticLayout,
        val hasValidCoords: Boolean,
        val topTitleLayout: StaticLayout?,
        val topSubtitleLayout: StaticLayout?,
        val brandIconRect: RectF,
        val brandLine1Layout: StaticLayout,
        val brandLine2Layout: StaticLayout,
        val brandSepX: Float,
        val topDividerY: Float,
        val columns: List<MetricColumn>,
        val attributionLayout: StaticLayout?,
        val attributionY: Float,
        val midDividerY: Float,
        val dateRowY: Float,
        val dateLayout: StaticLayout?,
        val timeLayout: StaticLayout?,
        val dateTimeSepX: Float,
        val msgCapsuleRect: RectF?,
        val msgLayout: StaticLayout?,
        val totalVisualHeight: Float
    )

    fun measure(
        containerWidth: Float,
        containerHeight: Float,
        config: WatermarkConfig,
        gps: GpsSnapshot,
        weather: WeatherSnapshot?,
        nowMillis: Long,
        anchorToBottom: Boolean
    ): MeasuredPremiumLayout {
        val outerMargin = (containerWidth * 0.025f).coerceAtLeast(8f)
        val availableWidth = (containerWidth - outerMargin * 2f).coerceAtLeast(160f)
        val baseFraction = when (config.watermarkSize) {
            WatermarkSize.SMALL -> 0.84f
            WatermarkSize.MEDIUM -> 0.95f
            WatermarkSize.LARGE -> 0.99f
        }
        val isFullLandscapePhoto =
            anchorToBottom && containerHeight >= containerWidth * 0.45f && containerWidth > containerHeight
        val cardWidth = if (isFullLandscapePhoto) {
            min(availableWidth * baseFraction, containerHeight * 1.68f).coerceAtLeast(220f)
        } else {
            availableWidth * baseFraction
        }

        // Reference scale based on ~560 logical units width for crisp balanced proportions
        val unit = (cardWidth / 560f) * config.fontScale.coerceIn(0.85f, 1.25f)
        val cornerRadius = (15f * unit).coerceAtLeast(9f)
        val padX = (13f * unit).coerceAtLeast(7f)
        val padY = (11f * unit).coerceAtLeast(6f)
        val colGap = (11f * unit).coerceAtLeast(6f)

        val leftColWidth = (cardWidth * 0.245f).coerceIn(112f * unit, 152f * unit)
        val rightColLeftOffset = padX + leftColWidth + colGap
        val leftColDividerXOffset = padX + leftColWidth + (colGap * 0.5f)
        val rightColWidth = (cardWidth - rightColLeftOffset - padX).coerceAtLeast(140f)

        val shadowR = (1.4f * unit).coerceAtLeast(0.7f)
        val shadowDy = (0.6f * unit).coerceAtLeast(0.3f)
        val shadowColor = Color.argb(145, 0, 0, 0)

        // ---------- TOP RIGHT BRANDING ("GPS Cam / by Shamail" + glossy icon) ----------
        val brandIconSize = (28f * unit).coerceAtLeast(16f)
        val brandGap = (7f * unit).coerceAtLeast(4f)
        val brandSepPad = (7f * unit).coerceAtLeast(4f)
        val brandLine1Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (15.5f * unit).coerceAtLeast(9.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setShadowLayer(shadowR, 0f, shadowDy, shadowColor)
        }
        val brandLine2Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0")
            textSize = (10.5f * unit).coerceAtLeast(7f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
            setShadowLayer(shadowR, 0f, shadowDy, shadowColor)
        }
        val bLine1Text = "GPS Cam"
        val bLine2Text = "by Shamail"
        val b1W = ceil(Layout.getDesiredWidth(bLine1Text, brandLine1Paint)).toInt().coerceAtLeast(30)
        val b2W = ceil(Layout.getDesiredWidth(bLine2Text, brandLine2Paint)).toInt().coerceAtLeast(30)
        val brandTextW = maxOf(b1W, b2W)
        val brandLine1Layout = buildLtrLayout(bLine1Text, brandLine1Paint, brandTextW, 1)
        val brandLine2Layout = buildLtrLayout(bLine2Text, brandLine2Paint, brandTextW, 1)
        val totalBrandW = brandIconSize + brandSepPad * 2f + 1.5f * unit + brandTextW
        val brandTextH = brandLine1Layout.height + brandLine2Layout.height + (4f * unit)
        val brandBlockH = maxOf(brandIconSize, brandTextH)

        // ---------- TOP LEFT LOCATION HEADER ----------
        val pinSlotW = (18f * unit).coerceAtLeast(11f)
        val locTextMaxW = (rightColWidth - totalBrandW - brandGap - pinSlotW - (6f * unit)).toInt().coerceAtLeast(70)
        val headlineText = buildPremiumHeadlineWithFlag(gps)
        val subtitleText = buildPremiumSubtitle(gps)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (19.0f * unit).coerceAtLeast(11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setShadowLayer(shadowR, 0f, shadowDy, shadowColor)
        }
        val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1")
            textSize = (11.8f * unit).coerceAtLeast(7.8f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            setShadowLayer(shadowR, 0f, shadowDy, shadowColor)
        }

        val topTitleLayout = if (config.showLocationTitle) {
            buildLtrLayout(headlineText, titlePaint, locTextMaxW, 1)
        } else null
        val topSubtitleLayout = if (config.showFullAddress && subtitleText.isNotBlank()) {
            buildLtrLayout(subtitleText, subtitlePaint, locTextMaxW, 1)
        } else null

        val locBlockH = (topTitleLayout?.height ?: 0) +
            (if (topTitleLayout != null && topSubtitleLayout != null) (2f * unit) else 0f) +
            (topSubtitleLayout?.height ?: 0)
        val headerBlockH = maxOf(brandBlockH, locBlockH, 26f * unit)

        var cursorY = padY + headerBlockH + (7f * unit)
        val topDividerRelY = cursorY
        cursorY += (7f * unit)

        // ---------- MIDDLE 5-COLUMN INFO GRID ----------
        val activeKinds = mutableListOf<MetricKind>()
        if (config.showCoordinates) activeKinds.add(MetricKind.COORDINATES)
        if (config.premiumShowAltitude) activeKinds.add(MetricKind.ALTITUDE)
        if (config.premiumShowWeather) activeKinds.add(MetricKind.WEATHER)
        if (config.premiumShowHumidity) activeKinds.add(MetricKind.HUMIDITY)
        if (config.premiumShowWindSpeed) activeKinds.add(MetricKind.WIND)

        val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A5B4CE")
            textSize = (10.2f * unit).coerceAtLeast(7f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val valuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (13.4f * unit).coerceAtLeast(8.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setShadowLayer(shadowR, 0f, shadowDy, shadowColor)
        }
        val compactValuePaint = TextPaint(valuePaint).apply {
            textSize = (11.5f * unit).coerceAtLeast(7.8f)
        }
        val subValPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0")
            textSize = (10.2f * unit).coerceAtLeast(6.8f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val unavailValPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1")
            textSize = (9.8f * unit).coerceAtLeast(6.6f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        val iconBoxH = (20f * unit).coerceAtLeast(13f)
        val colIconGap = (3.5f * unit).coerceAtLeast(2f)
        val colLabelGap = (2.5f * unit).coerceAtLeast(1.5f)
        val measuredColumns = mutableListOf<MetricColumn>()

        if (activeKinds.isNotEmpty()) {
            // Give Coordinates slightly more relative weight so lat/lon stay crisp on 2 lines without wrapping
            val weights = activeKinds.map { if (it == MetricKind.COORDINATES) 1.38f else 0.92f }
            val totalWeight = weights.sum().coerceAtLeast(1f)
            var colX = rightColLeftOffset
            var maxColContentH = 0f

            val tempColumns = ArrayList<Triple<MetricKind, RectF, Triple<StaticLayout, StaticLayout, StaticLayout?>>>(activeKinds.size)

            activeKinds.forEachIndexed { index, kind ->
                val colW = rightColWidth * (weights[index] / totalWeight)
                val innerColW = (colW - (8f * unit)).toInt().coerceAtLeast(36)

                val labelText: String
                val primaryLayout: StaticLayout
                val secondaryLayout: StaticLayout?

                when (kind) {
                    MetricKind.COORDINATES -> {
                        labelText = "Lat / Long"
                        if (gps.hasFix) {
                            val (latStr, lonStr) = formatTwoLineCoords(config, gps)
                            primaryLayout = buildCenteredLayout("$latStr\n$lonStr", compactValuePaint, innerColW, 2)
                            secondaryLayout = null
                        } else {
                            primaryLayout = buildCenteredLayout("Unavailable", unavailValPaint, innerColW, 2)
                            secondaryLayout = null
                        }
                    }
                    MetricKind.ALTITUDE -> {
                        labelText = "Altitude"
                        if (gps.hasFix && gps.hasAltitude && gps.altitudeMeters.isFinite()) {
                            val altStr = OpenMeteoWeatherProvider.formatAltitude(gps, config.premiumAltitudeUnit)
                            primaryLayout = buildCenteredLayout(altStr, valuePaint, innerColW, 1)
                            val refText = if (gps.isMslAltitude) "MSL" else "WGS84"
                            secondaryLayout = buildCenteredLayout(refText, subValPaint, innerColW, 1)
                        } else {
                            primaryLayout = buildCenteredLayout("Altitude\nUnavailable", unavailValPaint, innerColW, 2)
                            secondaryLayout = null
                        }
                    }
                    MetricKind.WEATHER -> {
                        labelText = "Weather"
                        if (weather != null && weather.hasData) {
                            val tStr = OpenMeteoWeatherProvider.formatTemperature(
                                weather.temperatureCelsius,
                                config.premiumTemperatureUnit
                            )
                            primaryLayout = buildCenteredLayout(tStr, valuePaint, innerColW, 1)
                            val cond = when {
                                weather.isHistorical && weather.conditionLabel.isNotBlank() ->
                                    "${weather.conditionLabel} (Hist.)"
                                weather.isHistorical -> "Historical"
                                weather.conditionLabel.isNotBlank() -> weather.conditionLabel
                                else -> null
                            }
                            secondaryLayout = cond?.let { buildCenteredLayout(it, subValPaint, innerColW, 2) }
                        } else {
                            primaryLayout = buildCenteredLayout("Weather\nUnavailable", unavailValPaint, innerColW, 2)
                            secondaryLayout = null
                        }
                    }
                    MetricKind.HUMIDITY -> {
                        labelText = "Humidity"
                        if (weather != null && weather.hasData && weather.humidityPercent in 0..100) {
                            primaryLayout = buildCenteredLayout("${weather.humidityPercent}%", valuePaint, innerColW, 1)
                            secondaryLayout = null
                        } else {
                            primaryLayout = buildCenteredLayout("Unavailable", unavailValPaint, innerColW, 2)
                            secondaryLayout = null
                        }
                    }
                    MetricKind.WIND -> {
                        labelText = "Wind"
                        if (weather != null && weather.hasData && weather.windSpeedKmh >= 0.0) {
                            val wStr = OpenMeteoWeatherProvider.formatWindSpeed(weather.windSpeedKmh)
                            primaryLayout = buildCenteredLayout(wStr, valuePaint, innerColW, 1)
                            secondaryLayout = null
                        } else {
                            primaryLayout = buildCenteredLayout("Unavailable", unavailValPaint, innerColW, 2)
                            secondaryLayout = null
                        }
                    }
                }

                val lblLayout = buildCenteredLayout(labelText, labelPaint, innerColW, 1)
                val colH = iconBoxH + colIconGap + lblLayout.height + colLabelGap + primaryLayout.height +
                    (if (secondaryLayout != null) (1.5f * unit) + secondaryLayout.height else 0f)
                if (colH > maxColContentH) maxColContentH = colH

                tempColumns.add(
                    Triple(
                        kind,
                        RectF(colX, cursorY, colX + colW, cursorY),
                        Triple(lblLayout, primaryLayout, secondaryLayout)
                    )
                )
                colX += colW
            }

            tempColumns.forEach { (kind, rect, layouts) ->
                rect.bottom = cursorY + maxColContentH
                measuredColumns.add(
                    MetricColumn(
                        kind = kind,
                        rect = rect,
                        labelLayout = layouts.first,
                        primaryLayout = layouts.second,
                        secondaryLayout = layouts.third,
                        weatherCode = weather?.weatherCode ?: -1,
                        weatherHasData = weather?.hasData == true
                    )
                )
            }
            cursorY += maxColContentH + (3f * unit)
        }

        // Open-Meteo attribution when any weather column is visible
        val showOpenMeteoAttr = config.premiumShowWeather || config.premiumShowHumidity || config.premiumShowWindSpeed
        var attributionLayout: StaticLayout? = null
        var attributionRelY = cursorY
        if (showOpenMeteoAttr) {
            val attrPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#8B9BB4")
                textSize = (7.8f * unit).coerceAtLeast(5.8f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            }
            val attrText = "Weather by Open-Meteo"
            val attrW = ceil(Layout.getDesiredWidth(attrText, attrPaint)).toInt().coerceAtLeast(50)
            attributionLayout = buildLtrLayout(attrText, attrPaint, attrW, 1)
            attributionRelY = cursorY
            cursorY += attributionLayout.height + (4f * unit)
        } else {
            cursorY += (3f * unit)
        }

        val midDividerRelY = cursorY
        cursorY += (6.5f * unit)

        // ---------- DATE & TIME ROW ----------
        var dateLayout: StaticLayout? = null
        var timeLayout: StaticLayout? = null
        var dateRowRelY = cursorY
        var dateTimeSepRelX = rightColLeftOffset + rightColWidth * 0.5f

        if (config.showDateTime) {
            val (dateText, timeText) = formatPremiumDateAndTime(config, gps, nowMillis)
            val dtPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#F1F5F9")
                textSize = (13.0f * unit).coerceAtLeast(8.2f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                setShadowLayer(shadowR, 0f, shadowDy, shadowColor)
            }
            val dtIconSize = (15f * unit).coerceAtLeast(9.5f)
            val dtIconGap = (6f * unit).coerceAtLeast(4f)
            val maxHalfW = (rightColWidth * 0.44f - dtIconSize - dtIconGap).toInt().coerceAtLeast(55)
            val desiredDateW = ceil(Layout.getDesiredWidth(dateText, dtPaint)).toInt().coerceIn(20, maxHalfW)
            val maxTimeW = (rightColWidth - dtIconSize * 2f - dtIconGap * 2f - desiredDateW - (26f * unit)).toInt().coerceAtLeast(60)
            val desiredTimeW = ceil(Layout.getDesiredWidth(timeText, dtPaint)).toInt().coerceIn(20, maxTimeW)

            dateLayout = buildLtrLayout(dateText, dtPaint, desiredDateW, 1)
            timeLayout = buildLtrLayout(timeText, dtPaint, desiredTimeW, 1)
            val rowH = maxOf(dtIconSize, dateLayout.height.toFloat(), timeLayout.height.toFloat())
            dateRowRelY = cursorY
            cursorY += rowH + (7.5f * unit)
        } else {
            cursorY += (2f * unit)
        }

        // ---------- BOTTOM CUSTOM MESSAGE CAPSULE (ONLY AFFECTS GPS_CAM_PREMIUM) ----------
        val msgText = config.premiumBottomMessage.trim()
        var msgLayout: StaticLayout? = null
        var msgCapsuleRelRect: RectF? = null

        if (config.premiumBottomMessageEnabled && msgText.isNotEmpty()) {
            val msgPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (11.5f * unit).coerceAtLeast(7.8f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setShadowLayer(shadowR, 0f, shadowDy, shadowColor)
            }
            val capsulePadX = (14f * unit).coerceAtLeast(8f)
            val capsulePadY = (5.5f * unit).coerceAtLeast(3.5f)
            val desiredTextW = ceil(Layout.getDesiredWidth(msgText, msgPaint)).toInt().coerceAtLeast(30)
            // Leave room for short flanking lines when short, or expand safely up to full width for long text
            val maxTextW = (rightColWidth - capsulePadX * 2f).toInt().coerceAtLeast(80)
            val minLineSpace = if (desiredTextW + (72f * unit) <= maxTextW) desiredTextW else maxTextW

            msgLayout = StaticLayout.Builder.obtain(msgText, 0, msgText.length, msgPaint, minLineSpace)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(TextDirectionHeuristics.LTR)
                .setLineSpacing(0f, 1.08f)
                .setIncludePad(false)
                .setMaxLines(3)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()

            val capsuleH = (msgLayout.height + capsulePadY * 2f).coerceAtLeast(24f * unit)
            msgCapsuleRelRect = RectF(
                rightColLeftOffset,
                cursorY,
                rightColLeftOffset + rightColWidth,
                cursorY + capsuleH
            )
            cursorY += capsuleH + padY
        } else {
            cursorY += (padY * 0.7f)
        }

        // ---------- LEFT COLUMN: SATELLITE MAP + SCAN FOR LOCATION (QR CAPSULE) ----------
        val scanBoxH = (36f * unit).coerceAtLeast(26f)
        val mapQrGap = (7.5f * unit).coerceAtLeast(5f)
        val minLeftTotalH = leftColWidth * 0.85f + mapQrGap + scanBoxH + padY * 2f
        val cardHeight = maxOf(cursorY, minLeftTotalH)

        val cardLeft = when (config.watermarkPosition) {
            WatermarkPosition.BOTTOM_LEFT -> outerMargin
            WatermarkPosition.BOTTOM_CENTER -> (containerWidth - cardWidth) / 2f
            WatermarkPosition.BOTTOM_RIGHT -> containerWidth - outerMargin - cardWidth
        }
        val cardTop = if (anchorToBottom) {
            (containerHeight - outerMargin - cardHeight).coerceAtLeast(4f)
        } else {
            0f
        }
        val cardRect = RectF(cardLeft, cardTop, cardLeft + cardWidth, cardTop + cardHeight)

        // Left column absolute rects
        val leftX = cardRect.left + padX
        val scanBottom = cardRect.bottom - padY
        val scanTop = scanBottom - scanBoxH
        val scanBoxRect = RectF(leftX, scanTop, leftX + leftColWidth, scanBottom)

        val mapTop = cardRect.top + padY
        val mapBottom = (scanTop - mapQrGap).coerceAtLeast(mapTop + 48f * unit)
        val mapRect = RectF(leftX, mapTop, leftX + leftColWidth, mapBottom)

        val hasValidCoords = hasValidCoordinates(gps)
        val qrPad = (3.5f * unit).coerceAtLeast(2f)
        val qrSide = (scanBoxH - qrPad * 2f).coerceAtLeast(18f)
        val scanQrRect = if (hasValidCoords) {
            RectF(
                scanBoxRect.left + (5.5f * unit),
                scanBoxRect.centerY() - qrSide / 2f,
                scanBoxRect.left + (5.5f * unit) + qrSide,
                scanBoxRect.centerY() + qrSide / 2f
            )
        } else {
            null
        }

        val scanTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (hasValidCoords) Color.WHITE else Color.parseColor("#CBD5E1")
            textSize = (10.2f * unit).coerceAtLeast(6.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setShadowLayer(shadowR, 0f, shadowDy, shadowColor)
        }
        val scanTextLeft = if (scanQrRect != null) scanQrRect.right + (5f * unit) else scanBoxRect.left + (6f * unit)
        val scanTextWidth = (scanBoxRect.right - (5f * unit) - scanTextLeft).toInt().coerceAtLeast(24)
        val scanCaption = if (hasValidCoords) "Scan for Location" else "Location Unavailable"
        val scanCaptionLayout = StaticLayout.Builder.obtain(
            scanCaption,
            0,
            scanCaption.length,
            scanTextPaint,
            scanTextWidth
        )
            .setAlignment(if (scanQrRect != null) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.LTR)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

        // Shift right-column relative coords into absolute card coordinates
        val brandRight = cardRect.right - padX
        val brandIconLeft = brandRight - totalBrandW
        val brandIconTop = cardRect.top + padY + (headerBlockH - brandIconSize) / 2f
        val brandIconRect = RectF(brandIconLeft, brandIconTop, brandIconLeft + brandIconSize, brandIconTop + brandIconSize)
        val brandSepX = brandIconRect.right + brandSepPad

        val absCols = measuredColumns.map { col ->
            col.copy(
                rect = RectF(
                    cardLeft + col.rect.left,
                    cardTop + col.rect.top,
                    cardLeft + col.rect.right,
                    cardTop + col.rect.bottom
                )
            )
        }

        val absMsgRect = msgCapsuleRelRect?.let {
            RectF(cardLeft + it.left, cardTop + it.top, cardLeft + it.right, cardTop + it.bottom)
        }

        // Compute centered separator X for Date | Time row
        if (dateLayout != null && timeLayout != null) {
            val dtIconSize = (15f * unit).coerceAtLeast(9.5f)
            val dtIconGap = (6f * unit).coerceAtLeast(4f)
            val dateW = dtIconSize + dtIconGap + (dateLayout.getLineRight(0) - dateLayout.getLineLeft(0))
            val timeW = dtIconSize + dtIconGap + (timeLayout.getLineRight(0) - timeLayout.getLineLeft(0))
            val pairGap = (20f * unit).coerceAtLeast(10f)
            val totalDtW = dateW + pairGap + timeW
            val groupLeft = cardLeft + rightColLeftOffset + ((rightColWidth - totalDtW) / 2f).coerceAtLeast(0f)
            dateTimeSepRelX = groupLeft + dateW + (pairGap * 0.5f)
        }

        return MeasuredPremiumLayout(
            outerMargin = outerMargin,
            unit = unit,
            cornerRadius = cornerRadius,
            cardRect = cardRect,
            leftColDividerX = cardLeft + leftColDividerXOffset,
            mapRect = mapRect,
            scanBoxRect = scanBoxRect,
            scanQrRect = scanQrRect,
            scanCaptionLayout = scanCaptionLayout,
            hasValidCoords = hasValidCoords,
            topTitleLayout = topTitleLayout,
            topSubtitleLayout = topSubtitleLayout,
            brandIconRect = brandIconRect,
            brandLine1Layout = brandLine1Layout,
            brandLine2Layout = brandLine2Layout,
            brandSepX = brandSepX,
            topDividerY = cardTop + topDividerRelY,
            columns = absCols,
            attributionLayout = attributionLayout,
            attributionY = cardTop + attributionRelY,
            midDividerY = cardTop + midDividerRelY,
            dateRowY = cardTop + dateRowRelY,
            dateLayout = dateLayout,
            timeLayout = timeLayout,
            dateTimeSepX = dateTimeSepRelX,
            msgCapsuleRect = absMsgRect,
            msgLayout = msgLayout,
            totalVisualHeight = cardHeight
        )
    }

    fun draw(
        canvas: Canvas,
        measured: MeasuredPremiumLayout,
        config: WatermarkConfig,
        gps: GpsSnapshot,
        mapThumbnailBitmap: Bitmap?,
        forceOpaqueBackground: Boolean = false
    ) {
        val unit = measured.unit
        val cardRect = measured.cardRect
        val cr = measured.cornerRadius

        // 1. Translucent black glass card + subtle bottom blue glow inside rounded card clip
        val alphaInt = if (forceOpaqueBackground) {
            246
        } else {
            ((config.watermarkOpacity.coerceIn(30, 95) / 100f) * 255f).toInt().coerceIn(95, 245)
        }
        canvas.save()
        val cardClip = Path().apply { addRoundRect(cardRect, cr, cr, Path.Direction.CW) }
        canvas.clipPath(cardClip)

        val baseFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cardRect.left,
                cardRect.top,
                cardRect.left,
                cardRect.bottom,
                intArrayOf(
                    Color.argb(alphaInt, 10, 12, 17),
                    Color.argb(alphaInt, 8, 10, 15),
                    Color.argb((alphaInt + 10).coerceAtMost(248), 7, 13, 24)
                ),
                floatArrayOf(0f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
            style = Paint.Style.FILL
        }
        canvas.drawRect(cardRect, baseFill)

        // Subtle cyan-blue bottom edge luminescence matching reference screenshot
        val glowLeft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cardRect.left + cardRect.width() * 0.25f,
                cardRect.bottom,
                cardRect.width() * 0.42f,
                intArrayOf(
                    Color.argb(115, 14, 165, 233),
                    Color.argb(40, 37, 99, 235),
                    Color.argb(0, 10, 14, 24)
                ),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(
            RectF(cardRect.left, cardRect.bottom - cardRect.height() * 0.45f, cardRect.right, cardRect.bottom),
            glowLeft
        )
        val glowRight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cardRect.right - cardRect.width() * 0.08f,
                cardRect.bottom,
                cardRect.width() * 0.28f,
                intArrayOf(
                    Color.argb(85, 56, 189, 248),
                    Color.argb(0, 10, 14, 24)
                ),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(
            RectF(cardRect.left, cardRect.bottom - cardRect.height() * 0.35f, cardRect.right, cardRect.bottom),
            glowRight
        )
        canvas.restore()

        // Crisp outer border
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.25f * unit).coerceAtLeast(1f)
            shader = LinearGradient(
                cardRect.left,
                cardRect.top,
                cardRect.left,
                cardRect.bottom,
                intArrayOf(
                    Color.argb(150, 203, 213, 225),
                    Color.argb(110, 148, 163, 184),
                    Color.argb(175, 56, 189, 248)
                ),
                floatArrayOf(0f, 0.65f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(cardRect, cr, cr, borderPaint)

        // 2. Left Column: Real Satellite Map Thumbnail + Scan for Location QR Capsule
        val resolvedMapBmp = when {
            mapThumbnailBitmap != null && !mapThumbnailBitmap.isRecycled -> mapThumbnailBitmap
            gps.hasFix -> SatelliteMapThumbnailProvider.getCached(gps.latitude, gps.longitude)
            else -> null
        }
        drawLeftSatelliteMap(canvas, measured.mapRect, unit, gps, resolvedMapBmp)
        drawScanForLocationCapsule(canvas, measured, gps)

        // Vertical hairline separating Left Column and Right Column
        val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(80, 203, 213, 225)
            style = Paint.Style.STROKE
            strokeWidth = (0.95f * unit).coerceAtLeast(0.8f)
        }
        canvas.drawLine(
            measured.leftColDividerX,
            cardRect.top + (10f * unit),
            measured.leftColDividerX,
            cardRect.bottom - (10f * unit),
            hairlinePaint
        )

        // 3. Top Header Row (Location pin + Headline + Subtitle | App Logo + GPS Cam by Shamail)
        val rightColStart = measured.leftColDividerX + (5.5f * unit)
        val pinCenterX = rightColStart + (8f * unit)
        val pinH = (20f * unit).coerceAtLeast(12f)
        val headerBlockTop = cardRect.top + (11f * unit)
        val headerTextBlockH = (measured.topTitleLayout?.height ?: 0) +
            (if (measured.topTitleLayout != null && measured.topSubtitleLayout != null) (2f * unit) else 0f) +
            (measured.topSubtitleLayout?.height ?: 0)
        val headerAreaH = maxOf(measured.brandIconRect.height(), headerTextBlockH, pinH)
        val pinTipY = headerBlockTop + (headerAreaH + pinH) / 2f
        drawWhiteLocationPin(canvas, pinCenterX, pinTipY, pinH)

        var textY = headerBlockTop + ((headerAreaH - headerTextBlockH) / 2f).coerceAtLeast(0f)
        val locTextX = pinCenterX + (13f * unit)
        measured.topTitleLayout?.let { tLayout ->
            canvas.save()
            canvas.translate(locTextX, textY)
            tLayout.draw(canvas)
            canvas.restore()
            textY += tLayout.height + (2f * unit)
        }
        measured.topSubtitleLayout?.let { sLayout ->
            canvas.save()
            canvas.translate(locTextX, textY)
            sLayout.draw(canvas)
            canvas.restore()
        }

        drawBrandHeader(canvas, measured)

        // Top horizontal hairline
        val rightEdgeX = cardRect.right - (13f * unit)
        canvas.drawLine(rightColStart, measured.topDividerY, rightEdgeX, measured.topDividerY, hairlinePaint)

        // 4. Middle Info Columns (Lat/Long, Altitude, Weather, Humidity, Wind)
        measured.columns.forEachIndexed { idx, col ->
            if (idx > 0) {
                canvas.drawLine(
                    col.rect.left,
                    col.rect.top + (4f * unit),
                    col.rect.left,
                    col.rect.bottom - (2f * unit),
                    hairlinePaint
                )
            }
            drawMetricColumn(canvas, col, unit)
        }

        // Subtle Open-Meteo attribution
        measured.attributionLayout?.let { attr ->
            val attrX = rightEdgeX - (attr.getLineRight(0) - attr.getLineLeft(0)) - attr.getLineLeft(0)
            canvas.save()
            canvas.translate(attrX, measured.attributionY)
            attr.draw(canvas)
            canvas.restore()
        }

        // Mid horizontal hairline
        canvas.drawLine(rightColStart, measured.midDividerY, rightEdgeX, measured.midDividerY, hairlinePaint)

        // 5. Date & Time Row
        if (config.showDateTime && measured.dateLayout != null && measured.timeLayout != null) {
            drawDateTimeRow(canvas, measured, rightColStart, rightEdgeX - rightColStart, hairlinePaint)
        }

        // 6. Bottom Message Capsule (only if enabled & non-blank)
        val capRect = measured.msgCapsuleRect
        val msgLayout = measured.msgLayout
        if (capRect != null && msgLayout != null) {
            drawBottomMessageCapsule(canvas, capRect, msgLayout, unit)
        }
    }

    private fun drawLeftSatelliteMap(
        canvas: Canvas,
        mapRect: RectF,
        unit: Float,
        gps: GpsSnapshot,
        satelliteBitmap: Bitmap?
    ) {
        val mapRadius = (9f * unit).coerceAtLeast(6f)
        canvas.save()
        val clipPath = Path().apply {
            addRoundRect(mapRect, mapRadius, mapRadius, Path.Direction.CW)
        }
        canvas.clipPath(clipPath)

        if (satelliteBitmap != null && !satelliteBitmap.isRecycled && satelliteBitmap.width > 0 && satelliteBitmap.height > 0) {
            val dstRatio = (mapRect.width() / mapRect.height()).coerceAtLeast(0.2f)
            val srcW = satelliteBitmap.width.toFloat()
            val srcH = satelliteBitmap.height.toFloat()
            val srcRatio = srcW / srcH
            val srcRect = if (srcRatio > dstRatio) {
                val cropW = (srcH * dstRatio).toInt().coerceIn(1, satelliteBitmap.width)
                val left = (satelliteBitmap.width - cropW) / 2
                Rect(left, 0, left + cropW, satelliteBitmap.height)
            } else {
                val cropH = (srcW / dstRatio).toInt().coerceIn(1, satelliteBitmap.height)
                val top = (satelliteBitmap.height - cropH) / 2
                Rect(0, top, satelliteBitmap.width, top + cropH)
            }
            val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(satelliteBitmap, srcRect, mapRect, bmpPaint)

            // Crisp red pin centered on real location
            val pinH = min(mapRect.width(), mapRect.height()) * 0.30f
            WatermarkRenderer.drawRedLocationPin(
                canvas = canvas,
                cx = mapRect.centerX(),
                tipY = mapRect.centerY() + pinH * 0.16f,
                pinHeight = pinH
            )

            // Google attribution at bottom-left of real Google Satellite tile
            val googlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (11.5f * unit).coerceAtLeast(7f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setShadowLayer((2.5f * unit).coerceAtLeast(1.2f), 0f, (0.8f * unit), Color.argb(215, 0, 0, 0))
            }
            canvas.drawText(
                "Google",
                mapRect.left + (6f * unit),
                mapRect.bottom - (5.5f * unit),
                googlePaint
            )
        } else {
            // Honest dark panel when satellite tile is unavailable (NEVER fake a map)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(215, 16, 22, 34)
                style = Paint.Style.FILL
            }
            canvas.drawRect(mapRect, bgPaint)

            val qrBitmap = if (hasValidCoordinates(gps)) {
                WatermarkRenderer.getOrCreateLocationQrBitmap(gps.latitude, gps.longitude)
            } else {
                null
            }

            if (qrBitmap != null && !qrBitmap.isRecycled) {
                val outerPadX = (7f * unit).coerceAtLeast(4f)
                val outerPadY = (6f * unit).coerceAtLeast(4f)
                val captionGap = (4.5f * unit).coerceAtLeast(3f)
                val availTextW = (mapRect.width() - outerPadX * 2f).coerceAtLeast(24f)

                val captionText = "SCAN FOR LOCATION"
                val baseCaptionSize = (8.2f * unit).coerceAtLeast(5.8f)
                val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = baseCaptionSize
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    letterSpacing = 0.03f
                }
                val desiredCaptionW = Layout.getDesiredWidth(captionText, captionPaint)
                if (desiredCaptionW > availTextW && desiredCaptionW > 0f) {
                    captionPaint.textSize = (baseCaptionSize * (availTextW / desiredCaptionW)).coerceAtLeast(5f)
                }

                val captionWInt = availTextW.toInt().coerceAtLeast(24)
                val captionLayout = buildCenteredLayout(captionText, captionPaint, captionWInt, 2)

                val maxQrW = (mapRect.width() - outerPadX * 2f).coerceAtLeast(20f)
                val maxQrH = (mapRect.height() - outerPadY * 2f - captionLayout.height - captionGap).coerceAtLeast(20f)
                val qrBoxSide = min(maxQrW, maxQrH)

                val totalContentH = qrBoxSide + captionGap + captionLayout.height
                val qrTop = mapRect.centerY() - totalContentH / 2f
                val qrLeft = mapRect.centerX() - qrBoxSide / 2f
                val qrBoxRect = RectF(qrLeft, qrTop, qrLeft + qrBoxSide, qrTop + qrBoxSide)

                val qrBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                }
                canvas.drawRect(qrBoxRect, qrBgPaint)

                val quietPad = (qrBoxSide * 0.085f).coerceAtLeast(2.5f)
                val innerQr = RectF(
                    qrBoxRect.left + quietPad,
                    qrBoxRect.top + quietPad,
                    qrBoxRect.right - quietPad,
                    qrBoxRect.bottom - quietPad
                )
                val qrPaint = Paint().apply {
                    isAntiAlias = false
                    isFilterBitmap = false
                }
                canvas.drawBitmap(qrBitmap, null, innerQr, qrPaint)

                val captionY = qrBoxRect.bottom + captionGap
                canvas.save()
                canvas.translate(mapRect.centerX() - captionWInt / 2f, captionY)
                captionLayout.draw(canvas)
                canvas.restore()
            } else {
                val msg = "Location\nUnavailable"
                val msgPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#CBD5E1")
                    textSize = (10f * unit).coerceAtLeast(6.8f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }
                val wInt = (mapRect.width() - (10f * unit)).toInt().coerceAtLeast(30)
                val layout = buildCenteredLayout(msg, msgPaint, wInt, 2)
                canvas.save()
                canvas.translate(mapRect.centerX() - wInt / 2f, mapRect.centerY() - layout.height / 2f)
                layout.draw(canvas)
                canvas.restore()
            }
        }
        canvas.restore()

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(175, 226, 232, 240)
            style = Paint.Style.STROKE
            strokeWidth = (1.1f * unit).coerceAtLeast(1f)
        }
        canvas.drawRoundRect(mapRect, mapRadius, mapRadius, borderPaint)
    }

    private fun drawScanForLocationCapsule(
        canvas: Canvas,
        measured: MeasuredPremiumLayout,
        gps: GpsSnapshot
    ) {
        val unit = measured.unit
        val box = measured.scanBoxRect
        val radius = (8f * unit).coerceAtLeast(5f)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 12, 16, 26)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(box, radius, radius, fillPaint)

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(165, 203, 213, 225)
            style = Paint.Style.STROKE
            strokeWidth = (1.0f * unit).coerceAtLeast(0.9f)
        }
        canvas.drawRoundRect(box, radius, radius, strokePaint)

        val qrRect = measured.scanQrRect
        if (qrRect != null && measured.hasValidCoords) {
            val qrBitmap = WatermarkRenderer.getOrCreateLocationQrBitmap(gps.latitude, gps.longitude)
            if (qrBitmap != null && !qrBitmap.isRecycled) {
                val qrBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                }
                val qrRadius = (3.5f * unit).coerceAtLeast(2f)
                canvas.drawRoundRect(qrRect, qrRadius, qrRadius, qrBgPaint)

                val quietPad = (qrRect.width() * 0.08f).coerceAtLeast(1.5f)
                val innerQr = RectF(
                    qrRect.left + quietPad,
                    qrRect.top + quietPad,
                    qrRect.right - quietPad,
                    qrRect.bottom - quietPad
                )
                val qrPaint = Paint().apply {
                    isAntiAlias = false
                    isFilterBitmap = false
                }
                canvas.drawBitmap(qrBitmap, null, innerQr, qrPaint)
            }
        }

        val textLayout = measured.scanCaptionLayout
        val textX = if (qrRect != null) {
            qrRect.right + (5f * unit)
        } else {
            box.centerX() - textLayout.width / 2f
        }
        val textY = box.centerY() - textLayout.height / 2f
        canvas.save()
        canvas.translate(textX, textY)
        textLayout.draw(canvas)
        canvas.restore()
    }

    private fun drawWhiteLocationPin(canvas: Canvas, cx: Float, tipY: Float, pinHeight: Float) {
        val h = pinHeight.coerceAtLeast(12f)
        val r = h * 0.35f
        val cy = tipY - h + r
        val path = Path().apply {
            moveTo(cx, tipY)
            cubicTo(cx - r * 0.45f, tipY - h * 0.30f, cx - r * 1.15f, cy + r * 0.45f, cx - r, cy)
            arcTo(RectF(cx - r, cy - r, cx + r, cy + r), 180f, 180f, false)
            cubicTo(cx + r * 1.15f, cy + r * 0.45f, cx + r * 0.45f, tipY - h * 0.30f, cx, tipY)
            close()
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawPath(path, fillPaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0B0E14")
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, r * 0.36f, dotPaint)
    }

    private fun drawBrandHeader(canvas: Canvas, measured: MeasuredPremiumLayout) {
        val unit = measured.unit
        val iconRect = measured.brandIconRect
        val logoBmp = cachedPremiumLogoBitmap
        if (logoBmp != null && !logoBmp.isRecycled) {
            canvas.save()
            val iconRadius = (5.5f * unit).coerceAtLeast(3f)
            val clip = Path().apply { addRoundRect(iconRect, iconRadius, iconRadius, Path.Direction.CW) }
            canvas.clipPath(clip)
            val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(logoBmp, null, iconRect, bmpPaint)
            canvas.restore()
        }

        // Crisp vertical white separator bar between icon and "GPS Cam"
        val sepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = (1.3f * unit).coerceAtLeast(1f)
        }
        canvas.drawLine(
            measured.brandSepX,
            iconRect.top + (1f * unit),
            measured.brandSepX,
            iconRect.bottom - (1f * unit),
            sepPaint
        )

        val textStartX = measured.brandSepX + (7f * unit).coerceAtLeast(4f)
        val totalTextH = measured.brandLine1Layout.height + measured.brandLine2Layout.height + (3.5f * unit)
        val line1Y = iconRect.centerY() - totalTextH / 2f
        val line2Y = line1Y + measured.brandLine1Layout.height + (0.5f * unit)

        canvas.save()
        canvas.translate(textStartX, line1Y)
        measured.brandLine1Layout.draw(canvas)
        canvas.restore()

        val line2VisualW = (measured.brandLine2Layout.getLineRight(0) - measured.brandLine2Layout.getLineLeft(0))
            .coerceAtLeast(20f)
        val line2X = textStartX + ((measured.brandLine1Layout.getLineRight(0) - line2VisualW) * 0.5f).coerceAtLeast(0f)
        canvas.save()
        canvas.translate(line2X, line2Y)
        measured.brandLine2Layout.draw(canvas)
        canvas.restore()

        // Signature curved blue accent underline beneath "by Shamail"
        val arcStartX = textStartX - (2f * unit)
        val arcEndX = textStartX + maxOf(measured.brandLine1Layout.getLineRight(0), line2VisualW) + (3f * unit)
        val arcBaseY = line2Y + measured.brandLine2Layout.height + (2.5f * unit)
        val swoosh = Path().apply {
            moveTo(arcStartX, arcBaseY + (1.2f * unit))
            quadTo(
                (arcStartX + arcEndX) * 0.5f,
                arcBaseY - (2.4f * unit),
                arcEndX,
                arcBaseY + (0.4f * unit)
            )
        }
        val swooshPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (1.6f * unit).coerceAtLeast(1f)
            shader = LinearGradient(
                arcStartX,
                arcBaseY,
                arcEndX,
                arcBaseY,
                intArrayOf(
                    Color.parseColor("#38BDF8"),
                    Color.parseColor("#0EA5E9"),
                    Color.argb(60, 56, 189, 248)
                ),
                floatArrayOf(0f, 0.7f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(swoosh, swooshPaint)
    }

    private fun drawMetricColumn(canvas: Canvas, col: MetricColumn, unit: Float) {
        val cx = col.rect.centerX()
        val iconSize = (18f * unit).coerceAtLeast(11f)
        val iconCy = col.rect.top + iconSize * 0.55f

        when (col.kind) {
            MetricKind.COORDINATES -> drawCrosshairIcon(canvas, cx, iconCy, iconSize * 0.50f, unit)
            MetricKind.ALTITUDE -> drawMountainIcon(canvas, cx, iconCy, iconSize, unit)
            MetricKind.WEATHER -> drawWeatherIcon(canvas, cx, iconCy, iconSize, unit, col.weatherCode, col.weatherHasData)
            MetricKind.HUMIDITY -> drawDropletIcon(canvas, cx, iconCy, iconSize, unit)
            MetricKind.WIND -> drawWindIcon(canvas, cx, iconCy, iconSize, unit)
        }

        var drawY = col.rect.top + (20f * unit).coerceAtLeast(13f) + (3.5f * unit).coerceAtLeast(2f)
        canvas.save()
        canvas.translate(cx - col.labelLayout.width / 2f, drawY)
        col.labelLayout.draw(canvas)
        canvas.restore()

        drawY += col.labelLayout.height + (2.5f * unit).coerceAtLeast(1.5f)
        canvas.save()
        canvas.translate(cx - col.primaryLayout.width / 2f, drawY)
        col.primaryLayout.draw(canvas)
        canvas.restore()

        col.secondaryLayout?.let { sec ->
            drawY += col.primaryLayout.height + (1.5f * unit)
            canvas.save()
            canvas.translate(cx - sec.width / 2f, drawY)
            sec.draw(canvas)
            canvas.restore()
        }
    }

    private fun drawCrosshairIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, unit: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0")
            style = Paint.Style.STROKE
            strokeWidth = (1.35f * unit).coerceAtLeast(1f)
        }
        canvas.drawCircle(cx, cy, r * 0.72f, p)
        canvas.drawLine(cx - r, cy, cx - r * 0.42f, cy, p)
        canvas.drawLine(cx + r * 0.42f, cy, cx + r, cy, p)
        canvas.drawLine(cx, cy - r, cx, cy - r * 0.42f, p)
        canvas.drawLine(cx, cy + r * 0.42f, cx, cy + r, p)
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0")
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, (1.6f * unit).coerceAtLeast(1f), dot)
    }

    private fun drawMountainIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, unit: Float) {
        val w = size * 1.15f
        val h = size * 0.78f
        val baseY = cy + h * 0.42f
        val topY = cy - h * 0.50f

        val mainPeak = Path().apply {
            moveTo(cx - w * 0.48f, baseY)
            lineTo(cx - w * 0.08f, topY)
            lineTo(cx + w * 0.34f, baseY)
            close()
        }
        val sidePeak = Path().apply {
            moveTo(cx + w * 0.02f, baseY)
            lineTo(cx + w * 0.28f, cy - h * 0.18f)
            lineTo(cx + w * 0.50f, baseY)
            close()
        }
        val darkFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8")
            style = Paint.Style.FILL
        }
        canvas.drawPath(sidePeak, darkFill)

        val lightFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F1F5F9")
            style = Paint.Style.FILL
        }
        canvas.drawPath(mainPeak, lightFill)

        // Subtle mountain ridge shadow for two-tone look
        val ridge = Path().apply {
            moveTo(cx - w * 0.08f, topY)
            lineTo(cx + w * 0.34f, baseY)
            lineTo(cx - w * 0.04f, baseY)
            lineTo(cx + w * 0.03f, cy + h * 0.08f)
            close()
        }
        val ridgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#475569")
            style = Paint.Style.FILL
        }
        canvas.drawPath(ridge, ridgePaint)
    }

    private fun drawWeatherIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        size: Float,
        unit: Float,
        weatherCode: Int,
        hasData: Boolean
    ) {
        if (!hasData) {
            drawSimpleCloud(canvas, cx, cy, size * 0.85f, Color.parseColor("#94A3B8"))
            return
        }
        val sunColor = Color.parseColor("#FACC15")
        val showSun = weatherCode in listOf(0, 1, 2, -1)
        val showCloud = weatherCode !in listOf(0, 1)
        val showRain = weatherCode in 51..67 || weatherCode in 80..82 || weatherCode >= 95

        if (showSun) {
            val sunCx = if (showCloud) cx - size * 0.14f else cx
            val sunCy = if (showCloud) cy - size * 0.08f else cy
            val sunR = size * (if (showCloud) 0.25f else 0.29f)
            val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = sunColor
                style = Paint.Style.FILL
            }
            val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = sunColor
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = (1.35f * unit).coerceAtLeast(1f)
            }
            canvas.drawCircle(sunCx, sunCy, sunR, sunPaint)
            for (i in 0 until 8) {
                val angle = Math.toRadians(i * 45.0)
                val r1 = sunR * 1.30f
                val r2 = sunR * 1.65f
                canvas.drawLine(
                    (sunCx + cos(angle) * r1).toFloat(),
                    (sunCy + sin(angle) * r1).toFloat(),
                    (sunCx + cos(angle) * r2).toFloat(),
                    (sunCy + sin(angle) * r2).toFloat(),
                    rayPaint
                )
            }
        }
        if (showCloud) {
            val cloudColor = if (showRain) Color.parseColor("#CBD5E1") else Color.parseColor("#F1F5F9")
            drawSimpleCloud(canvas, cx + size * 0.06f, cy + size * 0.12f, size * 0.78f, cloudColor)
        }
        if (showRain) {
            val dropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#38BDF8")
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = (1.3f * unit).coerceAtLeast(1f)
            }
            val yTop = cy + size * 0.30f
            val yBot = cy + size * 0.46f
            canvas.drawLine(cx - size * 0.16f, yTop, cx - size * 0.22f, yBot, dropPaint)
            canvas.drawLine(cx + size * 0.04f, yTop, cx - size * 0.02f, yBot, dropPaint)
            canvas.drawLine(cx + size * 0.24f, yTop, cx + size * 0.18f, yBot, dropPaint)
        }
    }

    private fun drawSimpleCloud(canvas: Canvas, cx: Float, cy: Float, width: Float, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        val r = width * 0.26f
        canvas.drawCircle(cx - width * 0.18f, cy + r * 0.15f, r * 0.85f, paint)
        canvas.drawCircle(cx + width * 0.02f, cy - r * 0.25f, r * 1.05f, paint)
        canvas.drawCircle(cx + width * 0.24f, cy + r * 0.18f, r * 0.78f, paint)
        canvas.drawRect(
            cx - width * 0.22f,
            cy + r * 0.15f,
            cx + width * 0.26f,
            cy + r * 0.96f,
            paint
        )
    }

    private fun drawDropletIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, unit: Float) {
        val h = size * 0.86f
        val r = h * 0.36f
        val topY = cy - h * 0.50f
        val botCy = cy + h * 0.50f - r
        val path = Path().apply {
            moveTo(cx, topY)
            cubicTo(cx + r * 1.15f, botCy - r * 0.35f, cx + r, botCy + r * 0.35f, cx, botCy + r)
            cubicTo(cx - r, botCy + r * 0.35f, cx - r * 1.15f, botCy - r * 0.35f, cx, topY)
            close()
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cx, topY, cx, botCy + r,
                Color.parseColor("#38BDF8"),
                Color.parseColor("#0284C7"),
                Shader.TileMode.CLAMP
            )
            style = Paint.Style.FILL
        }
        canvas.drawPath(path, fillPaint)

        val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(175, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (1.1f * unit).coerceAtLeast(0.8f)
        }
        canvas.drawLine(cx - r * 0.35f, botCy - r * 0.1f, cx - r * 0.38f, botCy + r * 0.32f, shinePaint)
    }

    private fun drawWindIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, unit: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (1.5f * unit).coerceAtLeast(1.1f)
        }
        val w = size * 0.92f
        val y1 = cy - size * 0.16f
        val y2 = cy + size * 0.04f
        val y3 = cy + size * 0.24f

        canvas.drawLine(cx - w * 0.45f, y1, cx + w * 0.20f, y1, p)
        canvas.drawArc(
            RectF(cx + w * 0.06f, y1 - size * 0.20f, cx + w * 0.34f, y1),
            90f, -220f, false, p
        )
        canvas.drawLine(cx - w * 0.50f, y2, cx + w * 0.38f, y2, p)
        canvas.drawArc(
            RectF(cx + w * 0.22f, y2 - size * 0.20f, cx + w * 0.50f, y2),
            90f, -220f, false, p
        )
        canvas.drawLine(cx - w * 0.36f, y3, cx + w * 0.18f, y3, p)
        canvas.drawArc(
            RectF(cx + w * 0.04f, y3, cx + w * 0.30f, y3 + size * 0.18f),
            -90f, 220f, false, p
        )
    }

    private fun drawDateTimeRow(
        canvas: Canvas,
        measured: MeasuredPremiumLayout,
        rowLeft: Float,
        rowWidth: Float,
        hairlinePaint: Paint
    ) {
        val unit = measured.unit
        val dateLayout = measured.dateLayout ?: return
        val timeLayout = measured.timeLayout ?: return
        val iconSize = (15f * unit).coerceAtLeast(9.5f)
        val iconGap = (6f * unit).coerceAtLeast(4f)
        val dateTextW = (dateLayout.getLineRight(0) - dateLayout.getLineLeft(0)).coerceAtLeast(10f)
        val timeTextW = (timeLayout.getLineRight(0) - timeLayout.getLineLeft(0)).coerceAtLeast(10f)
        val dateGroupW = iconSize + iconGap + dateTextW
        val timeGroupW = iconSize + iconGap + timeTextW
        val sepGap = (20f * unit).coerceAtLeast(10f)
        val totalW = dateGroupW + sepGap + timeGroupW
        val startX = rowLeft + ((rowWidth - totalW) / 2f).coerceAtLeast(0f)
        val rowH = maxOf(iconSize, dateLayout.height.toFloat(), timeLayout.height.toFloat())
        val rowCy = measured.dateRowY + rowH / 2f

        // Calendar icon
        val calRect = RectF(startX, rowCy - iconSize / 2f, startX + iconSize, rowCy + iconSize / 2f)
        drawCalendarIcon(canvas, calRect, unit)

        val dateX = calRect.right + iconGap - dateLayout.getLineLeft(0)
        val dateY = rowCy - dateLayout.height / 2f
        canvas.save()
        canvas.translate(dateX, dateY)
        dateLayout.draw(canvas)
        canvas.restore()

        val sepX = startX + dateGroupW + sepGap * 0.5f
        canvas.drawLine(sepX, rowCy - rowH * 0.42f, sepX, rowCy + rowH * 0.42f, hairlinePaint)

        // Clock icon
        val clkLeft = startX + dateGroupW + sepGap
        val clkRadius = iconSize * 0.46f
        drawClockIcon(canvas, clkLeft + clkRadius, rowCy, clkRadius, unit)

        val timeX = clkLeft + iconSize + iconGap - timeLayout.getLineLeft(0)
        val timeY = rowCy - timeLayout.height / 2f
        canvas.save()
        canvas.translate(timeX, timeY)
        timeLayout.draw(canvas)
        canvas.restore()
    }

    private fun drawCalendarIcon(canvas: Canvas, rect: RectF, unit: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0")
            style = Paint.Style.STROKE
            strokeWidth = (1.2f * unit).coerceAtLeast(0.9f)
        }
        val body = RectF(rect.left, rect.top + rect.height() * 0.14f, rect.right, rect.bottom)
        val r = (2.2f * unit).coerceAtLeast(1.5f)
        canvas.drawRoundRect(body, r, r, p)
        val barY = body.top + body.height() * 0.30f
        canvas.drawLine(body.left, barY, body.right, barY, p)
        canvas.drawLine(body.left + body.width() * 0.28f, rect.top, body.left + body.width() * 0.28f, body.top + (1.5f * unit), p)
        canvas.drawLine(body.right - body.width() * 0.28f, rect.top, body.right - body.width() * 0.28f, body.top + (1.5f * unit), p)
    }

    private fun drawClockIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, unit: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (1.25f * unit).coerceAtLeast(0.9f)
        }
        canvas.drawCircle(cx, cy, r, p)
        canvas.drawLine(cx, cy, cx, cy - r * 0.55f, p)
        canvas.drawLine(cx, cy, cx + r * 0.45f, cy + r * 0.20f, p)
    }

    private fun drawBottomMessageCapsule(
        canvas: Canvas,
        capRect: RectF,
        msgLayout: StaticLayout,
        unit: Float
    ) {
        val capRadius = min(capRect.height() / 2f, 15f * unit)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 9, 13, 22)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(capRect, capRadius, capRadius, fillPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(155, 203, 213, 225)
            style = Paint.Style.STROKE
            strokeWidth = (1.0f * unit).coerceAtLeast(0.9f)
        }
        canvas.drawRoundRect(capRect, capRadius, capRadius, borderPaint)

        val msgX = capRect.centerX() - msgLayout.width / 2f
        val msgY = capRect.centerY() - msgLayout.height / 2f
        canvas.save()
        canvas.translate(msgX, msgY)
        msgLayout.draw(canvas)
        canvas.restore()

        // Draw crisp horizontal flanking hairlines inside the capsule beside the text when space permits
        if (msgLayout.lineCount == 1) {
            val actualTextW = (msgLayout.getLineRight(0) - msgLayout.getLineLeft(0)).coerceAtLeast(10f)
            val textVisualLeft = capRect.centerX() - actualTextW / 2f
            val textVisualRight = capRect.centerX() + actualTextW / 2f
            val lineGap = (12f * unit).coerceAtLeast(7f)
            val leftEdge = capRect.left + (14f * unit)
            val rightEdge = capRect.right - (14f * unit)
            val availLeft = textVisualLeft - lineGap - leftEdge
            val availRight = rightEdge - (textVisualRight + lineGap)
            if (availLeft >= 12f * unit && availRight >= 12f * unit) {
                val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(160, 203, 213, 225)
                    style = Paint.Style.STROKE
                    strokeWidth = (1.0f * unit).coerceAtLeast(0.85f)
                }
                val y = capRect.centerY()
                canvas.drawLine(leftEdge, y, textVisualLeft - lineGap, y, linePaint)
                canvas.drawLine(textVisualRight + lineGap, y, rightEdge, y, linePaint)
            }
        }
    }

    private fun hasValidCoordinates(gps: GpsSnapshot): Boolean {
        if (!gps.hasFix) return false
        if (!gps.latitude.isFinite() || !gps.longitude.isFinite()) return false
        if (gps.latitude !in -90.0..90.0 || gps.longitude !in -180.0..180.0) return false
        if (abs(gps.latitude) < 1e-7 && abs(gps.longitude) < 1e-7) return false
        return true
    }

    private fun buildPremiumHeadlineWithFlag(gps: GpsSnapshot): String {
        if (!gps.hasFix) return "Waiting for GPS..."
        val title = gps.city.trim().ifEmpty { gps.buildLocationHeadline() }
        val countryCandidate = gps.country.trim().ifEmpty {
            gps.buildLocationHeadline().substringAfterLast(',', "").trim()
        }
        val iso = WatermarkRenderer.resolveCountryIso(countryCandidate)
        val flag = if (!iso.isNullOrBlank()) WatermarkRenderer.isoToFlagEmoji(iso) else ""
        return if (flag.isNotEmpty() && !title.contains(flag)) "$title $flag" else title
    }

    private fun buildPremiumSubtitle(gps: GpsSnapshot): String {
        if (!gps.hasFix) return "GPS signal pending"
        val cityLower = gps.city.trim().lowercase(Locale.US)
        val parts = linkedSetOf<String>()
        if (gps.district.isNotBlank() && gps.district.trim().lowercase(Locale.US) != cityLower) {
            parts.add(gps.district.trim())
        }
        if (gps.province.isNotBlank() && gps.province.trim().lowercase(Locale.US) != cityLower) {
            parts.add(gps.province.trim())
        }
        if (gps.country.isNotBlank() && gps.country.trim().lowercase(Locale.US) != cityLower) {
            parts.add(gps.country.trim())
        }
        if (parts.isNotEmpty()) return parts.joinToString(", ")
        return gps.streetAddress.trim().takeIf {
            it.isNotEmpty() && it.lowercase(Locale.US) != cityLower
        }.orEmpty()
    }

    private fun formatTwoLineCoords(config: WatermarkConfig, gps: GpsSnapshot): Pair<String, String> {
        return when (config.coordFormat) {
            CoordFormat.DECIMAL -> Pair(
                String.format(Locale.US, "%.6f°", gps.latitude),
                String.format(Locale.US, "%.6f°", gps.longitude)
            )
            CoordFormat.DMS -> Pair(
                formatSingleDms(gps.latitude, isLatitude = true),
                formatSingleDms(gps.longitude, isLatitude = false)
            )
        }
    }

    private fun formatSingleDms(coord: Double, isLatitude: Boolean): String {
        val hemisphere = if (isLatitude) {
            if (coord >= 0) "N" else "S"
        } else {
            if (coord >= 0) "E" else "W"
        }
        val absolute = abs(coord)
        val degrees = absolute.toInt()
        val minutesFull = (absolute - degrees) * 60.0
        val minutes = minutesFull.toInt()
        val seconds = (minutesFull - minutes) * 60.0
        return String.format(Locale.US, "%d°%02d'%04.1f\"%s", degrees, minutes, seconds, hemisphere)
    }

    private fun formatPremiumDateAndTime(
        config: WatermarkConfig,
        gps: GpsSnapshot,
        nowMillis: Long
    ): Pair<String, String> {
        val targetMillis = config.resolveTimestampMillis(gps, nowMillis)
        val targetDate = Date(targetMillis)
        val tz = TimeZone.getDefault()

        val datePattern = when (config.dateFormatPattern) {
            "yyyy-MM-dd" -> "EEE, yyyy-MM-dd"
            "dd/MM/yyyy" -> "EEE, dd/MM/yyyy"
            "EEE, dd MMM yyyy", "dd MMM yyyy" -> "EEE, dd MMM yyyy"
            else -> "EEE, dd MMM yyyy"
        }
        val timePattern = if (config.is24HourFormat) "HH:mm" else "hh:mm a"

        val datePart = runCatching {
            SimpleDateFormat(datePattern, Locale.US).apply { timeZone = tz }.format(targetDate)
        }.getOrElse {
            SimpleDateFormat("EEE, dd MMM yyyy", Locale.US).apply { timeZone = tz }.format(targetDate)
        }

        val timePart = SimpleDateFormat(timePattern, Locale.US)
            .apply { timeZone = tz }
            .format(targetDate)
            .uppercase(Locale.US)

        val offsetMs = tz.getOffset(targetMillis)
        val sign = if (offsetMs >= 0) "+" else "-"
        val totalMinutes = abs(offsetMs) / 60000
        val gmtPart = String.format(Locale.US, "GMT %s%02d:%02d", sign, totalMinutes / 60, totalMinutes % 60)

        return Pair(datePart, "$timePart $gmtPart")
    }

    private fun buildLtrLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        maxLines: Int
    ): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(TextDirectionHeuristics.LTR)
            .setLineSpacing(0f, 1.08f)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }

    private fun buildCenteredLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        maxLines: Int
    ): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.LTR)
            .setLineSpacing(0f, 1.06f)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }
}
