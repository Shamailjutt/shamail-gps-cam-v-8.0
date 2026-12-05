package com.shamail.gpscam

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.shamail.gpscam.data.AppPreferences
import com.shamail.gpscam.data.AuthManager
import com.shamail.gpscam.data.GpsSnapshot
import com.shamail.gpscam.data.LocationSource
import com.shamail.gpscam.data.ResolutionPreset
import com.shamail.gpscam.data.SavedLocationDatabase
import com.shamail.gpscam.data.TimestampMode
import com.shamail.gpscam.data.VideoGpsKeyframe
import com.shamail.gpscam.data.WatermarkConfig
import com.shamail.gpscam.data.WatermarkStyle
import com.shamail.gpscam.data.WeatherSnapshot
import com.shamail.gpscam.databinding.ActivityPostCaptureEditBinding
import com.shamail.gpscam.location.LocationInputResolver
import com.shamail.gpscam.metadata.PhotoMetadataEngine
import com.shamail.gpscam.storage.PhotoStorageManager
import com.shamail.gpscam.ui.SequentialDateTimePicker
import com.shamail.gpscam.watermark.SatelliteMapThumbnailProvider
import com.shamail.gpscam.watermark.WatermarkRenderer
import com.shamail.gpscam.weather.OpenMeteoWeatherProvider
import kotlinx.coroutines.Dispatchers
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
    private var initialSavedPhotoUri: Uri? = null
    private var initialSavedPhotoName: String? = null
    private var cleanBlobId: String? = null
    private var initialResolvedMillis: Long = 0L
    private var initial24HourFormat: Boolean = false
    private var isVideoMode: Boolean = false
    private var previewBaseBitmap: Bitmap? = null
    private var currentPreviewWatermarked: Bitmap? = null
    private var logoBitmap: Bitmap? = null
    private var isSaving = false
    private var isDiscarding = false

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
        applySystemBarInsets()

        prefs = AppPreferences(this)
        workingConfig = prefs.loadConfig()

        val vidPath = intent.getStringExtra("temp_video_path")
        val photoPath = intent.getStringExtra("temp_photo_path")
        val savedUriStr = intent.getStringExtra("saved_photo_uri")
        initialSavedPhotoName = intent.getStringExtra("saved_photo_name")
        cleanBlobId = intent.getStringExtra("clean_blob_id")?.takeIf { it.isNotBlank() }
        initialSavedPhotoUri = savedUriStr?.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }

        isVideoMode = !vidPath.isNullOrBlank()
        if (isVideoMode) {
            val f = vidPath?.let { File(it) }?.takeIf { it.exists() }
            if (f == null) {
                finish()
                return
            }
            sourceTempFile = f
            binding.btnSaveTop.text = "Save Video"
            binding.btnPostSaveBottom.text = "Save Video"
            binding.btnPostPlayVideo.visibility = View.VISIBLE
            binding.vvPostVideo.setVideoPath(f.absolutePath)
        } else {
            val f = photoPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }
            sourceTempFile = f
            val hasCleanBlob = cleanBlobId?.let {
                PhotoStorageManager.getCleanOriginalBlobFile(this, it) != null
            } == true
            if (f == null && !hasCleanBlob && initialSavedPhotoUri == null) {
                finish()
                return
            }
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

        val initialMillis = PhotoMetadataEngine.normalizeToSecondMillis(
            workingConfig.resolveTimestampMillis(workingGps, captureMomentMillis)
        )
        initialResolvedMillis = initialMillis
        initial24HourFormat = workingConfig.is24HourFormat
        workingConfig = workingConfig.copy(manualTimestampMillis = initialMillis)

        logoBitmap = WatermarkRenderer.loadLogoBitmap(this, workingConfig)
        populateInitialFields(initialMillis)
        bindActions()
        loadPreviewBitmapAsync()
    }

    private fun applySystemBarInsets() {
        val basePadTop = binding.root.paddingTop
        val basePadBottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = basePadTop + bars.top, bottom = basePadBottom + bars.bottom)
            insets
        }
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

    private fun loadPreviewBitmapAsync() {
        val file = sourceTempFile
        val blobId = cleanBlobId
        val savedName = initialSavedPhotoName
        val cfgSnap = workingConfig.copy()

        lifecycleScope.launch(Dispatchers.IO) {
            val decoded = if (isVideoMode) {
                file?.let {
                    PhotoStorageManager.loadVideoFrameBitmap(
                        context = this@PostCaptureEditActivity,
                        uri = null,
                        filePath = it.absolutePath,
                        timeUs = 0L
                    )
                }
            } else {
                val fromBlob = blobId?.let {
                    PhotoStorageManager.loadCleanBlobBitmap(
                        context = this@PostCaptureEditActivity,
                        cleanBlobId = it,
                        preset = ResolutionPreset.FHD
                    )
                }
                val fromCacheName = if (fromBlob == null && !savedName.isNullOrBlank()) {
                    PhotoStorageManager.loadCachedCleanOriginalContext(
                        context = this@PostCaptureEditActivity,
                        displayName = savedName,
                        fallbackConfig = cfgSnap,
                        preset = ResolutionPreset.FHD
                    )?.sourceBitmap
                } else {
                    null
                }
                fromBlob ?: fromCacheName ?: file?.let { f ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.absolutePath, bounds)
                    val longEdge = max(bounds.outWidth, bounds.outHeight)
                    var sample = 1
                    while (longEdge / sample > 1280) {
                        sample *= 2
                    }
                    BitmapFactory.decodeFile(
                        f.absolutePath,
                        BitmapFactory.Options().apply { inSampleSize = sample }
                    )
                }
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

    private fun renderWatermarkedPreview() {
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
        val targetMillis = PhotoMetadataEngine.normalizeToSecondMillis(
            cfgSnap.resolveTimestampMillis(gpsSnap, captureMomentMillis)
        )

        lifecycleScope.launch(Dispatchers.Default) {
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
            val rendered = WatermarkRenderer.renderOntoBitmap(
                source = base,
                config = cfgSnap,
                gps = gpsSnap,
                logoBitmap = logoBitmap,
                captureMillis = captureMomentMillis,
                mapThumbnailBitmap = mapThumb,
                weather = resolvedWeather
            )
            withContext(Dispatchers.Main) {
                if (resolvedWeather != null && resolvedWeather.hasData) {
                    workingWeather = resolvedWeather
                }
                val old = currentPreviewWatermarked
                currentPreviewWatermarked = rendered
                binding.ivCapturedPreview.setImageBitmap(rendered)
                if (old != null && old != base && !old.isRecycled) {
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
        if (isSaving || isDiscarding) return
        val file = sourceTempFile
        if (isVideoMode && file == null) return

        // Apply any typed changes in the date/time or location fields before saving
        parseTypedDateTime()?.let { typedMs ->
            val currentResolved = PhotoMetadataEngine.normalizeToSecondMillis(
                workingConfig.resolveTimestampMillis(workingGps, captureMomentMillis)
            )
            val normalizedTyped = PhotoMetadataEngine.normalizeToSecondMillis(typedMs)
            if (abs(normalizedTyped - currentResolved) >= 1000L) {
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
            val videoFile = file ?: return
            isSaving = true
            binding.btnSaveTop.isEnabled = false
            binding.btnPostSaveBottom.isEnabled = false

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
                        sourceFile = videoFile,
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
                    if (videoFile.exists()) videoFile.delete()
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
            finalGps.streetAddress != capturedOriginalGps.streetAddress ||
            abs(finalGps.latitude - capturedOriginalGps.latitude) > 0.0001 ||
            abs(finalGps.longitude - capturedOriginalGps.longitude) > 0.0001

        val timestampEdited = abs(targetMillis - initialResolvedMillis) >= 1000L
        val formatEdited = finalConfig.is24HourFormat != initial24HourFormat
        val hasAnyEdit = timestampEdited || hasCustomLocation || hasCustomLocationOverride || formatEdited

        if (initialSavedPhotoUri != null && !hasAnyEdit) {
            Toast.makeText(
                this,
                "Photo saved to ${PhotoStorageManager.RELATIVE_PICTURES_PATH}",
                Toast.LENGTH_SHORT
            ).show()
            setResult(RESULT_OK)
            finish()
            return
        }

        isSaving = true
        binding.btnSaveTop.isEnabled = false
        binding.btnPostSaveBottom.isEnabled = false
        binding.btnRetakeTop.isEnabled = false
        binding.btnPostRetake.isEnabled = false

        val existingUri = initialSavedPhotoUri
        val existingName = initialSavedPhotoName
        val existingBlob = cleanBlobId

        lifecycleScope.launch(Dispatchers.IO) {
            val finalWeather = resolveWeatherForState(finalConfig, finalGps, targetMillis)
            val blobFile = existingBlob?.let { PhotoStorageManager.getCleanOriginalBlobFile(this@PostCaptureEditActivity, it) }
            val rawExif = when {
                blobFile != null -> PhotoStorageManager.readSourcePhotoExif(
                    context = this@PostCaptureEditActivity,
                    uri = Uri.fromFile(blobFile),
                    filePath = blobFile.absolutePath
                )
                file != null -> PhotoStorageManager.readSourcePhotoExif(
                    context = this@PostCaptureEditActivity,
                    uri = Uri.fromFile(file),
                    filePath = file.absolutePath
                )
                existingUri != null -> PhotoStorageManager.readSourcePhotoExif(
                    context = this@PostCaptureEditActivity,
                    uri = existingUri,
                    filePath = null
                )
                else -> null
            }

            val fullResBitmap = when {
                existingBlob != null -> PhotoStorageManager.loadCleanBlobBitmap(
                    context = this@PostCaptureEditActivity,
                    cleanBlobId = existingBlob,
                    preset = finalConfig.resolutionPreset
                )
                !existingName.isNullOrBlank() -> PhotoStorageManager.loadCachedCleanOriginalContext(
                    context = this@PostCaptureEditActivity,
                    displayName = existingName,
                    fallbackConfig = finalConfig,
                    preset = finalConfig.resolutionPreset
                )?.sourceBitmap
                else -> null
            } ?: file?.let {
                PhotoStorageManager.decodeAndOrientTempCapture(
                    tempFile = it,
                    isFrontCamera = false,
                    preset = finalConfig.resolutionPreset
                )
            }

            var cleanBackupFailed = false
            val newSaveResult = if (fullResBitmap != null) {
                val res = PhotoStorageManager.processAndSaveWatermarkedPhotoWithResult(
                    context = this@PostCaptureEditActivity,
                    sourceBitmap = fullResBitmap,
                    config = finalConfig,
                    gps = finalGps,
                    captureDeviceMillis = captureMomentMillis,
                    isGalleryImport = false,
                    hasCustomOverrides = hasCustomLocation || hasCustomLocationOverride,
                    originalCaptureGps = capturedOriginalGps,
                    originalSourceExif = rawExif,
                    sourceDisplayName = existingName,
                    weatherSnapshot = finalWeather,
                    existingCleanBlobId = existingBlob,
                    cleanOriginalSourceBitmap = fullResBitmap,
                    onCleanBackupFailed = { cleanBackupFailed = true }
                )
                if (!fullResBitmap.isRecycled) fullResBitmap.recycle()
                res
            } else {
                null
            }

            if (newSaveResult != null) {
                if (existingUri != null) {
                    PhotoStorageManager.deleteAutoSavedSessionCopy(
                        context = this@PostCaptureEditActivity,
                        savedUri = existingUri,
                        displayName = existingName,
                        cleanBlobId = existingBlob,
                        deleteUnusedBlob = false
                    )
                }
                file?.let { if (it.exists()) it.delete() }
            }

            withContext(Dispatchers.Main) {
                isSaving = false
                if (newSaveResult != null) {
                    val msg = if (cleanBackupFailed) {
                        "Saved updated GPS photo (warning: clean original backup failed)"
                    } else {
                        "Saved updated GPS photo to ${PhotoStorageManager.RELATIVE_PICTURES_PATH}"
                    }
                    Toast.makeText(
                        this@PostCaptureEditActivity,
                        msg,
                        if (cleanBackupFailed) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                    ).show()
                    setResult(RESULT_OK)
                    finish()
                } else {
                    binding.btnSaveTop.isEnabled = true
                    binding.btnPostSaveBottom.isEnabled = true
                    binding.btnRetakeTop.isEnabled = true
                    binding.btnPostRetake.isEnabled = true
                    Toast.makeText(
                        this@PostCaptureEditActivity,
                        "Failed to save updated GPS photo",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun discardAndFinish() {
        if (isSaving || isDiscarding) return
        isDiscarding = true
        binding.btnRetakeTop.isEnabled = false
        binding.btnPostRetake.isEnabled = false
        binding.btnSaveTop.isEnabled = false
        binding.btnPostSaveBottom.isEnabled = false

        if (isVideoMode) {
            runCatching { binding.vvPostVideo.stopPlayback() }
            sourceTempFile?.let { runCatching { if (it.exists()) it.delete() } }
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        val uriToDelete = initialSavedPhotoUri
        val nameToDelete = initialSavedPhotoName
        val blobToCleanup = cleanBlobId
        val tempToDelete = sourceTempFile

        lifecycleScope.launch(Dispatchers.IO) {
            if (uriToDelete != null || !nameToDelete.isNullOrBlank()) {
                PhotoStorageManager.deleteAutoSavedSessionCopy(
                    context = this@PostCaptureEditActivity,
                    savedUri = uriToDelete,
                    displayName = nameToDelete,
                    cleanBlobId = blobToCleanup,
                    deleteUnusedBlob = true
                )
            }
            tempToDelete?.let { runCatching { if (it.exists()) it.delete() } }
            withContext(Dispatchers.Main) {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isVideoMode) {
            runCatching { binding.vvPostVideo.stopPlayback() }
        }
        binding.ivCapturedPreview.setImageDrawable(null)
        currentPreviewWatermarked?.let { if (!it.isRecycled && it != previewBaseBitmap) it.recycle() }
        previewBaseBitmap?.let { if (!it.isRecycled) it.recycle() }
    }
}
