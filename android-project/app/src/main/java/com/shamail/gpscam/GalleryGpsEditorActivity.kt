package com.shamail.gpscam

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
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
import com.shamail.gpscam.data.SavedLocationEntity
import com.shamail.gpscam.data.TimestampMode
import com.shamail.gpscam.data.WatermarkConfig
import com.shamail.gpscam.data.WatermarkPosition
import com.shamail.gpscam.data.WatermarkSize
import com.shamail.gpscam.data.WatermarkStyle
import com.shamail.gpscam.data.WatermarkTextColor
import com.shamail.gpscam.data.WeatherSnapshot
import com.shamail.gpscam.databinding.ActivityGalleryGpsEditorBinding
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

class GalleryGpsEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGalleryGpsEditorBinding
    private lateinit var prefs: AppPreferences

    private var workingConfig = WatermarkConfig()
    private var workingGps = GpsSnapshot(
        hasFix = true,
        latitude = 31.520370,
        longitude = 74.358749,
        accuracyMeters = 0f,
        gpsTimestampMillis = System.currentTimeMillis(),
        city = "Lahore, Punjab, Pakistan",
        streetAddress = "Main Boulevard Gulberg III, Lahore, Punjab, Pakistan",
        isOfflineAddress = false,
        locationSource = LocationSource.MANUAL_MAP
    )

    private var selectedSourceUri: Uri? = null
    private var selectedIsVideo: Boolean = false
    private var selectedDisplayName: String? = null
    private var selectedHasCleanOriginal: Boolean = false
    private var selectedCleanBlobId: String? = null
    private var selectedCleanSourceName: String? = null
    private var selectedIsAlreadyWatermarkedShamailPhoto: Boolean = false
    private var sourceExifSnapshot: SourceExifSnapshot? = null
    private var previewBaseBitmap: Bitmap? = null
    private var currentRenderedPreview: Bitmap? = null
    private var logoBitmap: Bitmap? = null
    private var previewRenderJob: Job? = null
    private var isSaving = false
    private var hasUserChangedLocationInEditor: Boolean = false
    private var hasReliableTimestamp: Boolean = false
    private var workingWeather: WeatherSnapshot? = null
    private var initialVideoTitleInput: String = ""
    private var initialVideoAddressInput: String = ""
    private var initialVideoLatInput: String = ""
    private var initialVideoLonInput: String = ""

    private val pickVisualMediaLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            loadSelectedGalleryUri(uri)
        }
    }

    private val legacyGetContentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            loadSelectedGalleryUri(uri)
        }
    }

    private val logoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                val importedPath = prefs.importCustomLogo(uri)
                withContext(Dispatchers.Main) {
                    if (importedPath != null) {
                        workingConfig = workingConfig.copy(customLogoPath = importedPath, showLogo = true)
                        logoBitmap = WatermarkRenderer.loadLogoBitmap(this@GalleryGpsEditorActivity, workingConfig)
                        logoBitmap?.let { binding.ivGalleryOrgLogo.setImageBitmap(it) }
                        renderLiveWatermarkedPreview()
                    } else {
                        Toast.makeText(this@GalleryGpsEditorActivity, "Unable to decode logo image", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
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

            hasUserChangedLocationInEditor = true
            workingWeather = null
            workingGps = GpsSnapshot(
                hasFix = true,
                latitude = lat,
                longitude = lon,
                accuracyMeters = 0f,
                altitudeMeters = 0.0,
                hasAltitude = false,
                isMslAltitude = false,
                gpsTimestampMillis = System.currentTimeMillis(),
                city = title,
                streetAddress = address,
                isOfflineAddress = false,
                locationSource = if (wasBookmark) LocationSource.SAVED_LOCATION else LocationSource.MANUAL_MAP
            )
            populateLocationInputsFromGps()
            renderLiveWatermarkedPreview()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AuthManager.isAdmin(this)) {
            finish()
            return
        }
        binding = ActivityGalleryGpsEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val baseTop = binding.root.paddingTop
        val baseBottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = baseTop + bars.top, bottom = baseBottom + bars.bottom)
            insets
        }

        prefs = AppPreferences(this)
        val savedCfg = prefs.loadConfig()
        val now = System.currentTimeMillis()
        workingConfig = savedCfg.copy(
            showWatermark = true,
            showAccuracy = false,
            manualTimestampMillis = if (savedCfg.timestampMode == TimestampMode.MANUAL) {
                savedCfg.manualTimestampMillis
            } else {
                now
            }
        )

        if (intent.getBooleanExtra("gps_has_fix", false)) {
            workingGps = GpsSnapshot(
                hasFix = true,
                latitude = intent.getDoubleExtra("gps_lat", 31.520370),
                longitude = intent.getDoubleExtra("gps_lon", 74.358749),
                accuracyMeters = 0f,
                altitudeMeters = intent.getDoubleExtra("gps_alt", 0.0),
                hasAltitude = intent.getBooleanExtra("gps_has_alt", false),
                isMslAltitude = intent.getBooleanExtra("gps_is_msl", false),
                gpsTimestampMillis = now,
                city = intent.getStringExtra("gps_city").orEmpty().ifBlank { "Lahore, Punjab, Pakistan" },
                district = intent.getStringExtra("gps_district").orEmpty(),
                province = intent.getStringExtra("gps_province").orEmpty(),
                country = intent.getStringExtra("gps_country").orEmpty(),
                streetAddress = intent.getStringExtra("gps_street").orEmpty(),
                isOfflineAddress = false,
                locationSource = LocationSource.LIVE_GPS
            )
        }

        logoBitmap = WatermarkRenderer.loadLogoBitmap(this, workingConfig)
        logoBitmap?.let { binding.ivGalleryOrgLogo.setImageBitmap(it) }

        populateInitialControls()
        bindUiListeners()

        // Launch photo picker right away so user can select their existing gallery photo
        openPhotoPicker()
    }

    override fun onResume() {
        super.onResume()
        if (!AuthManager.isAdmin(this)) {
            finish()
        }
    }

    private fun openPhotoPicker() {
        runCatching {
            pickVisualMediaLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
            )
        }.onFailure {
            legacyGetContentLauncher.launch("*/*")
        }
    }

    private fun openPhotoOnlyPicker() {
        runCatching {
            pickVisualMediaLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }.onFailure {
            legacyGetContentLauncher.launch("image/*")
        }
    }

    private fun openVideoOnlyPicker() {
        runCatching {
            pickVisualMediaLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
            )
        }.onFailure {
            legacyGetContentLauncher.launch("video/*")
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun loadSelectedGalleryUri(uri: Uri) {
        selectedSourceUri = uri
        sourceExifSnapshot = null
        if (binding.vvGalleryVideo.isPlaying) {
            binding.vvGalleryVideo.stopPlayback()
        }
        binding.vvGalleryVideo.visibility = View.GONE
        binding.btnGalleryPlayVideo.visibility = View.GONE
        binding.ivGalleryWatermarkedPreview.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.IO) {
            val dispName = resolveDisplayName(uri)
            val isVid = PhotoStorageManager.isVideoMedia(this@GalleryGpsEditorActivity, uri, dispName)

            if (isVid) {
                val vidCtx = dispName?.let { name ->
                    if (name.startsWith("SHAMAIL_VID_", ignoreCase = true)) {
                        PhotoStorageManager.loadEditableVideoContext(
                            context = this@GalleryGpsEditorActivity,
                            videoUri = uri,
                            displayName = name,
                            filePath = null,
                            fallbackConfig = workingConfig
                        )
                    } else null
                }
                val frame = vidCtx?.previewFrameBitmap ?: PhotoStorageManager.loadVideoFrameBitmap(
                    context = this@GalleryGpsEditorActivity,
                    uri = uri,
                    filePath = null,
                    timeUs = 0L
                )
                val vidMeta = if (vidCtx == null) {
                    PhotoStorageManager.readSourceVideoMetadata(this@GalleryGpsEditorActivity, uri)
                } else null

                withContext(Dispatchers.Main) {
                    selectedIsVideo = true
                    selectedDisplayName = dispName
                    selectedHasCleanOriginal = vidCtx?.hasCleanOriginal == true
                    selectedCleanBlobId = null
                    selectedCleanSourceName = null
                    selectedIsAlreadyWatermarkedShamailPhoto = false
                    hasUserChangedLocationInEditor = false
                    workingWeather = null
                    hasReliableTimestamp = (vidCtx != null || vidMeta?.creationTimeMillis != null || workingConfig.timestampMode == TimestampMode.MANUAL)
                    if (frame != null) {
                        val prev = previewBaseBitmap
                        previewBaseBitmap = frame
                        if (prev != null && prev != frame && !prev.isRecycled) {
                            prev.recycle()
                        }
                        if (vidCtx != null) {
                            workingWeather = vidCtx.weather
                            if (vidCtx.gps.hasFix) {
                                workingGps = vidCtx.gps
                                populateLocationInputsFromGps()
                            }
                            initialVideoTitleInput = binding.etGalleryLocationTitle.text?.toString()?.trim().orEmpty()
                            initialVideoAddressInput = binding.etGalleryFullAddress.text?.toString()?.trim().orEmpty()
                            initialVideoLatInput = binding.etGalleryLat.text?.toString()?.trim().orEmpty()
                            initialVideoLonInput = binding.etGalleryLon.text?.toString()?.trim().orEmpty()
                            workingConfig = workingConfig.copy(
                                timestampMode = TimestampMode.MANUAL,
                                manualTimestampMillis = vidCtx.originalDisplayMillis
                            )
                            updateTimestampReadout()
                        } else if (vidMeta?.creationTimeMillis != null) {
                            workingConfig = workingConfig.copy(
                                timestampMode = TimestampMode.MANUAL,
                                manualTimestampMillis = vidMeta.creationTimeMillis
                            )
                            updateTimestampReadout()
                        }
                        binding.btnSaveGalleryGpsBottom.text = "Save New Watermarked Video"
                        binding.vvGalleryVideo.setVideoURI(uri)
                        binding.btnGalleryPlayVideo.visibility = View.VISIBLE
                        binding.emptyGalleryPrompt.visibility = View.GONE
                        renderLiveWatermarkedPreview()
                    } else {
                        Toast.makeText(
                            this@GalleryGpsEditorActivity,
                            "Could not read selected gallery video",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } else {
                val exifSnap = PhotoStorageManager.readSourcePhotoExif(this@GalleryGpsEditorActivity, uri)
                val hasShamailExif = exifSnap.software?.contains("SHAMAIL", ignoreCase = true) == true ||
                    exifSnap.artist == PhotoMetadataEngine.ARTIST_NAME
                val isAlreadyWatermarkedShamail =
                    (dispName?.startsWith("SHAMAIL_GPS_", ignoreCase = true) == true) || hasShamailExif

                var cachedCleanCtx = dispName?.let { name ->
                    if (name.startsWith("SHAMAIL_GPS_", ignoreCase = true)) {
                        PhotoStorageManager.loadCachedCleanOriginalContext(
                            context = this@GalleryGpsEditorActivity,
                            displayName = name,
                            fallbackConfig = workingConfig,
                            preset = ResolutionPreset.FHD,
                            sourceExif = exifSnap
                        )
                    } else null
                }
                var uriDecodedBitmap: Bitmap? = null
                if (cachedCleanCtx == null) {
                    uriDecodedBitmap = PhotoStorageManager.decodeGalleryUriBitmap(
                        context = this@GalleryGpsEditorActivity,
                        sourceUri = uri,
                        preset = ResolutionPreset.FHD
                    )
                    if (uriDecodedBitmap != null) {
                        val sigMatched = PhotoStorageManager.findCleanOriginalBySignature(
                            context = this@GalleryGpsEditorActivity,
                            candidateBitmap = uriDecodedBitmap,
                            sourceExif = exifSnap,
                            fallbackConfig = workingConfig,
                            preset = ResolutionPreset.FHD
                        )
                        if (sigMatched != null) {
                            cachedCleanCtx = sigMatched
                            if (sigMatched.sourceBitmap != uriDecodedBitmap && !uriDecodedBitmap.isRecycled) {
                                uriDecodedBitmap.recycle()
                            }
                            uriDecodedBitmap = null
                        }
                    }
                }

                val resolvedOrigLoc = if (cachedCleanCtx == null && exifSnap.latitude != null && exifSnap.longitude != null) {
                    runCatching {
                        LocationInputResolver.reverseGeocodeToResult(
                            this@GalleryGpsEditorActivity,
                            exifSnap.latitude,
                            exifSnap.longitude
                        )
                    }.getOrNull()
                } else null
                val decoded = cachedCleanCtx?.sourceBitmap ?: uriDecodedBitmap
                withContext(Dispatchers.Main) {
                    selectedIsVideo = false
                    selectedDisplayName = dispName
                    selectedHasCleanOriginal = cachedCleanCtx != null
                    selectedCleanBlobId = cachedCleanCtx?.cleanBlobId
                    selectedCleanSourceName = cachedCleanCtx?.originalSourceName
                    selectedIsAlreadyWatermarkedShamailPhoto = isAlreadyWatermarkedShamail
                    sourceExifSnapshot = exifSnap
                    workingWeather = cachedCleanCtx?.weather
                    val effectiveOrigMillis = exifSnap.dateTimeMillis ?: cachedCleanCtx?.originalDisplayMillis
                    hasReliableTimestamp = (effectiveOrigMillis != null || workingConfig.timestampMode == TimestampMode.MANUAL)
                    if (effectiveOrigMillis != null) {
                        workingConfig = workingConfig.copy(
                            timestampMode = TimestampMode.MANUAL,
                            manualTimestampMillis = effectiveOrigMillis
                        )
                        updateTimestampReadout()
                    }
                    if (cachedCleanCtx != null && cachedCleanCtx.gps.hasFix) {
                        workingGps = cachedCleanCtx.gps
                        populateLocationInputsFromGps()
                    } else if (exifSnap.latitude != null && exifSnap.longitude != null) {
                        workingGps = GpsSnapshot(
                            hasFix = true,
                            latitude = exifSnap.latitude,
                            longitude = exifSnap.longitude,
                            accuracyMeters = 0f,
                            altitudeMeters = 0.0,
                            hasAltitude = false,
                            isMslAltitude = false,
                            gpsTimestampMillis = exifSnap.dateTimeMillis ?: System.currentTimeMillis(),
                            city = resolvedOrigLoc?.city?.ifBlank { resolvedOrigLoc.locationTitle }
                                ?: String.format(Locale.US, "GPS %.5f°, %.5f°", exifSnap.latitude, exifSnap.longitude),
                            district = resolvedOrigLoc?.district.orEmpty(),
                            province = resolvedOrigLoc?.province.orEmpty(),
                            country = resolvedOrigLoc?.country.orEmpty(),
                            streetAddress = resolvedOrigLoc?.fullAddress
                                ?: String.format(Locale.US, "%.6f°, %.6f°", exifSnap.latitude, exifSnap.longitude),
                            isOfflineAddress = resolvedOrigLoc == null,
                            locationSource = LocationSource.LIVE_GPS
                        )
                        populateLocationInputsFromGps()
                    }
                    binding.btnSaveGalleryGpsBottom.text = "Save New Watermarked Photo"
                    binding.btnGalleryPlayVideo.visibility = View.GONE
                    binding.vvGalleryVideo.visibility = View.GONE
                    binding.ivGalleryWatermarkedPreview.visibility = View.VISIBLE
                    if (decoded != null) {
                        val prev = previewBaseBitmap
                        previewBaseBitmap = decoded
                        if (prev != null && prev != decoded && !prev.isRecycled) {
                            prev.recycle()
                        }
                        binding.emptyGalleryPrompt.visibility = View.GONE
                        renderLiveWatermarkedPreview()
                        if (selectedIsAlreadyWatermarkedShamailPhoto && !selectedHasCleanOriginal) {
                            showLegacyWatermarkedPhotoAlert()
                        }
                    } else {
                        Toast.makeText(
                            this@GalleryGpsEditorActivity,
                            "Could not read selected gallery image",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun showLegacyWatermarkedPhotoAlert() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clean Original Unavailable")
            .setMessage(
                "This photo already contains an embedded GPS watermark and no saved unwatermarked original was found. " +
                    "To prevent double or overlapping watermarks, this photo cannot be re-watermarked. Please select an unwatermarked photo or a capture with a saved original."
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun populateInitialControls() {
        populateLocationInputsFromGps()
        updateTimestampReadout()

        binding.switchGallery24Hour.isChecked = workingConfig.is24HourFormat
        binding.etGalleryOrgName.setText(workingConfig.organizationName)

        when (workingConfig.watermarkStyle) {
            WatermarkStyle.GPS_MAP_CAMERA -> binding.rbGalleryStyleGpsMapCamera.isChecked = true
            WatermarkStyle.GPS_CAM_PREMIUM -> binding.rbGalleryStyleGpsCamPremium.isChecked = true
            else -> binding.rbGalleryStyleClassic.isChecked = true
        }

        when (workingConfig.watermarkPosition) {
            WatermarkPosition.BOTTOM_LEFT -> binding.rbGalleryPosLeft.isChecked = true
            WatermarkPosition.BOTTOM_CENTER -> binding.rbGalleryPosCenter.isChecked = true
            WatermarkPosition.BOTTOM_RIGHT -> binding.rbGalleryPosRight.isChecked = true
        }

        when (workingConfig.watermarkSize) {
            WatermarkSize.SMALL -> binding.rbGallerySizeSmall.isChecked = true
            WatermarkSize.MEDIUM -> binding.rbGallerySizeMedium.isChecked = true
            WatermarkSize.LARGE -> binding.rbGallerySizeLarge.isChecked = true
        }

        when (workingConfig.textColor) {
            WatermarkTextColor.WHITE -> binding.rbGalleryColorWhite.isChecked = true
            WatermarkTextColor.IVORY -> binding.rbGalleryColorIvory.isChecked = true
            WatermarkTextColor.GOLD -> binding.rbGalleryColorGold.isChecked = true
        }

        val clampedOpacity = ((workingConfig.watermarkOpacity / 5) * 5).coerceIn(30, 95)
        binding.sliderGalleryOpacity.value = clampedOpacity.toFloat()
        binding.tvGalleryOpacityLabel.text = "Watermark Opacity: $clampedOpacity%"

        val clampedFont = (((workingConfig.fontScale * 100f).toInt() / 5) * 5).coerceIn(80, 135)
        binding.sliderGalleryFontScale.value = clampedFont.toFloat()
        binding.tvGalleryFontLabel.text = "Font Scale: $clampedFont%"

        binding.switchGalleryShowWatermark.isChecked = workingConfig.showWatermark
        binding.switchGalleryShowMapThumb.isChecked = workingConfig.showMapThumbnail
        binding.switchGalleryShowCoords.isChecked = workingConfig.showCoordinates
        binding.switchGalleryShowDateTime.isChecked = workingConfig.showDateTime
        binding.switchGalleryShowAccuracy.isChecked = workingConfig.showAccuracy
    }

    private fun populateLocationInputsFromGps() {
        binding.etGalleryLocationTitle.setText(workingGps.buildLocationHeadline())
        binding.etGalleryFullAddress.setText(workingGps.streetAddress)
        binding.etGalleryLat.setText(String.format(Locale.US, "%.6f", workingGps.latitude))
        binding.etGalleryLon.setText(String.format(Locale.US, "%.6f", workingGps.longitude))
        binding.tvGalleryLocationSourceBadge.text = when (workingGps.locationSource) {
            LocationSource.SAVED_LOCATION -> "Editor Source: Saved Location"
            LocationSource.MANUAL_MAP -> "Editor Source: Selected Map Location"
            LocationSource.LIVE_GPS -> "Editor Source: Live Device GPS"
        }
    }

    private fun updateTimestampReadout() {
        val formatted = workingConfig.formatTimestamp(workingGps, System.currentTimeMillis())
        binding.tvGalleryTimestampReadout.text = "Date & Time on Photo: $formatted"
    }

    private fun bindUiListeners() {
        binding.btnBackGalleryGps.setOnClickListener { finish() }
        binding.btnPickGalleryPhoto.setOnClickListener { openPhotoPicker() }
        binding.btnPickPhotoPrompt.setOnClickListener { openPhotoOnlyPicker() }
        binding.btnPickVideoPrompt.setOnClickListener { openVideoOnlyPicker() }
        binding.btnChangeGalleryPhotoBottom.setOnClickListener { openPhotoPicker() }

        binding.btnGalleryPlayVideo.setOnClickListener {
            if (!selectedIsVideo) return@setOnClickListener
            binding.ivGalleryWatermarkedPreview.visibility = View.GONE
            binding.btnGalleryPlayVideo.visibility = View.GONE
            binding.vvGalleryVideo.visibility = View.VISIBLE
            binding.vvGalleryVideo.start()
        }
        binding.vvGalleryVideo.setOnClickListener {
            if (binding.vvGalleryVideo.isPlaying) {
                binding.vvGalleryVideo.pause()
            }
            binding.vvGalleryVideo.visibility = View.GONE
            binding.ivGalleryWatermarkedPreview.visibility = View.VISIBLE
            binding.btnGalleryPlayVideo.visibility = View.VISIBLE
        }
        binding.vvGalleryVideo.setOnCompletionListener {
            binding.vvGalleryVideo.visibility = View.GONE
            binding.ivGalleryWatermarkedPreview.visibility = View.VISIBLE
            binding.btnGalleryPlayVideo.visibility = View.VISIBLE
        }

        binding.btnSaveGalleryGpsTop.setOnClickListener { exportWatermarkedGalleryPhoto() }
        binding.btnSaveGalleryGpsBottom.setOnClickListener { exportWatermarkedGalleryPhoto() }

        binding.btnOpenSavedLocations.setOnClickListener {
            showSavedLocationsDialog()
        }

        binding.btnOpenMapPicker.setOnClickListener {
            applyTypedLocationInputs()
            val intent = Intent(this, LocationMapPickerActivity::class.java).apply {
                putExtra("initial_lat", workingGps.latitude)
                putExtra("initial_lon", workingGps.longitude)
                putExtra("initial_title", workingGps.buildLocationHeadline())
                putExtra("initial_address", workingGps.streetAddress)
            }
            mapPickerLauncher.launch(intent)
        }

        binding.btnGalleryLookupLocation.setOnClickListener {
            lookupPlusCodeOrCoords()
        }

        binding.etGalleryQuickLookup.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                lookupPlusCodeOrCoords()
                true
            } else {
                false
            }
        }

        binding.btnApplyGalleryLocation.setOnClickListener {
            hasUserChangedLocationInEditor = true
            applyTypedLocationInputs()
            renderLiveWatermarkedPreview()
            Toast.makeText(this, "Location applied on watermark preview", Toast.LENGTH_SHORT).show()
        }

        binding.btnSaveCurrentBookmark.setOnClickListener {
            applyTypedLocationInputs()
            promptSaveCurrentLocationToDb()
        }

        binding.btnGallerySequentialDateTime.setOnClickListener {
            val baseMs = workingConfig.resolveTimestampMillis(workingGps, System.currentTimeMillis())
            SequentialDateTimePicker.launch(
                activity = this,
                initialMillis = baseMs,
                is24HourFormat = workingConfig.is24HourFormat,
                dateFormatPattern = workingConfig.dateFormatPattern
            ) { confirmedMillis ->
                hasReliableTimestamp = true
                workingConfig = workingConfig.copy(
                    timestampMode = TimestampMode.MANUAL,
                    manualTimestampMillis = PhotoMetadataEngine.normalizeToSecondMillis(confirmedMillis)
                )
                updateTimestampReadout()
                renderLiveWatermarkedPreview()
            }
        }

        binding.btnGalleryPickTimeOnly.setOnClickListener {
            val baseMs = workingConfig.resolveTimestampMillis(workingGps, System.currentTimeMillis())
            SequentialDateTimePicker.launchTimeOnlyWithConfirm(
                activity = this,
                initialMillis = baseMs,
                is24HourFormat = workingConfig.is24HourFormat,
                dateFormatPattern = workingConfig.dateFormatPattern
            ) { confirmedMillis ->
                hasReliableTimestamp = true
                workingConfig = workingConfig.copy(
                    timestampMode = TimestampMode.MANUAL,
                    manualTimestampMillis = PhotoMetadataEngine.normalizeToSecondMillis(confirmedMillis)
                )
                updateTimestampReadout()
                renderLiveWatermarkedPreview()
            }
        }

        binding.btnGalleryResetNow.setOnClickListener {
            val now = PhotoMetadataEngine.normalizeToSecondMillis(System.currentTimeMillis())
            hasReliableTimestamp = true
            workingConfig = workingConfig.copy(
                timestampMode = TimestampMode.AUTO_DEVICE,
                manualTimestampMillis = now
            )
            updateTimestampReadout()
            renderLiveWatermarkedPreview()
        }

        binding.switchGallery24Hour.setOnCheckedChangeListener { _, isChecked ->
            workingConfig = workingConfig.copy(is24HourFormat = isChecked)
            updateTimestampReadout()
            renderLiveWatermarkedPreview()
        }

        binding.etGalleryOrgName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val org = s?.toString()?.trim().orEmpty().ifBlank { "SHAMAIL PERA" }
                workingConfig = workingConfig.copy(organizationName = org)
                renderLiveWatermarkedPreview()
            }
        })

        binding.btnGalleryUploadLogo.setOnClickListener {
            logoPickerLauncher.launch("image/*")
        }

        binding.btnGalleryResetLogo.setOnClickListener {
            prefs.clearCustomLogo()
            workingConfig = workingConfig.copy(customLogoPath = null, showLogo = true)
            logoBitmap = WatermarkRenderer.loadLogoBitmap(this, workingConfig)
            logoBitmap?.let { binding.ivGalleryOrgLogo.setImageBitmap(it) }
            renderLiveWatermarkedPreview()
        }

        binding.rgGalleryStyle.setOnCheckedChangeListener { _, checkedId ->
            val style = when (checkedId) {
                R.id.rbGalleryStyleGpsMapCamera -> WatermarkStyle.GPS_MAP_CAMERA
                R.id.rbGalleryStyleGpsCamPremium -> WatermarkStyle.GPS_CAM_PREMIUM
                else -> WatermarkStyle.CLASSIC_CARD
            }
            workingConfig = workingConfig.copy(watermarkStyle = style)
            renderLiveWatermarkedPreview()
        }

        binding.rgGalleryPos.setOnCheckedChangeListener { _, checkedId ->
            val pos = when (checkedId) {
                R.id.rbGalleryPosLeft -> WatermarkPosition.BOTTOM_LEFT
                R.id.rbGalleryPosRight -> WatermarkPosition.BOTTOM_RIGHT
                else -> WatermarkPosition.BOTTOM_CENTER
            }
            workingConfig = workingConfig.copy(watermarkPosition = pos)
            renderLiveWatermarkedPreview()
        }

        binding.rgGallerySize.setOnCheckedChangeListener { _, checkedId ->
            val sz = when (checkedId) {
                R.id.rbGallerySizeSmall -> WatermarkSize.SMALL
                R.id.rbGallerySizeLarge -> WatermarkSize.LARGE
                else -> WatermarkSize.MEDIUM
            }
            workingConfig = workingConfig.copy(watermarkSize = sz)
            renderLiveWatermarkedPreview()
        }

        binding.rgGalleryColor.setOnCheckedChangeListener { _, checkedId ->
            val col = when (checkedId) {
                R.id.rbGalleryColorIvory -> WatermarkTextColor.IVORY
                R.id.rbGalleryColorGold -> WatermarkTextColor.GOLD
                else -> WatermarkTextColor.WHITE
            }
            workingConfig = workingConfig.copy(textColor = col)
            renderLiveWatermarkedPreview()
        }

        binding.sliderGalleryOpacity.addOnChangeListener { _, value, _ ->
            val pct = value.toInt().coerceIn(30, 95)
            binding.tvGalleryOpacityLabel.text = "Watermark Opacity: $pct%"
            workingConfig = workingConfig.copy(watermarkOpacity = pct)
            renderLiveWatermarkedPreview()
        }

        binding.sliderGalleryFontScale.addOnChangeListener { _, value, _ ->
            val pct = value.toInt().coerceIn(80, 135)
            binding.tvGalleryFontLabel.text = "Font Scale: $pct%"
            workingConfig = workingConfig.copy(fontScale = pct / 100f)
            renderLiveWatermarkedPreview()
        }

        binding.switchGalleryShowWatermark.setOnCheckedChangeListener { _, checked ->
            workingConfig = workingConfig.copy(showWatermark = checked)
            renderLiveWatermarkedPreview()
        }
        binding.switchGalleryShowMapThumb.setOnCheckedChangeListener { _, checked ->
            workingConfig = workingConfig.copy(showMapThumbnail = checked)
            renderLiveWatermarkedPreview()
        }
        binding.switchGalleryShowCoords.setOnCheckedChangeListener { _, checked ->
            workingConfig = workingConfig.copy(showCoordinates = checked)
            renderLiveWatermarkedPreview()
        }
        binding.switchGalleryShowDateTime.setOnCheckedChangeListener { _, checked ->
            workingConfig = workingConfig.copy(showDateTime = checked)
            renderLiveWatermarkedPreview()
        }
        binding.switchGalleryShowAccuracy.setOnCheckedChangeListener { _, checked ->
            workingConfig = workingConfig.copy(showAccuracy = checked)
            renderLiveWatermarkedPreview()
        }
    }

    private fun lookupPlusCodeOrCoords() {
        val quickText = binding.etGalleryQuickLookup.text?.toString()?.trim().orEmpty()
        val latRaw = binding.etGalleryLat.text?.toString()?.trim().orEmpty()
        val lonRaw = binding.etGalleryLon.text?.toString()?.trim().orEmpty()
        val queryToResolve = quickText.ifBlank {
            if (latRaw.isNotEmpty() && lonRaw.isNotEmpty()) "$latRaw, $lonRaw" else ""
        }
        if (queryToResolve.isEmpty()) {
            Toast.makeText(this, "Enter a Plus Code or Latitude/Longitude first", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnGalleryLookupLocation.isEnabled = false
        lifecycleScope.launch {
            val resolved = LocationInputResolver.resolveInput(
                context = this@GalleryGpsEditorActivity,
                rawInput = queryToResolve,
                referenceLat = workingGps.latitude,
                referenceLon = workingGps.longitude
            )
            binding.btnGalleryLookupLocation.isEnabled = true
            if (resolved != null) {
                hasUserChangedLocationInEditor = true
                workingWeather = null
                workingGps = GpsSnapshot(
                    hasFix = true,
                    latitude = resolved.latitude,
                    longitude = resolved.longitude,
                    accuracyMeters = 0f,
                    altitudeMeters = 0.0,
                    hasAltitude = false,
                    isMslAltitude = false,
                    gpsTimestampMillis = System.currentTimeMillis(),
                    city = resolved.city.ifBlank { resolved.locationTitle },
                    district = resolved.district,
                    province = resolved.province,
                    country = resolved.country,
                    streetAddress = resolved.fullAddress,
                    isOfflineAddress = false,
                    locationSource = LocationSource.MANUAL_MAP
                )
                populateLocationInputsFromGps()
                renderLiveWatermarkedPreview()
                Toast.makeText(
                    this@GalleryGpsEditorActivity,
                    "Location found: ${resolved.locationTitle}",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this@GalleryGpsEditorActivity,
                    "Could not resolve Plus Code or coordinates",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun applyTypedLocationInputs() {
        val headline = binding.etGalleryLocationTitle.text?.toString()?.trim().orEmpty()
        val address = binding.etGalleryFullAddress.text?.toString()?.trim().orEmpty()
        val latStr = binding.etGalleryLat.text?.toString()?.trim().orEmpty()
        val lonStr = binding.etGalleryLon.text?.toString()?.trim().orEmpty()
        val lat = latStr.toDoubleOrNull()
        val lon = lonStr.toDoubleOrNull()

        if (selectedIsVideo && initialVideoTitleInput.isNotEmpty() &&
            (headline != initialVideoTitleInput ||
                address != initialVideoAddressInput ||
                latStr != initialVideoLatInput ||
                lonStr != initialVideoLonInput)
        ) {
            hasUserChangedLocationInEditor = true
        }

        val nextLat = (lat ?: workingGps.latitude).coerceIn(-90.0, 90.0)
        val nextLon = (lon ?: workingGps.longitude).coerceIn(-180.0, 180.0)
        val coordsChanged = abs(nextLat - workingGps.latitude) > 0.0001 ||
            abs(nextLon - workingGps.longitude) > 0.0001
        if (coordsChanged) {
            workingWeather = null
        }

        workingGps = workingGps.copy(
            hasFix = true,
            latitude = nextLat,
            longitude = nextLon,
            altitudeMeters = if (coordsChanged) 0.0 else workingGps.altitudeMeters,
            hasAltitude = if (coordsChanged) false else workingGps.hasAltitude,
            isMslAltitude = if (coordsChanged) false else workingGps.isMslAltitude,
            city = headline.ifBlank { workingGps.city },
            district = "",
            province = "",
            country = "",
            streetAddress = address,
            isOfflineAddress = false
        )
    }

    private fun showSavedLocationsDialog() {
        lifecycleScope.launch(Dispatchers.IO) {
            val dao = SavedLocationDatabase.getInstance(this@GalleryGpsEditorActivity).savedLocationDao()
            val allItems = dao.getAll().toMutableList()
            withContext(Dispatchers.Main) {
                if (allItems.isEmpty()) {
                    MaterialAlertDialogBuilder(this@GalleryGpsEditorActivity)
                        .setTitle("No Saved Locations Yet")
                        .setMessage("Save any location using \"Save Bookmark\" or from the Google Map Picker to reuse it anytime with one tap.")
                        .setPositiveButton("Open Map Picker") { _, _ ->
                            binding.btnOpenMapPicker.performClick()
                        }
                        .setNegativeButton("Close", null)
                        .show()
                    return@withContext
                }

                val container = LinearLayout(this@GalleryGpsEditorActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(36, 20, 36, 8)
                }

                val searchBox = EditText(this@GalleryGpsEditorActivity).apply {
                    hint = "Search saved locations..."
                    setSingleLine(true)
                }

                val listView = ListView(this@GalleryGpsEditorActivity)
                val visibleItems = allItems.toMutableList()
                val adapter = ArrayAdapter(
                    this@GalleryGpsEditorActivity,
                    android.R.layout.simple_list_item_1,
                    visibleItems.map { formatSavedItemRow(it) }.toMutableList()
                )
                listView.adapter = adapter

                container.addView(searchBox)
                container.addView(listView)

                val dialog = MaterialAlertDialogBuilder(this@GalleryGpsEditorActivity)
                    .setTitle("Saved GPS Locations (Tap to Apply, Hold to Edit)")
                    .setView(container)
                    .setNegativeButton("Close", null)
                    .create()

                searchBox.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val q = s?.toString()?.trim().orEmpty().lowercase(Locale.US)
                        visibleItems.clear()
                        if (q.isEmpty()) {
                            visibleItems.addAll(allItems)
                        } else {
                            visibleItems.addAll(
                                allItems.filter {
                                    it.label.lowercase(Locale.US).contains(q) ||
                                        it.locationTitle.lowercase(Locale.US).contains(q) ||
                                        it.fullAddress.lowercase(Locale.US).contains(q)
                                }
                            )
                        }
                        adapter.clear()
                        adapter.addAll(visibleItems.map { formatSavedItemRow(it) })
                        adapter.notifyDataSetChanged()
                    }
                })

                listView.setOnItemClickListener { _, _, position, _ ->
                    val chosen = visibleItems.getOrNull(position) ?: return@setOnItemClickListener
                    hasUserChangedLocationInEditor = true
                    workingWeather = null
                    workingGps = chosen.toGpsSnapshot()
                    populateLocationInputsFromGps()
                    renderLiveWatermarkedPreview()
                    Toast.makeText(
                        this@GalleryGpsEditorActivity,
                        "Applied saved location: ${chosen.label}",
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                }

                listView.setOnItemLongClickListener { _, _, position, _ ->
                    val target = visibleItems.getOrNull(position) ?: return@setOnItemLongClickListener true
                    dialog.dismiss()
                    showSavedLocationManageMenu(target)
                    true
                }

                dialog.show()
            }
        }
    }

    private fun formatSavedItemRow(entity: SavedLocationEntity): String {
        return "${entity.label}\n${entity.locationTitle} (${String.format(Locale.US, "%.5f, %.5f", entity.latitude, entity.longitude)})"
    }

    private fun showSavedLocationManageMenu(entity: SavedLocationEntity) {
        val options = arrayOf("Apply Location", "Rename Bookmark", "Delete Bookmark")
        MaterialAlertDialogBuilder(this)
            .setTitle(entity.label)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        hasUserChangedLocationInEditor = true
                        workingWeather = null
                        workingGps = entity.toGpsSnapshot()
                        populateLocationInputsFromGps()
                        renderLiveWatermarkedPreview()
                    }
                    1 -> {
                        val input = EditText(this).apply {
                            setText(entity.label)
                            setPadding(42, 32, 42, 32)
                        }
                        MaterialAlertDialogBuilder(this)
                            .setTitle("Rename Saved Location")
                            .setView(input)
                            .setPositiveButton("Rename") { _, _ ->
                                val nextLabel = input.text?.toString()?.trim().orEmpty().ifBlank { entity.label }
                                lifecycleScope.launch(Dispatchers.IO) {
                                    SavedLocationDatabase.getInstance(this@GalleryGpsEditorActivity)
                                        .savedLocationDao()
                                        .rename(entity.id, nextLabel)
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(this@GalleryGpsEditorActivity, "Bookmark renamed", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    2 -> {
                        lifecycleScope.launch(Dispatchers.IO) {
                            SavedLocationDatabase.getInstance(this@GalleryGpsEditorActivity)
                                .savedLocationDao()
                                .deleteById(entity.id)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(this@GalleryGpsEditorActivity, "Bookmark deleted", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            .show()
    }

    private fun promptSaveCurrentLocationToDb() {
        val title = workingGps.buildLocationHeadline()
        val address = workingGps.streetAddress.ifBlank { title }
        val input = EditText(this).apply {
            setText(title)
            hint = "Bookmark Name (e.g. Head Office)"
            setPadding(42, 32, 42, 32)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Save Location Bookmark")
            .setMessage("Save this GPS location so you can apply it to any gallery photo in one tap:")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val label = input.text?.toString()?.trim().orEmpty().ifBlank { title }
                lifecycleScope.launch(Dispatchers.IO) {
                    SavedLocationDatabase.getInstance(this@GalleryGpsEditorActivity)
                        .savedLocationDao()
                        .insert(
                            SavedLocationEntity(
                                label = label,
                                locationTitle = title,
                                fullAddress = address,
                                latitude = workingGps.latitude,
                                longitude = workingGps.longitude
                            )
                        )
                    withContext(Dispatchers.Main) {
                        workingGps = workingGps.copy(locationSource = LocationSource.SAVED_LOCATION)
                        populateLocationInputsFromGps()
                        Toast.makeText(
                            this@GalleryGpsEditorActivity,
                            "Saved \"$label\" to Saved Locations",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun resolveGalleryWeather(
        cfg: WatermarkConfig,
        gps: GpsSnapshot,
        targetMillis: Long
    ): WeatherSnapshot? {
        if (cfg.watermarkStyle != WatermarkStyle.GPS_CAM_PREMIUM) return null
        if (!gps.hasFix) {
            return WeatherSnapshot(hasData = false, statusLabel = "Weather Unavailable")
        }
        val existing = workingWeather
        if (existing != null &&
            existing.hasData &&
            abs(existing.latitude - gps.latitude) < 0.005 &&
            abs(existing.longitude - gps.longitude) < 0.005 &&
            abs(System.currentTimeMillis() - targetMillis) <= 3_600_000L &&
            !existing.isHistorical
        ) {
            return existing
        }
        if (!hasReliableTimestamp) {
            return WeatherSnapshot(hasData = false, statusLabel = "Weather Unavailable")
        }
        return OpenMeteoWeatherProvider.getOrFetchHistoricalBlocking(
            this,
            gps.latitude,
            gps.longitude,
            targetMillis
        )
    }

    private fun renderLiveWatermarkedPreview() {
        val base = previewBaseBitmap ?: return
        val cfgSnap = workingConfig.copy()
        val gpsSnap = workingGps.copy()
        val logoSnap = logoBitmap
        val nowMs = System.currentTimeMillis()
        val targetMillis = PhotoMetadataEngine.normalizeToSecondMillis(
            cfgSnap.resolveTimestampMillis(gpsSnap, nowMs)
        )
        if (!selectedIsVideo && selectedIsAlreadyWatermarkedShamailPhoto && !selectedHasCleanOriginal) {
            previewRenderJob?.cancel()
            binding.ivGalleryWatermarkedPreview.setImageBitmap(base)
            return
        }

        val shouldReplaceVideo = selectedIsVideo &&
            (selectedDisplayName?.startsWith("SHAMAIL_VID_", ignoreCase = true) == true)
        val forceOpaquePhotoBg = false

        if (selectedIsVideo && binding.vvGalleryVideo.isPlaying) {
            binding.vvGalleryVideo.pause()
            binding.vvGalleryVideo.visibility = View.GONE
            binding.ivGalleryWatermarkedPreview.visibility = View.VISIBLE
            binding.btnGalleryPlayVideo.visibility = View.VISIBLE
        }

        previewRenderJob?.cancel()
        previewRenderJob = lifecycleScope.launch(Dispatchers.Default) {
            val needsMap = (cfgSnap.watermarkStyle == WatermarkStyle.GPS_MAP_CAMERA ||
                cfgSnap.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM) && gpsSnap.hasFix
            val mapThumb = if (needsMap) {
                SatelliteMapThumbnailProvider.getOrFetchBlocking(
                    this@GalleryGpsEditorActivity,
                    gpsSnap.latitude,
                    gpsSnap.longitude
                )
            } else {
                null
            }
            val resolvedWeather = resolveGalleryWeather(cfgSnap, gpsSnap, targetMillis)
            val rendered = WatermarkRenderer.renderOntoBitmap(
                source = base,
                config = cfgSnap,
                gps = gpsSnap,
                logoBitmap = logoSnap,
                captureMillis = nowMs,
                forceOpaqueBackground = forceOpaquePhotoBg,
                replaceExistingWatermark = shouldReplaceVideo,
                oldGpsForRemoval = gpsSnap,
                mapThumbnailBitmap = mapThumb,
                weather = resolvedWeather,
                oldWeatherForRemoval = workingWeather
            )
            withContext(Dispatchers.Main) {
                if (resolvedWeather != null && resolvedWeather.hasData) {
                    workingWeather = resolvedWeather
                }
                val old = currentRenderedPreview
                currentRenderedPreview = rendered
                binding.ivGalleryWatermarkedPreview.setImageBitmap(rendered)
                if (old != null && old != base && !old.isRecycled) {
                    old.recycle()
                }
            }
        }
    }

    private fun exportWatermarkedGalleryPhoto() {
        if (!AuthManager.isAdmin(this)) {
            finish()
            return
        }
        if (isSaving) return
        val sourceUri = selectedSourceUri
        if (sourceUri == null) {
            Toast.makeText(this, "Please select a photo or video from your gallery first", Toast.LENGTH_SHORT).show()
            openPhotoPicker()
            return
        }

        applyTypedLocationInputs()
        isSaving = true
        binding.btnSaveGalleryGpsTop.isEnabled = false
        binding.btnSaveGalleryGpsBottom.isEnabled = false

        val exportCfg = workingConfig.copy()
        val exportGps = workingGps.copy()
        val exportMillis = PhotoMetadataEngine.normalizeToSecondMillis(System.currentTimeMillis())
        val displayedMillis = PhotoMetadataEngine.normalizeToSecondMillis(
            exportCfg.resolveTimestampMillis(exportGps, exportMillis)
        )

        if (selectedIsVideo) {
            if (binding.vvGalleryVideo.isPlaying) {
                binding.vvGalleryVideo.stopPlayback()
            }
            binding.progressGalleryVideo.progress = 0
            binding.progressGalleryVideo.visibility = View.VISIBLE
            binding.tvGalleryVideoProgress.visibility = View.VISIBLE
            binding.tvGalleryVideoProgress.text = "Rendering GPS watermark on video (0%)..."

            val isAlreadyWatermarkedShamailVid =
                selectedDisplayName?.startsWith("SHAMAIL_VID_", ignoreCase = true) == true

            lifecycleScope.launch(Dispatchers.IO) {
                val vidCtx = if (isAlreadyWatermarkedShamailVid && !selectedDisplayName.isNullOrBlank()) {
                    PhotoStorageManager.loadEditableVideoContext(
                        context = this@GalleryGpsEditorActivity,
                        videoUri = sourceUri,
                        displayName = selectedDisplayName!!,
                        filePath = null,
                        fallbackConfig = exportCfg
                    )
                } else null
                val exportWeather = resolveGalleryWeather(exportCfg, exportGps, displayedMillis)

                val savedPair = if (vidCtx != null) {
                    val keepMovingTimeline = !hasUserChangedLocationInEditor && vidCtx.gpsTimeline.isNotEmpty()
                    PhotoStorageManager.saveEditedVideoCopy(
                        context = this@GalleryGpsEditorActivity,
                        editable = vidCtx.copy(config = exportCfg),
                        editedMillis = displayedMillis,
                        is24HourFormat = exportCfg.is24HourFormat,
                        dateFormatPattern = exportCfg.dateFormatPattern,
                        editedGps = exportGps,
                        preserveGpsTimeline = keepMovingTimeline,
                        editedWeather = exportWeather
                    ) { progress ->
                        val pct = (progress * 100f).toInt().coerceIn(0, 100)
                        runOnUiThread {
                            binding.progressGalleryVideo.progress = pct
                            binding.tvGalleryVideoProgress.text = "Rendering GPS watermark on video ($pct%)..."
                        }
                    }
                } else {
                    PhotoStorageManager.processAndSaveWatermarkedVideo(
                        context = this@GalleryGpsEditorActivity,
                        sourceUri = sourceUri,
                        config = exportCfg,
                        gps = exportGps,
                        captureDeviceMillis = displayedMillis,
                        replaceExistingWatermark = isAlreadyWatermarkedShamailVid,
                        oldGpsForRemoval = exportGps,
                        weatherSnapshot = exportWeather
                    ) { progress ->
                        val pct = (progress * 100f).toInt().coerceIn(0, 100)
                        runOnUiThread {
                            binding.progressGalleryVideo.progress = pct
                            binding.tvGalleryVideoProgress.text = "Rendering GPS watermark on video ($pct%)..."
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    isSaving = false
                    binding.btnSaveGalleryGpsTop.isEnabled = true
                    binding.btnSaveGalleryGpsBottom.isEnabled = true
                    binding.progressGalleryVideo.visibility = View.GONE
                    binding.tvGalleryVideoProgress.visibility = View.GONE

                    if (savedPair != null) {
                        Toast.makeText(
                            this@GalleryGpsEditorActivity,
                            "Saved new GPS video to ${PhotoStorageManager.RELATIVE_MOVIES_PATH}",
                            Toast.LENGTH_LONG
                        ).show()
                        setResult(RESULT_OK)
                        finish()
                    } else {
                        Toast.makeText(
                            this@GalleryGpsEditorActivity,
                            "Failed to export watermarked gallery video",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            return
        }

        val origExif = sourceExifSnapshot
        val coordMoved = if (origExif?.latitude != null && origExif.longitude != null) {
            abs(exportGps.latitude - origExif.latitude) > 0.0001 ||
                abs(exportGps.longitude - origExif.longitude) > 0.0001
        } else {
            true
        }
        val timeChanged = if (origExif?.dateTimeMillis != null) {
            abs(displayedMillis - origExif.dateTimeMillis) > 60_000L
        } else {
            true
        }
        val hasCustomOverrides = origExif == null || coordMoved || timeChanged || exportGps.locationSource != LocationSource.LIVE_GPS

        val isShamailPhoto = selectedIsAlreadyWatermarkedShamailPhoto ||
            (selectedDisplayName?.startsWith("SHAMAIL_GPS_", ignoreCase = true) == true)
        if (isShamailPhoto && !selectedHasCleanOriginal) {
            isSaving = false
            binding.btnSaveGalleryGpsTop.isEnabled = true
            binding.btnSaveGalleryGpsBottom.isEnabled = true
            showLegacyWatermarkedPhotoAlert()
            return
        }

        val exportCleanName = selectedCleanSourceName ?: selectedDisplayName
        val exportBlobId = selectedCleanBlobId

        lifecycleScope.launch(Dispatchers.IO) {
            val exportWeather = resolveGalleryWeather(exportCfg, exportGps, displayedMillis)
            val fullResCleanCtx = if (selectedHasCleanOriginal && !exportCleanName.isNullOrBlank()) {
                PhotoStorageManager.loadCachedCleanOriginalContext(
                    context = this@GalleryGpsEditorActivity,
                    displayName = exportCleanName,
                    fallbackConfig = exportCfg,
                    preset = ResolutionPreset.MAX,
                    sourceExif = origExif ?: SourceExifSnapshot(null, null, null)
                )
            } else null
            val fullResBlobBitmap = if (fullResCleanCtx == null && selectedHasCleanOriginal && !exportBlobId.isNullOrBlank()) {
                PhotoStorageManager.loadCleanBlobBitmap(
                    context = this@GalleryGpsEditorActivity,
                    cleanBlobId = exportBlobId,
                    preset = ResolutionPreset.MAX
                )
            } else null
            val cleanMaxBitmap = fullResCleanCtx?.sourceBitmap
                ?: fullResBlobBitmap
                ?: PhotoStorageManager.decodeGalleryUriBitmap(
                    context = this@GalleryGpsEditorActivity,
                    sourceUri = sourceUri,
                    preset = ResolutionPreset.MAX
                )
            val exportSourceBitmap = if (cleanMaxBitmap != null && exportCfg.resolutionPreset.maxLongEdge > 0) {
                val longEdge = maxOf(cleanMaxBitmap.width, cleanMaxBitmap.height)
                if (longEdge > exportCfg.resolutionPreset.maxLongEdge) {
                    val scale = exportCfg.resolutionPreset.maxLongEdge.toFloat() / longEdge.toFloat()
                    Bitmap.createScaledBitmap(
                        cleanMaxBitmap,
                        (cleanMaxBitmap.width * scale).toInt().coerceAtLeast(1),
                        (cleanMaxBitmap.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                } else {
                    cleanMaxBitmap
                }
            } else {
                cleanMaxBitmap
            }
            var cleanBackupFailed = false
            val savedUri = if (exportSourceBitmap != null && cleanMaxBitmap != null) {
                val uri = PhotoStorageManager.processAndSaveWatermarkedPhoto(
                    context = this@GalleryGpsEditorActivity,
                    sourceBitmap = exportSourceBitmap,
                    config = exportCfg,
                    gps = exportGps,
                    captureDeviceMillis = exportMillis,
                    isGalleryImport = !selectedHasCleanOriginal,
                    hasCustomOverrides = hasCustomOverrides,
                    originalSourceExif = origExif,
                    sourceDisplayName = exportCleanName,
                    weatherSnapshot = exportWeather,
                    forceOpaqueBackground = false,
                    persistCleanSource = true,
                    existingCleanBlobId = exportBlobId,
                    cleanOriginalSourceBitmap = cleanMaxBitmap,
                    onCleanBackupFailed = { cleanBackupFailed = true }
                )
                if (exportSourceBitmap != cleanMaxBitmap && !exportSourceBitmap.isRecycled) {
                    exportSourceBitmap.recycle()
                }
                if (!cleanMaxBitmap.isRecycled) {
                    cleanMaxBitmap.recycle()
                }
                uri
            } else {
                null
            }

            withContext(Dispatchers.Main) {
                isSaving = false
                binding.btnSaveGalleryGpsTop.isEnabled = true
                binding.btnSaveGalleryGpsBottom.isEnabled = true

                if (savedUri != null) {
                    val msg = if (cleanBackupFailed) {
                        "Saved GPS photo (warning: clean original backup failed)"
                    } else {
                        "Saved new GPS photo to ${PhotoStorageManager.RELATIVE_PICTURES_PATH}"
                    }
                    Toast.makeText(
                        this@GalleryGpsEditorActivity,
                        msg,
                        Toast.LENGTH_LONG
                    ).show()
                    setResult(RESULT_OK)
                    finish()
                } else {
                    Toast.makeText(
                        this@GalleryGpsEditorActivity,
                        "Failed to export watermarked gallery photo",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        previewRenderJob?.cancel()
        runCatching { binding.vvGalleryVideo.stopPlayback() }
        previewBaseBitmap?.let { if (!it.isRecycled) it.recycle() }
    }
}
