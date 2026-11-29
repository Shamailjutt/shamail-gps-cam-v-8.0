package com.shamail.gpscam

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.shamail.gpscam.data.AppPreferences
import com.shamail.gpscam.data.AuthManager
import com.shamail.gpscam.data.GpsSnapshot
import com.shamail.gpscam.data.LocationSource
import com.shamail.gpscam.data.SavedLocationDatabase
import com.shamail.gpscam.data.TimestampMode
import com.shamail.gpscam.data.VideoGpsKeyframe
import com.shamail.gpscam.data.WatermarkConfig
import com.shamail.gpscam.data.WatermarkStyle
import com.shamail.gpscam.data.WeatherSnapshot
import com.shamail.gpscam.databinding.ActivityPostCaptureEditBinding
import com.shamail.gpscam.enhancement.ImageEnhancementConfig
import com.shamail.gpscam.enhancement.ImageEnhancer
import com.shamail.gpscam.location.LocationInputResolver
import com.shamail.gpscam.metadata.PhotoMetadataEngine
import com.shamail.gpscam.storage.PhotoStorageManager
import com.shamail.gpscam.storage.SourceExifSnapshot
import com.shamail.gpscam.ui.SequentialDateTimePicker
import com.shamail.gpscam.watermark.SatelliteMapThumbnailProvider
import com.shamail.gpscam.watermark.WatermarkRenderer
import com.shamail.gpscam.weather.OpenMeteoWeatherProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

class PostCaptureEditActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPostCaptureEditBinding
    private lateinit var prefs: AppPreferences

    private var workingConfig = WatermarkConfig()
    private var workingGps = GpsSnapshot()
    private var originalCaptureGps = GpsSnapshot()
    private var workingWeather: WeatherSnapshot? = null
    private var gpsTimeline: List<VideoGpsKeyframe> = emptyList()
    private var hasCustomLocationOverride: Boolean = false
    private var initialTitleInput: String = ""
    private var initialAddressInput: String = ""
    private var initialLatInput: String = ""
    private var initialLonInput: String = ""
    private var captureMomentMillis: Long = System.currentTimeMillis()

    private var sourceTempFile: File? = null
    private var isVideoMode: Boolean = false
    private var isRawCameraFile: Boolean = false
    private var isFrontCamera: Boolean = false
    private var rawSourceExif: SourceExifSnapshot? = null
    private var enhancementConfig = ImageEnhancementConfig()
    private var isEnhancementExpanded = false
    private var isUpdatingEnhancementUi = false
    private var previewRenderJob: Job? = null
    private var previewBaseBitmap: Bitmap? = null
    private var currentPreviewWatermarked: Bitmap? = null
    private var logoBitmap: Bitmap? = null
    private var isSaving = false

    private val isoDateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
        isLenient = false
        timeZone = TimeZone.getDefault()
    }
    private val isoTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.US).apply {
        isLenient = false
        timeZone = TimeZone.getDefault()
    }

    private val mapPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data ?: return@registerForActivityResult
            val title = data.getStringExtra("picked_title").orEmpty()
            val address = data.getStringExtra("picked_address").orEmpty()
            val lat = data.getDoubleExtra("picked_lat", workingGps.latitude)
            val lon = data.getDoubleExtra("picked_lon", workingGps.longitude)
            val wasBookmark = data.getBooleanExtra("picked_was_saved_bookmark", false)

            hasCustomLocationOverride = true
            workingWeather = null
            workingGps = workingGps.copy(
                hasFix = true,
                latitude = lat,
                longitude = lon,
                accuracyMeters = 0f,
                altitudeMeters = 0.0,
                hasAltitude = false,
                isMslAltitude = false,
                city = title,
                district = "",
                province = "",
                country = "",
                streetAddress = address,
                isOfflineAddress = false,
                locationSource = if (wasBookmark) LocationSource.SAVED_LOCATION else LocationSource.MANUAL_MAP
            )
            binding.etPostLocationTitle.setText(title)
            binding.etPostStreetAddress.setText(address)
            binding.etPostLat.setText(String.format(Locale.US, "%.6f", lat))
            binding.etPostLon.setText(String.format(Locale.US, "%.6f", lon))
            updateLocationSourceLabel()
            renderWatermarkedPreview()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AuthManager.isAdmin(this)) {
            intent.getStringExtra("temp_photo_path")?.let { path ->
                runCatching { File(path).delete() }
            }
            intent.getStringExtra("temp_video_path")?.let { path ->
                runCatching { File(path).delete() }
            }
            finish()
            return
        }
        binding = ActivityPostCaptureEditBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        workingConfig = prefs.loadConfig()

        val vidPath = intent.getStringExtra("temp_video_path")
        val photoPath = intent.getStringExtra("temp_photo_path")
        isVideoMode = !vidPath.isNullOrBlank()
        val tempPath = vidPath?.ifBlank { null } ?: photoPath
        if (tempPath.isNullOrBlank()) {
            finish()
            return
        }
        val f = File(tempPath)
        if (!f.exists()) {
            finish()
            return
        }
        sourceTempFile = f

        isRawCameraFile = intent.getBooleanExtra("is_raw_camera_file", false)
        isFrontCamera = intent.getBooleanExtra("is_front_camera", false)

        if (isVideoMode) {
            binding.btnSaveTop.text = "Save Video"
            binding.btnPostSaveBottom.text = "Save Video"
            binding.btnPostPlayVideo.visibility = View.VISIBLE
            binding.vvPostVideo.setVideoPath(f.absolutePath)
            binding.cardPostEnhancement.visibility = View.GONE
        } else {
            binding.cardPostEnhancement.visibility = View.VISIBLE
        }

        captureMomentMillis = intent.getLongExtra("capture_millis", System.currentTimeMillis())
        workingGps = GpsSnapshot(
            hasFix = intent.getBooleanExtra("gps_has_fix", false),
            latitude = intent.getDoubleExtra("gps_lat", 0.0),
            longitude = intent.getDoubleExtra("gps_lon", 0.0),
            accuracyMeters = intent.getFloatExtra("gps_acc", 0f),
            altitudeMeters = intent.getDoubleExtra("gps_alt", 0.0),
            hasAltitude = intent.getBooleanExtra("gps_has_alt", false),
            isMslAltitude = intent.getBooleanExtra("gps_is_msl", false),
            gpsTimestampMillis = intent.getLongExtra("gps_time", captureMomentMillis),
            city = intent.getStringExtra("gps_city").orEmpty(),
            district = intent.getStringExtra("gps_district").orEmpty(),
            province = intent.getStringExtra("gps_province").orEmpty(),
            country = intent.getStringExtra("gps_country").orEmpty(),
            streetAddress = intent.getStringExtra("gps_street").orEmpty(),
            isOfflineAddress = intent.getBooleanExtra("gps_offline", false)
        )
        originalCaptureGps = workingGps.copy()
        workingWeather = intent.getStringExtra("weather_json")?.let { raw ->
            runCatching { OpenMeteoWeatherProvider.jsonToWeather(JSONObject(raw)) }.getOrNull()
        }?.takeIf { it.hasData }
        gpsTimeline = PhotoStorageManager.jsonStringToGpsTimeline(intent.getStringExtra("gps_timeline_json"))
        hasCustomLocationOverride = false

        val initialMillis = workingConfig.resolveTimestampMillis(workingGps, captureMomentMillis)
        workingConfig = workingConfig.copy(manualTimestampMillis = initialMillis)

        logoBitmap = WatermarkRenderer.loadLogoBitmap(this, workingConfig)
        populateInitialFields(initialMillis)
        bindActions()
        loadPreviewBitmapAsync()
    }

    override fun onResume() {
        super.onResume()
        if (!AuthManager.isAdmin(this)) {
            discardAndFinish()
        }
    }

    private fun populateInitialFields(initialMillis: Long) {
        syncDateAndTimeInputs(initialMillis)
        binding.switchPost24Hour.isChecked = workingConfig.is24HourFormat
        initialTitleInput = if (workingGps.hasFix) workingGps.buildLocationHeadline() else ""
        initialAddressInput = workingGps.streetAddress
        initialLatInput = if (workingGps.hasFix) String.format(Locale.US, "%.6f", workingGps.latitude) else ""
        initialLonInput = if (workingGps.hasFix) String.format(Locale.US, "%.6f", workingGps.longitude) else ""

        binding.etPostLocationTitle.setText(initialTitleInput)
        binding.etPostStreetAddress.setText(initialAddressInput)
        if (workingGps.hasFix) {
            binding.etPostLat.setText(initialLatInput)
            binding.etPostLon.setText(initialLonInput)
        }
        updateLocationSourceLabel()
    }

    private fun updateLocationSourceLabel() {
        binding.tvPostLocationSource.text = when (workingGps.locationSource) {
            LocationSource.SAVED_LOCATION -> "Editor Source: Saved Location"
            LocationSource.MANUAL_MAP -> "Editor Source: Selected Map Location"
            LocationSource.LIVE_GPS -> "Editor Source: Live Device GPS"
        }
    }

    private fun bindActions() {
        binding.btnRetakeTop.setOnClickListener { discardAndFinish() }
        binding.btnPostRetake.setOnClickListener { discardAndFinish() }

        binding.btnSaveTop.setOnClickListener { saveFinalWatermarkedPhoto() }
        binding.btnPostSaveBottom.setOnClickListener { saveFinalWatermarkedPhoto() }

        binding.btnPostPlayVideo.setOnClickListener {
            if (!isVideoMode) return@setOnClickListener
            binding.ivCapturedPreview.visibility = View.GONE
            binding.btnPostPlayVideo.visibility = View.GONE
            binding.vvPostVideo.visibility = View.VISIBLE
            binding.vvPostVideo.start()
        }
        binding.vvPostVideo.setOnClickListener {
            if (binding.vvPostVideo.isPlaying) {
                binding.vvPostVideo.pause()
            }
            binding.vvPostVideo.visibility = View.GONE
            binding.ivCapturedPreview.visibility = View.VISIBLE
            binding.btnPostPlayVideo.visibility = View.VISIBLE
        }
        binding.vvPostVideo.setOnCompletionListener {
            binding.vvPostVideo.visibility = View.GONE
            binding.ivCapturedPreview.visibility = View.VISIBLE
            binding.btnPostPlayVideo.visibility = View.VISIBLE
        }

        binding.btnPostPickDate.setOnClickListener {
            val baseMs = workingConfig.resolveTimestampMillis(workingGps, captureMomentMillis)
            SequentialDateTimePicker.launch(
                activity = this,
                initialMillis = baseMs,
                is24HourFormat = workingConfig.is24HourFormat,
                dateFormatPattern = workingConfig.dateFormatPattern
            ) { confirmedMillis ->
                val normalized = PhotoMetadataEngine.normalizeToSecondMillis(confirmedMillis)
                workingConfig = workingConfig.copy(
                    timestampMode = TimestampMode.MANUAL,
                    manualTimestampMillis = normalized
                )
                syncDateAndTimeInputs(normalized)
                renderWatermarkedPreview()
            }
        }

        binding.btnPostPickTime.setOnClickListener {
            val baseMs = workingConfig.resolveTimestampMillis(workingGps, captureMomentMillis)
            SequentialDateTimePicker.launchTimeOnlyWithConfirm(
                activity = this,
                initialMillis = baseMs,
                is24HourFormat = workingConfig.is24HourFormat,
                dateFormatPattern = workingConfig.dateFormatPattern
            ) { confirmedMillis ->
                val normalized = PhotoMetadataEngine.normalizeToSecondMillis(confirmedMillis)
                workingConfig = workingConfig.copy(
                    timestampMode = TimestampMode.MANUAL,
                    manualTimestampMillis = normalized
                )
                syncDateAndTimeInputs(normalized)
                renderWatermarkedPreview()
            }
        }

        binding.btnPostResetTime.setOnClickListener {
            val now = PhotoMetadataEngine.normalizeToSecondMillis(System.currentTimeMillis())
            workingConfig = workingConfig.copy(
                timestampMode = TimestampMode.AUTO_DEVICE,
                manualTimestampMillis = now
            )
            captureMomentMillis = now
            syncDateAndTimeInputs(now)
            renderWatermarkedPreview()
            Toast.makeText(this, "Reset to current date & time", Toast.LENGTH_SHORT).show()
        }

        binding.btnPostApplyTyped.setOnClickListener {
            val parsed = parseTypedDateTime()
            if (parsed == null) {
                Toast.makeText(this, "Use YYYY-MM-DD and HH:MM:SS format", Toast.LENGTH_SHORT).show()
            } else {
                val normalized = PhotoMetadataEngine.normalizeToSecondMillis(parsed)
                workingConfig = workingConfig.copy(
                    timestampMode = TimestampMode.MANUAL,
                    manualTimestampMillis = normalized
                )
                syncDateAndTimeInputs(normalized)
                renderWatermarkedPreview()
                Toast.makeText(this, "Updated date & time on photo", Toast.LENGTH_SHORT).show()
            }
        }

        binding.switchPost24Hour.setOnCheckedChangeListener { _, isChecked ->
            workingConfig = workingConfig.copy(is24HourFormat = isChecked)
            renderWatermarkedPreview()
        }

        binding.btnPostSavedLocations.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val items = SavedLocationDatabase.getInstance(this@PostCaptureEditActivity)
                    .savedLocationDao()
                    .getAll()
                withContext(Dispatchers.Main) {
                    if (items.isEmpty()) {
                        Toast.makeText(
                            this@PostCaptureEditActivity,
                            "No saved locations yet. Use Select on Map to save bookmarks.",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@withContext
                    }
                    val labels = items.map { "${it.label} — ${it.locationTitle}" }.toTypedArray()
                    MaterialAlertDialogBuilder(this@PostCaptureEditActivity)
                        .setTitle("Select Saved Location")
                        .setItems(labels) { _, which ->
                            val picked = items[which]
                            hasCustomLocationOverride = true
                            workingWeather = null
                            workingGps = picked.toGpsSnapshot()
                            binding.etPostLocationTitle.setText(picked.locationTitle)
                            binding.etPostStreetAddress.setText(picked.fullAddress)
                            binding.etPostLat.setText(String.format(Locale.US, "%.6f", picked.latitude))
                            binding.etPostLon.setText(String.format(Locale.US, "%.6f", picked.longitude))
                            updateLocationSourceLabel()
                            renderWatermarkedPreview()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }

        binding.btnPostPickOnMap.setOnClickListener {
            applyEditedLocationFields()
            val intent = Intent(this, LocationMapPickerActivity::class.java).apply {
                putExtra("initial_lat", workingGps.latitude)
                putExtra("initial_lon", workingGps.longitude)
                putExtra("initial_title", workingGps.buildLocationHeadline())
                putExtra("initial_address", workingGps.streetAddress)
            }
            mapPickerLauncher.launch(intent)
        }

        binding.btnPostLookupLocation.setOnClickListener {
            lookupPostLocation()
        }

        binding.etPostQuickLookup.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                lookupPostLocation()
                true
            } else {
                false
            }
        }

        binding.btnPostUpdateLocation.setOnClickListener {
            hasCustomLocationOverride = true
            applyEditedLocationFields()
            renderWatermarkedPreview()
            Toast.makeText(this, "Location applied on watermark", Toast.LENGTH_SHORT).show()
        }

        if (!isVideoMode) {
            bindEnhancementControls()
        }
    }

    private fun bindEnhancementControls() {
        binding.llEnhancementHeader.setOnClickListener {
            isEnhancementExpanded = !isEnhancementExpanded
            binding.llEnhancementSliders.visibility = if (isEnhancementExpanded) View.VISIBLE else View.GONE
            binding.tvEnhancementToggle.text = if (isEnhancementExpanded) "Hide ▲" else "Show ▼"
        }

        val syncSliderLabelsAndConfig = {
            if (!isUpdatingEnhancementUi) {
                val denoise = binding.sliderEnhanceDenoise.value.toInt()
                val sharp = binding.sliderEnhanceSharpness.value.toInt()
                val bright = binding.sliderEnhanceBrightness.value.toInt()
                val contrast = binding.sliderEnhanceContrast.value.toInt()
                val color = binding.sliderEnhanceColor.value.toInt()

                binding.tvEnhanceDenoiseVal.text = denoise.toString()
                binding.tvEnhanceSharpnessVal.text = sharp.toString()
                binding.tvEnhanceBrightnessVal.text = if (bright > 0) "+$bright" else bright.toString()
                binding.tvEnhanceContrastVal.text = if (contrast > 0) "+$contrast" else contrast.toString()
                binding.tvEnhanceColorVal.text = when {
                    color > 0 -> "+$color (Warm)"
                    color < 0 -> "$color (Cool)"
                    else -> "0"
                }

                enhancementConfig = ImageEnhancementConfig(
                    noiseReduction = denoise,
                    sharpness = sharp,
                    brightness = bright,
                    contrast = contrast,
                    colorBalance = color
                )
                binding.tvEnhancementSubtitle.text = if (enhancementConfig.isIdentity()) {
                    "Off (Original Sensor Output) • Tap to adjust"
                } else {
                    "Active custom tuning • Tap to collapse"
                }
                renderWatermarkedPreview(debounceMs = 60L)
            }
        }

        binding.sliderEnhanceDenoise.addOnChangeListener { _, _, _ -> syncSliderLabelsAndConfig() }
        binding.sliderEnhanceSharpness.addOnChangeListener { _, _, _ -> syncSliderLabelsAndConfig() }
        binding.sliderEnhanceBrightness.addOnChangeListener { _, _, _ -> syncSliderLabelsAndConfig() }
        binding.sliderEnhanceContrast.addOnChangeListener { _, _, _ -> syncSliderLabelsAndConfig() }
        binding.sliderEnhanceColor.addOnChangeListener { _, _, _ -> syncSliderLabelsAndConfig() }

        binding.btnResetEnhancements.setOnClickListener {
            isUpdatingEnhancementUi = true
            try {
                binding.sliderEnhanceDenoise.value = 0f
                binding.sliderEnhanceSharpness.value = 0f
                binding.sliderEnhanceBrightness.value = 0f
                binding.sliderEnhanceContrast.value = 0f
                binding.sliderEnhanceColor.value = 0f
                binding.tvEnhanceDenoiseVal.text = "0"
                binding.tvEnhanceSharpnessVal.text = "0"
                binding.tvEnhanceBrightnessVal.text = "0"
                binding.tvEnhanceContrastVal.text = "0"
                binding.tvEnhanceColorVal.text = "0"
                enhancementConfig = ImageEnhancementConfig()
                binding.tvEnhancementSubtitle.text = "Off (Original Sensor Output) • Tap to adjust"
            } finally {
                isUpdatingEnhancementUi = false
            }
            renderWatermarkedPreview()
            Toast.makeText(this, "Reset image adjustments to original", Toast.LENGTH_SHORT).show()
        }
    }

    private fun lookupPostLocation() {
        val quickText = binding.etPostQuickLookup.text?.toString()?.trim().orEmpty()
        val latRaw = binding.etPostLat.text?.toString()?.trim().orEmpty()
        val lonRaw = binding.etPostLon.text?.toString()?.trim().orEmpty()
        val queryToResolve = quickText.ifBlank {
            if (latRaw.isNotEmpty() && lonRaw.isNotEmpty()) "$latRaw, $lonRaw" else ""
        }
        if (queryToResolve.isEmpty()) {
            Toast.makeText(this, "Enter a Plus Code or Latitude/Longitude first", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnPostLookupLocation.isEnabled = false
        lifecycleScope.launch {
            val resolved = LocationInputResolver.resolveInput(
                context = this@PostCaptureEditActivity,
                rawInput = queryToResolve,
                referenceLat = if (workingGps.hasFix) workingGps.latitude else 31.520370,
                referenceLon = if (workingGps.hasFix) workingGps.longitude else 74.358749
            )
            binding.btnPostLookupLocation.isEnabled = true
            if (resolved != null) {
                hasCustomLocationOverride = true
                workingWeather = null
                workingGps = workingGps.copy(
                    hasFix = true,
                    latitude = resolved.latitude,
                    longitude = resolved.longitude,
                    accuracyMeters = 0f,
                    altitudeMeters = 0.0,
                    hasAltitude = false,
                    isMslAltitude = false,
                    city = resolved.city.ifBlank { resolved.locationTitle },
                    district = resolved.district,
                    province = resolved.province,
                    country = resolved.country,
                    streetAddress = resolved.fullAddress,
                    isOfflineAddress = false,
                    locationSource = LocationSource.MANUAL_MAP
                )
                binding.etPostLocationTitle.setText(resolved.locationTitle)
                binding.etPostStreetAddress.setText(resolved.fullAddress)
                binding.etPostLat.setText(String.format(Locale.US, "%.6f", resolved.latitude))
                binding.etPostLon.setText(String.format(Locale.US, "%.6f", resolved.longitude))
                updateLocationSourceLabel()
                renderWatermarkedPreview()
                Toast.makeText(
                    this@PostCaptureEditActivity,
                    "Location found: ${resolved.locationTitle}",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this@PostCaptureEditActivity,
                    "Could not resolve Plus Code or coordinates",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun applyEditedLocationFields() {
        val headline = binding.etPostLocationTitle.text?.toString()?.trim().orEmpty()
        val street = binding.etPostStreetAddress.text?.toString()?.trim().orEmpty()
        val latStr = binding.etPostLat.text?.toString()?.trim().orEmpty()
        val lonStr = binding.etPostLon.text?.toString()?.trim().orEmpty()
        val latVal = latStr.toDoubleOrNull()
        val lonVal = lonStr.toDoubleOrNull()

        if (headline != initialTitleInput ||
            street != initialAddressInput ||
            latStr != initialLatInput ||
            lonStr != initialLonInput
        ) {
            hasCustomLocationOverride = true
        }

        val nextLat = latVal ?: workingGps.latitude
        val nextLon = lonVal ?: workingGps.longitude
        val coordsChanged = abs(nextLat - workingGps.latitude) > 0.0001 ||
            abs(nextLon - workingGps.longitude) > 0.0001
        if (coordsChanged) {
            workingWeather = null
        }

        val hasCoords = latVal != null && lonVal != null
        workingGps = workingGps.copy(
            hasFix = workingGps.hasFix || hasCoords || headline.isNotEmpty() || street.isNotEmpty(),
            latitude = nextLat,
            longitude = nextLon,
            altitudeMeters = if (coordsChanged) 0.0 else workingGps.altitudeMeters,
            hasAltitude = if (coordsChanged) false else workingGps.hasAltitude,
            isMslAltitude = if (coordsChanged) false else workingGps.isMslAltitude,
            city = if (headline.isNotEmpty()) headline else workingGps.city,
            district = if (headline.isNotEmpty()) "" else workingGps.district,
            province = if (headline.isNotEmpty()) "" else workingGps.province,
            country = if (headline.isNotEmpty()) "" else workingGps.country,
            streetAddress = street
        )
    }

    private fun parseTypedDateTime(): Long? {
        val dStr = binding.etPostDate.text?.toString()?.trim().orEmpty()
        var tStr = binding.etPostTime.text?.toString()?.trim().orEmpty()
        if (dStr.isEmpty() || tStr.isEmpty()) return null
        if (tStr.count { it == ':' } == 1) tStr = "$tStr:00"
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getDefault()
            }.parse("$dStr $tStr")?.time?.let { PhotoMetadataEngine.normalizeToSecondMillis(it) }
        }.getOrNull()
    }

    private fun syncDateAndTimeInputs(ms: Long) {
        val tz = TimeZone.getDefault()
        isoDateFmt.timeZone = tz
        isoTimeFmt.timeZone = tz
        val dt = Date(PhotoMetadataEngine.normalizeToSecondMillis(ms))
        binding.etPostDate.setText(isoDateFmt.format(dt))
        binding.etPostTime.setText(isoTimeFmt.format(dt))
    }

    private fun decodeOrientedPreviewBitmap(file: File, frontCamera: Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val longEdge = max(bounds.outWidth, bounds.outHeight)
        if (longEdge <= 0) return null
        var sample = 1
        while (longEdge / sample > 1280) {
            sample *= 2
        }
        val raw = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null

        val exif = runCatching { ExifInterface(file.absolutePath) }.getOrNull()
        val orientation = exif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        ) ?: ExifInterface.ORIENTATION_NORMAL

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.preScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.preScale(-1f, 1f)
            }
        }
        if (frontCamera &&
            orientation != ExifInterface.ORIENTATION_FLIP_HORIZONTAL &&
            orientation != ExifInterface.ORIENTATION_TRANSPOSE &&
            orientation != ExifInterface.ORIENTATION_TRANSVERSE
        ) {
            matrix.postScale(-1f, 1f)
        }

        return if (!matrix.isIdentity) {
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated != raw) raw.recycle()
            rotated
        } else {
            raw
        }
    }

    private fun loadPreviewBitmapAsync() {
        val file = sourceTempFile ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val decoded = if (isVideoMode) {
                PhotoStorageManager.loadVideoFrameBitmap(
                    context = this@PostCaptureEditActivity,
                    uri = null,
                    filePath = file.absolutePath,
                    timeUs = 0L
                )
            } else {
                rawSourceExif = PhotoStorageManager.readSourcePhotoExif(
                    context = this@PostCaptureEditActivity,
                    uri = Uri.fromFile(file),
                    filePath = file.absolutePath
                )
                decodeOrientedPreviewBitmap(file, isFrontCamera)
            }
            previewBaseBitmap = decoded
            withContext(Dispatchers.Main) {
                renderWatermarkedPreview()
            }
        }
    }

    private fun resolveWeatherForState(
        cfg: WatermarkConfig,
        gps: GpsSnapshot,
        targetMillis: Long
    ): WeatherSnapshot? {
        if (cfg.watermarkStyle != WatermarkStyle.GPS_CAM_PREMIUM) return null
        if (!gps.hasFix) {
            return WeatherSnapshot(hasData = false, statusLabel = "Weather Unavailable")
        }
        val isNearNow = abs(System.currentTimeMillis() - targetMillis) <= 3_600_000L
        val existing = workingWeather
        if (isNearNow &&
            existing != null &&
            existing.hasData &&
            !existing.isHistorical &&
            abs(existing.latitude - gps.latitude) < 0.01 &&
            abs(existing.longitude - gps.longitude) < 0.01
        ) {
            return existing
        }
        return if (isNearNow) {
            OpenMeteoWeatherProvider.getOrFetchCurrentBlocking(this, gps.latitude, gps.longitude)
                ?: WeatherSnapshot(hasData = false, statusLabel = "Weather Unavailable")
        } else {
            OpenMeteoWeatherProvider.getOrFetchHistoricalBlocking(this, gps.latitude, gps.longitude, targetMillis)
        }
    }

    private fun renderWatermarkedPreview(debounceMs: Long = 0L) {
        val base = previewBaseBitmap ?: return
        val stampStr = workingConfig.formatTimestamp(workingGps, captureMomentMillis)
        binding.tvPostTimestampStatus.text = if (isVideoMode) {
            "Date & Time on Video: $stampStr"
        } else {
            "Date & Time on Photo: $stampStr"
        }

        if (isVideoMode && binding.vvPostVideo.isPlaying) {
            binding.vvPostVideo.pause()
            binding.vvPostVideo.visibility = View.GONE
            binding.ivCapturedPreview.visibility = View.VISIBLE
            binding.btnPostPlayVideo.visibility = View.VISIBLE
        }

        val cfgSnap = workingConfig.copy()
        val gpsSnap = workingGps.copy()
        val enhSnap = enhancementConfig.copy()
        val targetMillis = PhotoMetadataEngine.normalizeToSecondMillis(
            cfgSnap.resolveTimestampMillis(gpsSnap, captureMomentMillis)
        )

        previewRenderJob?.cancel()
        previewRenderJob = lifecycleScope.launch(Dispatchers.Default) {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val needsMap = (cfgSnap.watermarkStyle == WatermarkStyle.GPS_MAP_CAMERA ||
                cfgSnap.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM) && gpsSnap.hasFix
            val mapThumb = if (needsMap) {
                SatelliteMapThumbnailProvider.getOrFetchBlocking(
                    this@PostCaptureEditActivity,
                    gpsSnap.latitude,
                    gpsSnap.longitude
                )
            } else {
                null
            }
            val resolvedWeather = resolveWeatherForState(cfgSnap, gpsSnap, targetMillis)
            val enhancedBase = if (!isVideoMode && !enhSnap.isIdentity()) {
                ImageEnhancer.enhance(base, enhSnap)
            } else {
                base
            }
            val rendered = try {
                WatermarkRenderer.renderOntoBitmap(
                    source = enhancedBase,
                    config = cfgSnap,
                    gps = gpsSnap,
                    logoBitmap = logoBitmap,
                    captureMillis = captureMomentMillis,
                    mapThumbnailBitmap = mapThumb,
                    weather = resolvedWeather
                )
            } finally {
                if (enhancedBase !== base && !enhancedBase.isRecycled) {
                    enhancedBase.recycle()
                }
            }
            withContext(Dispatchers.Main) {
                if (resolvedWeather != null && resolvedWeather.hasData) {
                    workingWeather = resolvedWeather
                }
                val old = currentPreviewWatermarked
                currentPreviewWatermarked = rendered
                binding.ivCapturedPreview.setImageBitmap(rendered)
                if (old != null && old !== base && !old.isRecycled) {
                    old.recycle()
                }
            }
        }
    }

    private fun saveFinalWatermarkedPhoto() {
        if (!AuthManager.isAdmin(this)) {
            discardAndFinish()
            return
        }
        if (isSaving) return
        val file = sourceTempFile ?: return
        isSaving = true
        binding.btnSaveTop.isEnabled = false
        binding.btnPostSaveBottom.isEnabled = false

        // Apply any typed changes in the date/time or location fields before saving
        parseTypedDateTime()?.let { typedMs ->
            val currentResolved = PhotoMetadataEngine.normalizeToSecondMillis(
                workingConfig.resolveTimestampMillis(workingGps, captureMomentMillis)
            )
            val normalizedTyped = PhotoMetadataEngine.normalizeToSecondMillis(typedMs)
            if (kotlin.math.abs(normalizedTyped - currentResolved) >= 1000L) {
                workingConfig = workingConfig.copy(
                    timestampMode = TimestampMode.MANUAL,
                    manualTimestampMillis = normalizedTyped
                )
            }
        }
        applyEditedLocationFields()

        val finalConfig = workingConfig.copy()
        val finalGps = workingGps.copy()
        val capturedOriginalGps = originalCaptureGps.copy()
        val targetMillis = PhotoMetadataEngine.normalizeToSecondMillis(
            finalConfig.resolveTimestampMillis(finalGps, captureMomentMillis)
        )

        if (isVideoMode) {
            if (binding.vvPostVideo.isPlaying) {
                binding.vvPostVideo.stopPlayback()
            }
            binding.progressPostVideo.progress = 0
            binding.progressPostVideo.visibility = View.VISIBLE
            binding.tvPostVideoProgress.visibility = View.VISIBLE
            binding.tvPostVideoProgress.text = "Rendering GPS watermark on video (0%)..."

            val finalTimeline = if (hasCustomLocationOverride) emptyList() else gpsTimeline

            lifecycleScope.launch(Dispatchers.IO) {
                val finalWeather = resolveWeatherForState(finalConfig, finalGps, targetMillis)
                val savedPair = try {
                    PhotoStorageManager.processAndSaveWatermarkedVideo(
                        context = this@PostCaptureEditActivity,
                        sourceFile = file,
                        config = finalConfig,
                        gps = finalGps,
                        gpsTimeline = finalTimeline,
                        captureDeviceMillis = captureMomentMillis,
                        replaceExistingWatermark = false,
                        weatherSnapshot = finalWeather
                    ) { progress ->
                        val pct = (progress * 100f).toInt().coerceIn(0, 100)
                        runOnUiThread {
                            binding.progressPostVideo.progress = pct
                            binding.tvPostVideoProgress.text = "Rendering GPS watermark on video ($pct%)..."
                        }
                    }
                } finally {
                    if (file.exists()) file.delete()
                }
                withContext(Dispatchers.Main) {
                    isSaving = false
                    binding.progressPostVideo.visibility = View.GONE
                    binding.tvPostVideoProgress.visibility = View.GONE
                    if (savedPair != null) {
                        Toast.makeText(
                            this@PostCaptureEditActivity,
                            "Saved watermarked video to ${PhotoStorageManager.RELATIVE_MOVIES_PATH}",
                            Toast.LENGTH_SHORT
                        ).show()
                        setResult(RESULT_OK)
                        finish()
                    } else {
                        binding.btnSaveTop.isEnabled = true
                        binding.btnPostSaveBottom.isEnabled = true
                        Toast.makeText(
                            this@PostCaptureEditActivity,
                            "Failed to save watermarked video",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            return
        }

        val hasCustomLocation = finalGps.locationSource != LocationSource.LIVE_GPS ||
            finalGps.buildLocationHeadline() != capturedOriginalGps.buildLocationHeadline() ||
            finalGps.streetAddress != capturedOriginalGps.streetAddress

        val enhSnap = enhancementConfig.copy()
        lifecycleScope.launch(Dispatchers.IO) {
            val finalWeather = resolveWeatherForState(finalConfig, finalGps, targetMillis)
            val exifSnapshot = rawSourceExif ?: PhotoStorageManager.readSourcePhotoExif(
                context = this@PostCaptureEditActivity,
                uri = Uri.fromFile(file),
                filePath = file.absolutePath
            )
            val fullResBitmap = PhotoStorageManager.decodeAndOrientTempCapture(
                tempFile = file,
                isFrontCamera = isFrontCamera,
                preset = finalConfig.resolutionPreset
            )
            val savedUri = if (fullResBitmap != null) {
                val enhancedFullRes = if (!enhSnap.isIdentity()) {
                    ImageEnhancer.enhance(fullResBitmap, enhSnap)
                } else {
                    fullResBitmap
                }
                val uri = PhotoStorageManager.processAndSaveWatermarkedPhoto(
                    context = this@PostCaptureEditActivity,
                    sourceBitmap = enhancedFullRes,
                    config = finalConfig,
                    gps = finalGps,
                    captureDeviceMillis = captureMomentMillis,
                    isGalleryImport = false,
                    hasCustomOverrides = hasCustomLocation,
                    originalCaptureGps = capturedOriginalGps,
                    originalSourceExif = exifSnapshot,
                    weatherSnapshot = finalWeather,
                    rawOriginalFile = if (isRawCameraFile) file else null,
                    isFrontCamera = isFrontCamera
                )
                if (enhancedFullRes !== fullResBitmap && !enhancedFullRes.isRecycled) {
                    enhancedFullRes.recycle()
                }
                if (!fullResBitmap.isRecycled) {
                    fullResBitmap.recycle()
                }
                uri
            } else {
                null
            }
            if (file.exists()) file.delete()

            withContext(Dispatchers.Main) {
                isSaving = false
                if (savedUri != null) {
                    Toast.makeText(
                        this@PostCaptureEditActivity,
                        "Saved watermarked photo to ${PhotoStorageManager.RELATIVE_PICTURES_PATH}",
                        Toast.LENGTH_SHORT
                    ).show()
                    setResult(RESULT_OK)
                    finish()
                } else {
                    binding.btnSaveTop.isEnabled = true
                    binding.btnPostSaveBottom.isEnabled = true
                    Toast.makeText(
                        this@PostCaptureEditActivity,
                        "Failed to save watermarked photo",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun discardAndFinish() {
        if (isVideoMode) {
            runCatching { binding.vvPostVideo.stopPlayback() }
        }
        sourceTempFile?.let { if (it.exists()) it.delete() }
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isVideoMode) {
            runCatching { binding.vvPostVideo.stopPlayback() }
        }
        previewBaseBitmap?.let { if (!it.isRecycled) it.recycle() }
    }
}
