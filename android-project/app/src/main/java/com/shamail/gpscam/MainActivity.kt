package com.shamail.gpscam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Range
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SoundEffectConstants
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionFilter
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import com.google.android.material.slider.Slider
import com.shamail.gpscam.camera.CameraCapabilitiesInspector
import com.shamail.gpscam.camera.CameraHardwareCapabilities
import com.shamail.gpscam.camera.CameraSceneMode
import com.shamail.gpscam.camera.ProControlState
import com.shamail.gpscam.camera.WhiteBalanceOption
import com.shamail.gpscam.data.AppPreferences
import com.shamail.gpscam.data.AuthManager
import com.shamail.gpscam.data.GpsSnapshot
import com.shamail.gpscam.data.TimestampMode
import com.shamail.gpscam.data.VideoGpsKeyframe
import com.shamail.gpscam.data.VideoQualityTier
import com.shamail.gpscam.data.VideoResolutionPref
import com.shamail.gpscam.data.WatermarkConfig
import com.shamail.gpscam.data.WatermarkStyle
import com.shamail.gpscam.data.WeatherSnapshot
import com.shamail.gpscam.databinding.ActivityMainBinding
import com.shamail.gpscam.location.LocationHelper
import com.shamail.gpscam.metadata.PhotoMetadataEngine
import com.shamail.gpscam.storage.PhotoStorageManager
import com.shamail.gpscam.ui.DateTimeEditorSheet
import com.shamail.gpscam.watermark.WatermarkRenderer
import com.shamail.gpscam.weather.OpenMeteoWeatherProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPreferences
    private lateinit var locationHelper: LocationHelper

    private var watermarkConfig = WatermarkConfig()
    private var gpsSnapshot = GpsSnapshot()
    private var latestWeatherSnapshot: WeatherSnapshot? = null
    private var cachedLogoBitmap: Bitmap? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var activeCamera: Camera? = null
    private var lensFacing: Int = CameraSelector.LENS_FACING_BACK
    private var flashMode: Int = ImageCapture.FLASH_MODE_AUTO
    private var isVideoMode: Boolean = false
    private var isTorchEnabled: Boolean = false
    private var isCapturingPhoto: Boolean = false
    private var isRecordingVideo: Boolean = false
    private var isProcessingVideo: Boolean = false
    private var recordingStartElapsedMs: Long = 0L
    private var recordedVideoGpsTimeline = mutableListOf<VideoGpsKeyframe>()
    private var activeVideoCaptureGpsSeed: GpsSnapshot? = null

    private var observedZoomLiveData: LiveData<ZoomState>? = null
    private var currentZoomRatio: Float = 1.0f
    private var minZoomRatio: Float = 1.0f
    private var maxZoomRatio: Float = 1.0f
    private var isUpdatingZoomUiFromCamera: Boolean = false
    private var isDraggingZoomSlider: Boolean = false
    private var supportedZoomPresets: List<Float> = emptyList()
    private val zoomPresetViews = mutableListOf<Pair<Float, TextView>>()
    private var isPinchingZoom: Boolean = false
    private var pinchOccurredInGesture: Boolean = false
    private lateinit var scaleGestureDetector: ScaleGestureDetector

    private enum class ProCategory(val label: String) {
        EV("EV"),
        ISO("ISO"),
        SHUTTER("Shutter"),
        WB("WB"),
        FOCUS("Focus"),
        SCENE("Mode")
    }

    private var extensionsManager: ExtensionsManager? = null
    private var currentCapabilities = CameraHardwareCapabilities()
    private var proState = ProControlState()
    private var isProPanelExpanded: Boolean = false
    private var activeProCategory: ProCategory = ProCategory.EV
    private var isUpdatingProSlider: Boolean = false
    private var usingVendorExtension: Boolean = false
    private val focusRingHideRunnable = Runnable {
        binding.viewFocusRing.visibility = View.GONE
    }

    private val zoomStateObserver = Observer<ZoomState> { state ->
        onCameraZoomStateChanged(state)
    }

    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockTicker = object : Runnable {
        override fun run() {
            refreshWatermarkAndHeader()
            clockHandler.postDelayed(this, 1000L)
        }
    }

    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (isRecordingVideo) {
                val elapsedSec = ((SystemClock.elapsedRealtime() - recordingStartElapsedMs) / 1000L).coerceAtLeast(0L)
                val mins = elapsedSec / 60L
                val secs = elapsedSec % 60L
                binding.tvRecTimer.text = String.format(Locale.US, "%02d:%02d", mins, secs)
                clockHandler.postDelayed(this, 500L)
            }
        }
    }

    private val postCaptureEditLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshGalleryBadge()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Microphone permission denied · Video will record without audio",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val hasCam = grants[Manifest.permission.CAMERA] == true || hasCameraPermission()
        if (hasCam) {
            binding.permissionOverlay.visibility = View.GONE
            startCamera()
            if (hasLocationPermission()) {
                locationHelper.startUpdates()
            } else {
                binding.tvGpsStatus.text = "GPS permission off · Camera ready"
            }
            refreshGalleryBadge()
        } else {
            showPermissionOverlay(permanentlyDenied = !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!AuthManager.hasActiveSession(this)) {
            startActivity(Intent(this, AppLoginActivity::class.java))
            finish()
            return
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        val initialCfg = effectiveConfigForRole(prefs.loadConfig())
        watermarkConfig = initialCfg
        lensFacing = if (initialCfg.defaultLensFacing == 0) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        flashMode = when (initialCfg.defaultFlashMode) {
            1 -> ImageCapture.FLASH_MODE_ON
            2 -> ImageCapture.FLASH_MODE_OFF
            else -> ImageCapture.FLASH_MODE_AUTO
        }

        locationHelper = LocationHelper(this, lifecycleScope) { updatedGps ->
            gpsSnapshot = updatedGps
            if (isRecordingVideo && updatedGps.hasFix) {
                val offsetMs = (SystemClock.elapsedRealtime() - recordingStartElapsedMs).coerceAtLeast(0L)
                appendRecordingGpsKeyframe(offsetMs, updatedGps.copy())
            }
            maybeFetchPremiumWeatherAsync(updatedGps)
            refreshWatermarkAndHeader()
        }

        setupInteractiveControls()
        reloadSettingsAndAssets()
        checkAndRequestRuntimePermissions()
    }

    override fun onResume() {
        super.onResume()
        if (!AuthManager.hasActiveSession(this)) {
            startActivity(Intent(this, AppLoginActivity::class.java))
            finish()
            return
        }
        reloadSettingsAndAssets()
        clockHandler.post(clockTicker)
        if (hasCameraPermission()) {
            binding.permissionOverlay.visibility = View.GONE
            startCamera()
        }
        if (hasLocationPermission() && watermarkConfig.autoLocationEnabled) {
            locationHelper.startUpdates()
        } else {
            locationHelper.stopUpdates()
        }
        refreshGalleryBadge()
    }

    override fun onPause() {
        super.onPause()
        clockHandler.removeCallbacks(clockTicker)
        clockHandler.removeCallbacks(recTimerRunnable)
        clockHandler.removeCallbacks(focusRingHideRunnable)
        locationHelper.stopUpdates()
        if (isRecordingVideo) {
            activeRecording?.stop()
        }
    }

    private fun setupInteractiveControls() {
        binding.btnProControls.setOnClickListener {
            if (isRecordingVideo) return@setOnClickListener
            isProPanelExpanded = !isProPanelExpanded
            updateProControlsVisibilityAndUi()
        }

        binding.tvVideoStabToggle.setOnClickListener {
            if (isRecordingVideo || isProcessingVideo) return@setOnClickListener
            val next = !watermarkConfig.videoStabilizationEnabled
            watermarkConfig = watermarkConfig.copy(videoStabilizationEnabled = next)
            prefs.saveConfig(watermarkConfig)
            cameraProvider?.let { bindCameraUseCases(it) }
        }

        binding.btnProParamAuto.setOnClickListener {
            when (activeProCategory) {
                ProCategory.EV -> proState = proState.copy(exposureCompIndex = 0)
                ProCategory.ISO -> proState = proState.copy(manualIso = null)
                ProCategory.SHUTTER -> proState = proState.copy(manualShutterNs = null)
                ProCategory.FOCUS -> proState = proState.copy(manualFocusDistance = null)
                else -> {}
            }
            applyCurrentProControls()
            refreshActiveProControlPanel()
        }

        binding.sliderProParam.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || isUpdatingProSlider) return@addOnChangeListener
            when (activeProCategory) {
                ProCategory.EV -> {
                    proState = proState.copy(
                        exposureCompIndex = value.roundToInt(),
                        manualIso = null,
                        manualShutterNs = null
                    )
                    applyCurrentProControls()
                    refreshActiveProValueLabel()
                }
                ProCategory.ISO -> {
                    val range = currentCapabilities.isoRange ?: return@addOnChangeListener
                    val iso = sliderFractionToIso(value, range)
                    proState = proState.copy(manualIso = iso)
                    applyCurrentProControls()
                    refreshActiveProValueLabel()
                }
                ProCategory.SHUTTER -> {
                    val range = currentCapabilities.shutterRangeNs ?: return@addOnChangeListener
                    val shutterNs = sliderFractionToShutterNs(value, range)
                    proState = proState.copy(manualShutterNs = shutterNs)
                    applyCurrentProControls()
                    refreshActiveProValueLabel()
                }
                ProCategory.FOCUS -> {
                    val maxD = currentCapabilities.minFocusDistanceDiopters
                    val dist = (value * maxD).coerceIn(0f, maxD)
                    proState = proState.copy(manualFocusDistance = dist)
                    applyCurrentProControls()
                    refreshActiveProValueLabel()
                }
                else -> {}
            }
        }

        binding.btnFlash.setOnClickListener {
            if (isVideoMode) {
                toggleVideoTorch()
            } else {
                cycleFlashMode()
            }
        }

        binding.tvModePhoto.setOnClickListener {
            if (isVideoMode) switchCaptureMode(video = false)
        }

        binding.tvModeVideo.setOnClickListener {
            if (!isVideoMode) switchCaptureMode(video = true)
        }

        binding.btnGalleryGps.setOnClickListener {
            if (!AuthManager.isAdmin(this)) return@setOnClickListener
            val galleryGpsIntent = Intent(this, GalleryGpsEditorActivity::class.java).apply {
                putExtra("gps_has_fix", gpsSnapshot.hasFix)
                putExtra("gps_lat", gpsSnapshot.latitude)
                putExtra("gps_lon", gpsSnapshot.longitude)
                putExtra("gps_has_alt", gpsSnapshot.hasAltitude)
                putExtra("gps_alt", gpsSnapshot.altitudeMeters)
                putExtra("gps_is_msl", gpsSnapshot.isMslAltitude)
                putExtra("gps_city", gpsSnapshot.city)
                putExtra("gps_district", gpsSnapshot.district)
                putExtra("gps_province", gpsSnapshot.province)
                putExtra("gps_country", gpsSnapshot.country)
                putExtra("gps_street", gpsSnapshot.streetAddress)
            }
            postCaptureEditLauncher.launch(galleryGpsIntent)
        }

        binding.btnTimestampMode.setOnClickListener {
            if (!AuthManager.isAdmin(this)) return@setOnClickListener
            openDateTimeEditor()
        }

        binding.watermarkPreview.setOnClickListener {
            if (!AuthManager.isAdmin(this)) return@setOnClickListener
            openDateTimeEditor()
        }

        binding.btnSettings.setOnClickListener {
            if (!AuthManager.isAdmin(this)) return@setOnClickListener
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnGallery.setOnClickListener {
            if (isRecordingVideo) return@setOnClickListener
            startActivity(Intent(this, GalleryActivity::class.java))
        }

        binding.btnSwitchCamera.setOnClickListener {
            if (isRecordingVideo) return@setOnClickListener
            switchFrontRearCamera()
        }

        binding.btnCapture.setOnClickListener {
            it.playSoundEffect(SoundEffectConstants.CLICK)
            if (isVideoMode) {
                toggleVideoRecording()
            } else {
                captureAndOpenPostCaptureEditor()
            }
        }

        setupZoomControls()

        scaleGestureDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    isPinchingZoom = true
                    pinchOccurredInGesture = true
                    return maxZoomRatio > minZoomRatio + 0.05f
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (maxZoomRatio <= minZoomRatio + 0.05f) return false
                    val factor = detector.scaleFactor
                    if (!factor.isFinite() || factor <= 0f) return false
                    val nextZoom = (currentZoomRatio * factor).coerceIn(minZoomRatio, maxZoomRatio)
                    applyCameraZoomRatio(nextZoom)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    isPinchingZoom = false
                }
            }
        )

        binding.viewFinder.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                pinchOccurredInGesture = false
            }
            if (event.pointerCount > 1 || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                pinchOccurredInGesture = true
            }

            scaleGestureDetector.onTouchEvent(event)

            if (event.actionMasked == MotionEvent.ACTION_UP &&
                !isPinchingZoom &&
                !pinchOccurredInGesture &&
                binding.viewFinder.width > 0 &&
                binding.viewFinder.height > 0
            ) {
                view.performClick()
                showFocusRingAt(event.x, event.y)
                if (proState.manualFocusDistance != null) {
                    proState = proState.copy(manualFocusDistance = null)
                    applyCurrentProControls()
                    if (isProPanelExpanded) refreshActiveProControlPanel()
                }
                val factory = binding.viewFinder.meteringPointFactory
                val point = factory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(
                    point,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                )
                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                    .build()
                runCatching {
                    activeCamera?.cameraControl?.startFocusAndMetering(action)
                }
            }
            true
        }

        binding.btnGrantPermissions.setOnClickListener {
            if (!hasCameraPermission() && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(intent)
            } else {
                requestRequiredPermissions()
            }
        }

        updateModeToggleUi()
    }

    private fun effectiveConfigForRole(rawConfig: WatermarkConfig): WatermarkConfig {
        return if (AuthManager.isAdmin(this)) {
            rawConfig
        } else {
            rawConfig.copy(
                timestampMode = TimestampMode.AUTO_DEVICE,
                openEditorAfterCapture = false,
                autoLocationEnabled = true
            )
        }
    }

    private fun applyRoleRestrictions() {
        val isAdmin = AuthManager.isAdmin(this)
        binding.btnGalleryGps.visibility = if (isAdmin) View.VISIBLE else View.GONE
        binding.btnGalleryGps.isEnabled = isAdmin
        binding.btnTimestampMode.visibility = if (isAdmin) View.VISIBLE else View.GONE
        binding.btnTimestampMode.isEnabled = isAdmin
        binding.btnSettings.visibility = if (isAdmin) View.VISIBLE else View.GONE
        binding.btnSettings.isEnabled = isAdmin
        binding.watermarkPreview.isClickable = isAdmin
    }

    private fun reloadSettingsAndAssets() {
        watermarkConfig = effectiveConfigForRole(prefs.loadConfig())
        cachedLogoBitmap = WatermarkRenderer.loadLogoBitmap(this, watermarkConfig)
        if (cachedLogoBitmap != null) {
            binding.ivHeaderLogo.setImageBitmap(cachedLogoBitmap)
        }
        applyRoleRestrictions()
        updateTimestampButtonBadge()
        maybeFetchPremiumWeatherAsync(gpsSnapshot)
        refreshWatermarkAndHeader()
    }

    private fun maybeFetchPremiumWeatherAsync(gps: GpsSnapshot) {
        if (watermarkConfig.watermarkStyle != WatermarkStyle.GPS_CAM_PREMIUM || !gps.hasFix) {
            return
        }
        val cached = OpenMeteoWeatherProvider.getCachedCurrent(gps.latitude, gps.longitude)
        if (cached != null && cached.hasData) {
            latestWeatherSnapshot = cached
            return
        }
        OpenMeteoWeatherProvider.fetchCurrentAsync(this, gps.latitude, gps.longitude) { fetched ->
            if (fetched != null && fetched.hasData) {
                latestWeatherSnapshot = fetched
                refreshWatermarkAndHeader()
            }
        }
    }

    private fun updateTimestampButtonBadge() {
        binding.btnTimestampMode.text = "Date & Time"
    }

    private fun refreshWatermarkAndHeader() {
        val activeWeather = if (watermarkConfig.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM) {
            latestWeatherSnapshot
        } else {
            null
        }
        binding.watermarkPreview.updateState(
            newConfig = watermarkConfig,
            newGps = gpsSnapshot,
            newLogo = cachedLogoBitmap,
            currentMillis = System.currentTimeMillis(),
            newWeather = activeWeather
        )

        binding.tvGpsStatus.text = when {
            !watermarkConfig.autoLocationEnabled -> "Auto GPS Paused · Custom Location Ready"
            !hasLocationPermission() -> "Location permission off · Offline camera ready"
            gpsSnapshot.hasFix -> {
                val acc = String.format(Locale.US, "±%.1f m", gpsSnapshot.accuracyMeters)
                val modeTag = if (gpsSnapshot.isOfflineAddress) "Offline GPS" else "GPS Locked"
                "$modeTag ($acc) · ${gpsSnapshot.buildLocationHeadline()}"
            }
            else -> "Searching GPS satellites... (Camera ready)"
        }
    }

    private fun openDateTimeEditor() {
        if (!AuthManager.isAdmin(this)) return
        val sheet = DateTimeEditorSheet(gpsSnapshot) { updated ->
            watermarkConfig = effectiveConfigForRole(updated)
            updateTimestampButtonBadge()
            refreshWatermarkAndHeader()
        }
        sheet.show(supportFragmentManager, "DateTimeEditorSheet")
    }

    private fun checkAndRequestRuntimePermissions() {
        if (hasCameraPermission() && hasLocationPermission()) {
            binding.permissionOverlay.visibility = View.GONE
            startCamera()
            locationHelper.startUpdates()
            refreshGalleryBadge()
        } else {
            requestRequiredPermissions()
        }
    }

    private fun requestRequiredPermissions() {
        val required = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            required.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            required.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            required.add(Manifest.permission.READ_MEDIA_IMAGES)
            required.add(Manifest.permission.READ_MEDIA_VIDEO)
        }
        permissionLauncher.launch(required.toTypedArray())
    }

    private fun showPermissionOverlay(permanentlyDenied: Boolean) {
        binding.permissionOverlay.visibility = View.VISIBLE
        binding.btnGrantPermissions.text = if (permanentlyDenied) {
            "Open App Settings"
        } else {
            "Grant Camera & GPS Permissions"
        }
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun switchCaptureMode(video: Boolean) {
        if (isRecordingVideo || isCapturingPhoto || isProcessingVideo) return
        if (isVideoMode == video) return
        isVideoMode = video
        isTorchEnabled = false
        updateModeToggleUi()
        if (video && !hasAudioPermission()) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        cameraProvider?.let { bindCameraUseCases(it) }
    }

    private fun updateModeToggleUi() {
        if (isVideoMode) {
            binding.tvModePhoto.background = null
            binding.tvModePhoto.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvModeVideo.setBackgroundResource(R.drawable.bg_mode_tab_active)
            binding.tvModeVideo.setTextColor(ContextCompat.getColor(this, R.color.gold_on_primary))
            binding.btnCapture.contentDescription = if (isRecordingVideo) "Stop Video Recording" else "Record GPS Video"
            binding.viewShutterInner.setBackgroundResource(
                if (isRecordingVideo) R.drawable.bg_shutter_inner_video_recording
                else R.drawable.bg_shutter_inner_video_idle
            )
        } else {
            binding.tvModeVideo.background = null
            binding.tvModeVideo.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvModePhoto.setBackgroundResource(R.drawable.bg_mode_tab_active)
            binding.tvModePhoto.setTextColor(ContextCompat.getColor(this, R.color.gold_on_primary))
            binding.btnCapture.contentDescription = "Capture GPS Photo"
            binding.viewShutterInner.setBackgroundResource(R.drawable.bg_shutter_inner)
        }
    }

    private fun startCamera() {
        if (isRecordingVideo) return
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                val provider = cameraProviderFuture.get()
                cameraProvider = provider
                bindCameraUseCases(provider)
                if (extensionsManager == null) {
                    runCatching {
                        val extFuture = ExtensionsManager.getInstanceAsync(this, provider)
                        extFuture.addListener({
                            runCatching {
                                extensionsManager = extFuture.get()
                                activeCamera?.cameraInfo?.let { info ->
                                    val baseSel = CameraSelector.Builder()
                                        .requireLensFacing(lensFacing)
                                        .build()
                                    currentCapabilities = CameraCapabilitiesInspector.inspect(
                                        cameraInfo = info,
                                        selector = baseSel,
                                        extensionsManager = extensionsManager
                                    )
                                    updateProControlsVisibilityAndUi()
                                }
                            }
                        }, ContextCompat.getMainExecutor(this))
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "Camera initialization error: ${e.localizedMessage ?: "Unavailable"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCameraUseCases(provider: ProcessCameraProvider) {
        if (isRecordingVideo) return
        val preview = Preview.Builder()
            .build()
            .also {
                it.setSurfaceProvider(binding.viewFinder.surfaceProvider)
            }

        val requestedSelector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        val baseSelector = if (runCatching { provider.hasCamera(requestedSelector) }.getOrDefault(false)) {
            requestedSelector
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        val availableInfos = provider.availableCameraInfos
        val targetCameraInfo = runCatching { baseSelector.filter(availableInfos).firstOrNull() }.getOrNull()
        val preCaps = if (targetCameraInfo != null) {
            CameraCapabilitiesInspector.inspect(
                cameraInfo = targetCameraInfo,
                selector = baseSelector,
                extensionsManager = extensionsManager
            )
        } else {
            CameraHardwareCapabilities()
        }
        currentCapabilities = preCaps

        try {
            provider.unbindAll()
            usingVendorExtension = false
            if (isVideoMode) {
                imageCapture = null
                val resolvedQuality = preCaps.resolveVideoQuality(watermarkConfig.videoResolutionPref)
                val resolvedFps = preCaps.resolveVideoFps(resolvedQuality, watermarkConfig.videoTargetFps)
                val nominalSize = CameraCapabilitiesInspector.qualityNominalSize(resolvedQuality)
                val targetBitrate = CameraCapabilitiesInspector.computeVideoEncodingBitrate(
                    width = nominalSize.width,
                    height = nominalSize.height,
                    fps = resolvedFps,
                    tier = watermarkConfig.videoQualityTier
                )

                val qualitySelector = QualitySelector.from(
                    resolvedQuality,
                    FallbackStrategy.lowerQualityOrHigherThan(resolvedQuality)
                )
                val recorder = Recorder.Builder()
                    .setQualitySelector(qualitySelector)
                    .setTargetVideoEncodingBitRate(targetBitrate)
                    .build()

                val videoBuilder = VideoCapture.Builder(recorder)
                    .setTargetFrameRate(Range(resolvedFps, resolvedFps))
                CameraCapabilitiesInspector.applyInitialStabilizationAndFps(
                    extender = Camera2Interop.Extender(videoBuilder),
                    isVideoMode = true,
                    enableStabilization = watermarkConfig.videoStabilizationEnabled,
                    caps = preCaps,
                    targetFps = resolvedFps
                )
                val videoUseCase = videoBuilder.build()
                videoCapture = videoUseCase
                activeCamera = provider.bindToLifecycle(
                    this,
                    baseSelector,
                    preview,
                    videoUseCase
                )
                activeCamera?.cameraControl?.enableTorch(isTorchEnabled)
            } else {
                videoCapture = null
                isTorchEnabled = false

                var selectorToUse = baseSelector
                if (proState.sceneMode == CameraSceneMode.HDR && preCaps.supportsHdrExtension) {
                    val hdrSel = runCatching {
                        extensionsManager?.getExtensionEnabledCameraSelector(baseSelector, ExtensionMode.HDR)
                    }.getOrNull()
                    if (hdrSel != null) {
                        selectorToUse = hdrSel
                        usingVendorExtension = true
                    }
                } else if (proState.sceneMode == CameraSceneMode.NIGHT && preCaps.supportsNightExtension) {
                    val nightSel = runCatching {
                        extensionsManager?.getExtensionEnabledCameraSelector(baseSelector, ExtensionMode.NIGHT)
                    }.getOrNull()
                    if (nightSel != null) {
                        selectorToUse = nightSel
                        usingVendorExtension = true
                    }
                }

                val resSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .setResolutionFilter(ResolutionFilter { supportedSizes, _ ->
                        supportedSizes.sortedByDescending { it.width.toLong() * it.height.toLong() }
                    })
                    .build()

                val captureBuilder = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(resSelector)
                    .setFlashMode(flashMode)
                    .setJpegQuality(watermarkConfig.jpegQuality.coerceIn(70, 100))

                imageCapture = captureBuilder.build()
                activeCamera = try {
                    provider.bindToLifecycle(
                        this,
                        selectorToUse,
                        preview,
                        imageCapture
                    )
                } catch (_: Exception) {
                    usingVendorExtension = false
                    provider.bindToLifecycle(
                        this,
                        baseSelector,
                        preview,
                        imageCapture
                    )
                }
            }

            activeCamera?.cameraInfo?.let { boundInfo ->
                currentCapabilities = CameraCapabilitiesInspector.inspect(
                    cameraInfo = boundInfo,
                    selector = baseSelector,
                    extensionsManager = extensionsManager
                )
            }
            applyCurrentProControls()
            syncFlashUiWithHardware()
            observeActiveCameraZoomState()
            rebuildVideoControlsBar()
            updateProControlsVisibilityAndUi()
        } catch (e: Exception) {
            observedZoomLiveData?.removeObserver(zoomStateObserver)
            observedZoomLiveData = null
            binding.llZoomControls.visibility = View.GONE
            Toast.makeText(
                this,
                "Unable to bind camera sensor: ${e.localizedMessage ?: "Error"}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun showFocusRingAt(x: Float, y: Float) {
        val ring = binding.viewFocusRing
        val sizePx = if (ring.width > 0) ring.width else (64 * resources.displayMetrics.density).toInt()
        ring.translationX = (x - sizePx / 2f).coerceIn(0f, (binding.viewFinder.width - sizePx).toFloat().coerceAtLeast(0f))
        ring.translationY = (y - sizePx / 2f).coerceIn(0f, (binding.viewFinder.height - sizePx).toFloat().coerceAtLeast(0f))
        ring.visibility = View.VISIBLE
        ring.scaleX = 1.25f
        ring.scaleY = 1.25f
        ring.alpha = 1f
        ring.animate()
            .scaleX(1.0f)
            .scaleY(1.0f)
            .setDuration(180L)
            .start()
        clockHandler.removeCallbacks(focusRingHideRunnable)
        clockHandler.postDelayed(focusRingHideRunnable, 1600L)
    }

    private fun applyCurrentProControls() {
        CameraCapabilitiesInspector.applyProControlsToCamera(
            camera = activeCamera,
            caps = currentCapabilities,
            state = proState,
            isVideoMode = isVideoMode,
            usingVendorExtension = usingVendorExtension,
            enableStabilization = watermarkConfig.videoStabilizationEnabled
        )
    }

    private fun updateProControlsVisibilityAndUi() {
        val hasAnyProCapability = currentCapabilities.supportsAeCompensation ||
            currentCapabilities.supportsManualSensor ||
            currentCapabilities.supportedWhiteBalanceModes.size > 1 ||
            currentCapabilities.supportsManualFocus ||
            (!isVideoMode && (currentCapabilities.supportsAnyHdr || currentCapabilities.supportsAnyNight))

        binding.btnProControls.visibility = if (hasAnyProCapability) View.VISIBLE else View.GONE
        val hasActiveOverride = !proState.isAllAuto()
        binding.btnProControls.text = if (hasActiveOverride) "PRO •" else "PRO"
        binding.btnProControls.setTextColor(
            ContextCompat.getColor(
                this,
                if (isProPanelExpanded || hasActiveOverride) R.color.gold_on_primary else R.color.gold_bright
            )
        )
        binding.btnProControls.setBackgroundColor(
            ContextCompat.getColor(
                this,
                if (isProPanelExpanded || hasActiveOverride) R.color.gold_primary else R.color.navy_card
            )
        )

        if (!isProPanelExpanded || !hasAnyProCapability) {
            binding.llProControlsPanel.visibility = View.GONE
            return
        }
        binding.llProControlsPanel.visibility = View.VISIBLE
        rebuildProCategoryTabs()
        refreshActiveProControlPanel()
    }

    private fun rebuildProCategoryTabs() {
        val supportedCats = mutableListOf<ProCategory>()
        if (currentCapabilities.supportsAeCompensation) supportedCats.add(ProCategory.EV)
        if (currentCapabilities.supportsManualSensor) {
            supportedCats.add(ProCategory.ISO)
            supportedCats.add(ProCategory.SHUTTER)
        }
        if (currentCapabilities.supportedWhiteBalanceModes.size > 1) supportedCats.add(ProCategory.WB)
        if (currentCapabilities.supportsManualFocus) supportedCats.add(ProCategory.FOCUS)
        if (!isVideoMode && (currentCapabilities.supportsAnyHdr || currentCapabilities.supportsAnyNight)) {
            supportedCats.add(ProCategory.SCENE)
        }

        if (supportedCats.isNotEmpty() && !supportedCats.contains(activeProCategory)) {
            activeProCategory = supportedCats.first()
        }

        binding.llProCategoryTabs.removeAllViews()
        val density = resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val marginPx = (4 * density).toInt()
        val activeColor = ContextCompat.getColor(this, R.color.gold_on_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)

        supportedCats.forEach { cat ->
            val isSelected = cat == activeProCategory
            val tab = TextView(this).apply {
                text = cat.label
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(padH, 0, padH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    marginEnd = marginPx
                }
                if (isSelected) {
                    setBackgroundResource(R.drawable.bg_mode_tab_active)
                    setTextColor(activeColor)
                } else {
                    setBackgroundResource(R.drawable.bg_card_navy)
                    setTextColor(inactiveColor)
                }
                setOnClickListener {
                    activeProCategory = cat
                    rebuildProCategoryTabs()
                    refreshActiveProControlPanel()
                }
            }
            binding.llProCategoryTabs.addView(tab)
        }

        val resetBtn = TextView(this).apply {
            text = "Reset All"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(padH, 0, padH, 0)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.gold_bright))
            setBackgroundResource(R.drawable.bg_card_navy)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            ).apply {
                marginStart = marginPx
            }
            setOnClickListener {
                val neededRebind = usingVendorExtension || proState.sceneMode != CameraSceneMode.AUTO
                proState = ProControlState()
                if (neededRebind) {
                    cameraProvider?.let { bindCameraUseCases(it) }
                } else {
                    applyCurrentProControls()
                    updateProControlsVisibilityAndUi()
                }
            }
        }
        binding.llProCategoryTabs.addView(resetBtn)
    }

    private fun refreshActiveProControlPanel() {
        when (activeProCategory) {
            ProCategory.EV -> {
                binding.llProSliderRow.visibility = View.VISIBLE
                binding.llProChipRow.visibility = View.GONE
                val range = currentCapabilities.aeCompRange
                val slider = binding.sliderProParam
                isUpdatingProSlider = true
                try {
                    val from = range.lower.toFloat()
                    val to = range.upper.toFloat().coerceAtLeast(from + 1f)
                    val cur = proState.exposureCompIndex.toFloat().coerceIn(from, to)
                    slider.value = slider.value.coerceIn(slider.valueFrom, slider.valueTo)
                    if (slider.valueFrom > from) slider.valueFrom = from
                    if (slider.valueTo < to) slider.valueTo = to
                    slider.stepSize = 1.0f
                    slider.value = cur
                    slider.valueFrom = from
                    slider.valueTo = to
                } finally {
                    isUpdatingProSlider = false
                }
                refreshActiveProValueLabel()
            }
            ProCategory.ISO, ProCategory.SHUTTER, ProCategory.FOCUS -> {
                binding.llProSliderRow.visibility = View.VISIBLE
                binding.llProChipRow.visibility = View.GONE
                val frac = when (activeProCategory) {
                    ProCategory.ISO -> {
                        val r = currentCapabilities.isoRange
                        val curIso = proState.manualIso
                        if (r != null && curIso != null) isoToSliderFraction(curIso, r) else 0.5f
                    }
                    ProCategory.SHUTTER -> {
                        val r = currentCapabilities.shutterRangeNs
                        val curShutter = proState.manualShutterNs
                        if (r != null && curShutter != null) shutterNsToSliderFraction(curShutter, r) else 0.5f
                    }
                    ProCategory.FOCUS -> {
                        val maxD = currentCapabilities.minFocusDistanceDiopters.coerceAtLeast(0.1f)
                        val curF = proState.manualFocusDistance
                        if (curF != null) (curF / maxD).coerceIn(0f, 1f) else 0f
                    }
                    else -> 0.5f
                }
                val slider = binding.sliderProParam
                isUpdatingProSlider = true
                try {
                    slider.value = slider.value.coerceIn(slider.valueFrom, slider.valueTo)
                    if (slider.valueFrom > 0f) slider.valueFrom = 0f
                    if (slider.valueTo < 1f) slider.valueTo = 1f
                    slider.stepSize = 0.0f
                    slider.value = frac.coerceIn(0f, 1f)
                    slider.valueFrom = 0f
                    slider.valueTo = 1f
                } finally {
                    isUpdatingProSlider = false
                }
                refreshActiveProValueLabel()
            }
            ProCategory.WB -> {
                binding.llProSliderRow.visibility = View.GONE
                binding.llProChipRow.visibility = View.VISIBLE
                rebuildProOptionChips(
                    options = currentCapabilities.supportedWhiteBalanceModes.map { it.label to (it == proState.whiteBalance) }
                ) { idx ->
                    val chosen = currentCapabilities.supportedWhiteBalanceModes.getOrNull(idx) ?: return@rebuildProOptionChips
                    proState = proState.copy(whiteBalance = chosen)
                    applyCurrentProControls()
                    updateProControlsVisibilityAndUi()
                }
            }
            ProCategory.SCENE -> {
                binding.llProSliderRow.visibility = View.GONE
                binding.llProChipRow.visibility = View.VISIBLE
                val modes = mutableListOf(CameraSceneMode.AUTO)
                if (currentCapabilities.supportsAnyHdr) modes.add(CameraSceneMode.HDR)
                if (currentCapabilities.supportsAnyNight) modes.add(CameraSceneMode.NIGHT)
                rebuildProOptionChips(
                    options = modes.map { it.label to (it == proState.sceneMode) }
                ) { idx ->
                    val chosen = modes.getOrNull(idx) ?: return@rebuildProOptionChips
                    if (chosen == proState.sceneMode) return@rebuildProOptionChips
                    val prev = proState.sceneMode
                    proState = proState.copy(sceneMode = chosen)
                    val extensionChanged = currentCapabilities.supportsHdrExtension ||
                        currentCapabilities.supportsNightExtension ||
                        prev != chosen
                    if (extensionChanged && (chosen != CameraSceneMode.AUTO || usingVendorExtension)) {
                        cameraProvider?.let { bindCameraUseCases(it) }
                    } else {
                        applyCurrentProControls()
                        updateProControlsVisibilityAndUi()
                    }
                }
            }
        }
    }

    private fun refreshActiveProValueLabel() {
        binding.tvProParamValue.text = when (activeProCategory) {
            ProCategory.EV -> {
                val ev = proState.exposureCompIndex * currentCapabilities.aeCompStep
                if (proState.exposureCompIndex == 0) "EV Auto"
                else String.format(Locale.US, "%+.1f EV", ev)
            }
            ProCategory.ISO -> proState.manualIso?.let { "ISO $it" } ?: "Auto"
            ProCategory.SHUTTER -> proState.manualShutterNs?.let {
                CameraCapabilitiesInspector.formatShutterSpeed(it)
            } ?: "Auto"
            ProCategory.FOCUS -> proState.manualFocusDistance?.let {
                String.format(Locale.US, "%.1f D", it)
            } ?: "AF"
            else -> "Auto"
        }
    }

    private fun rebuildProOptionChips(options: List<Pair<String, Boolean>>, onSelect: (Int) -> Unit) {
        binding.llProOptionChips.removeAllViews()
        val density = resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val marginPx = (5 * density).toInt()
        val activeColor = ContextCompat.getColor(this, R.color.gold_on_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)

        options.forEachIndexed { idx, (label, isSelected) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(padH, 0, padH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    marginEnd = marginPx
                }
                if (isSelected) {
                    setBackgroundResource(R.drawable.bg_mode_tab_active)
                    setTextColor(activeColor)
                } else {
                    setBackgroundResource(R.drawable.bg_card_navy)
                    setTextColor(inactiveColor)
                }
                setOnClickListener { onSelect(idx) }
            }
            binding.llProOptionChips.addView(chip)
        }
    }

    private fun rebuildVideoControlsBar() {
        if (!isVideoMode) {
            binding.llVideoControlsBar.visibility = View.GONE
            return
        }
        binding.llVideoControlsBar.visibility = View.VISIBLE
        val caps = currentCapabilities
        val activeColor = ContextCompat.getColor(this, R.color.gold_on_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        val density = resources.displayMetrics.density
        val padH = (8 * density).toInt()

        // 1. Resolution Chips (only hardware-supported resolutions: 4K / 1080p / 720p)
        binding.llVideoResChips.removeAllViews()
        val activeQuality = caps.resolveVideoQuality(watermarkConfig.videoResolutionPref)
        val resOptions = mutableListOf<Pair<VideoResolutionPref, String>>()
        if (caps.isQualitySupported(Quality.UHD)) resOptions.add(VideoResolutionPref.UHD_4K to "4K")
        if (caps.isQualitySupported(Quality.FHD)) resOptions.add(VideoResolutionPref.FHD_1080 to "1080p")
        if (caps.isQualitySupported(Quality.HD)) resOptions.add(VideoResolutionPref.HD_720 to "720p")
        if (resOptions.isEmpty()) resOptions.add(VideoResolutionPref.FHD_1080 to "1080p")

        resOptions.forEach { (pref, label) ->
            val matches = when (pref) {
                VideoResolutionPref.UHD_4K -> activeQuality == Quality.UHD
                VideoResolutionPref.FHD_1080 -> activeQuality == Quality.FHD
                VideoResolutionPref.HD_720 -> activeQuality == Quality.HD
                VideoResolutionPref.AUTO_MAX -> false
            }
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(padH, 0, padH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
                if (matches) {
                    setBackgroundResource(R.drawable.bg_mode_tab_active)
                    setTextColor(activeColor)
                } else {
                    background = null
                    setTextColor(inactiveColor)
                }
                setOnClickListener {
                    if (isRecordingVideo || isProcessingVideo) return@setOnClickListener
                    watermarkConfig = watermarkConfig.copy(videoResolutionPref = pref)
                    prefs.saveConfig(watermarkConfig)
                    cameraProvider?.let { bindCameraUseCases(it) }
                }
            }
            binding.llVideoResChips.addView(chip)
        }

        // 2. FPS Chips (30 FPS always; 60 FPS only when active resolution supports 60 FPS)
        binding.llVideoFpsChips.removeAllViews()
        val supports60 = caps.is60FpsSupported(activeQuality)
        val effectiveFps = caps.resolveVideoFps(activeQuality, watermarkConfig.videoTargetFps)
        val fpsList = if (supports60) listOf(30, 60) else listOf(30)
        fpsList.forEach { fps ->
            val selected = effectiveFps == fps
            val chip = TextView(this).apply {
                text = "${fps}fps"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(padH, 0, padH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
                if (selected) {
                    setBackgroundResource(R.drawable.bg_mode_tab_active)
                    setTextColor(activeColor)
                } else {
                    background = null
                    setTextColor(inactiveColor)
                }
                setOnClickListener {
                    if (isRecordingVideo || isProcessingVideo || effectiveFps == fps) return@setOnClickListener
                    watermarkConfig = watermarkConfig.copy(videoTargetFps = fps)
                    prefs.saveConfig(watermarkConfig)
                    cameraProvider?.let { bindCameraUseCases(it) }
                }
            }
            binding.llVideoFpsChips.addView(chip)
        }

        // 3. Video Quality Tier Chips (Std / High / Max)
        binding.llVideoQualityChips.removeAllViews()
        val tiers = listOf(
            VideoQualityTier.STANDARD to "Std",
            VideoQualityTier.HIGH to "High",
            VideoQualityTier.MAXIMUM to "Max"
        )
        tiers.forEach { (tier, label) ->
            val selected = watermarkConfig.videoQualityTier == tier
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(padH, 0, padH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
                if (selected) {
                    setBackgroundResource(R.drawable.bg_mode_tab_active)
                    setTextColor(activeColor)
                } else {
                    background = null
                    setTextColor(inactiveColor)
                }
                setOnClickListener {
                    if (isRecordingVideo || isProcessingVideo || watermarkConfig.videoQualityTier == tier) {
                        return@setOnClickListener
                    }
                    watermarkConfig = watermarkConfig.copy(videoQualityTier = tier)
                    prefs.saveConfig(watermarkConfig)
                    cameraProvider?.let { bindCameraUseCases(it) }
                }
            }
            binding.llVideoQualityChips.addView(chip)
        }

        // 4. Video Stabilization Toggle (only shown if EIS/OIS supported)
        if (caps.supportsAnyStabilization) {
            binding.tvVideoStabToggle.visibility = View.VISIBLE
            val on = watermarkConfig.videoStabilizationEnabled
            val stabType = if (caps.supportsOis && caps.supportsEis) "OIS+EIS" else if (caps.supportsOis) "OIS" else "EIS"
            binding.tvVideoStabToggle.text = if (on) "$stabType ON" else "$stabType OFF"
            binding.tvVideoStabToggle.setTextColor(
                ContextCompat.getColor(this, if (on) R.color.gold_on_primary else R.color.text_secondary)
            )
            binding.tvVideoStabToggle.setBackgroundResource(
                if (on) R.drawable.bg_mode_tab_active else R.drawable.bg_card_navy
            )
        } else {
            binding.tvVideoStabToggle.visibility = View.GONE
        }
    }

    private fun sliderFractionToIso(fraction: Float, range: Range<Int>): Int {
        val lo = range.lower.coerceAtLeast(25).toDouble()
        val hi = range.upper.coerceAtLeast(range.lower + 1).toDouble()
        return exp(ln(lo) + fraction.coerceIn(0f, 1f) * (ln(hi) - ln(lo))).roundToInt()
            .coerceIn(range.lower, range.upper)
    }

    private fun isoToSliderFraction(iso: Int, range: Range<Int>): Float {
        val lo = range.lower.coerceAtLeast(25).toDouble()
        val hi = range.upper.coerceAtLeast(range.lower + 1).toDouble()
        val clamped = iso.toDouble().coerceIn(lo, hi)
        return ((ln(clamped) - ln(lo)) / (ln(hi) - ln(lo))).toFloat().coerceIn(0f, 1f)
    }

    private fun sliderFractionToShutterNs(fraction: Float, range: Range<Long>): Long {
        val lo = range.lower.coerceAtLeast(10_000L).toDouble()
        val hi = minOf(range.upper, 500_000_000L).coerceAtLeast(range.lower + 1L).toDouble()
        return exp(ln(lo) + fraction.coerceIn(0f, 1f) * (ln(hi) - ln(lo))).toLong()
            .coerceIn(range.lower, range.upper)
    }

    private fun shutterNsToSliderFraction(ns: Long, range: Range<Long>): Float {
        val lo = range.lower.coerceAtLeast(10_000L).toDouble()
        val hi = minOf(range.upper, 500_000_000L).coerceAtLeast(range.lower + 1L).toDouble()
        val clamped = ns.toDouble().coerceIn(lo, hi)
        return ((ln(clamped) - ln(lo)) / (ln(hi) - ln(lo))).toFloat().coerceIn(0f, 1f)
    }

    private fun setupZoomControls() {
        binding.btnZoomOut.setOnClickListener {
            if (maxZoomRatio <= minZoomRatio + 0.05f) return@setOnClickListener
            val nextZoom = when {
                currentZoomRatio > 3.05f -> currentZoomRatio - 1.0f
                currentZoomRatio > 1.05f -> maxOf(1.0f, currentZoomRatio - 0.5f)
                else -> currentZoomRatio - 0.1f
            }.coerceIn(minZoomRatio, maxZoomRatio)
            applyCameraZoomRatio(nextZoom)
        }

        binding.btnZoomIn.setOnClickListener {
            if (maxZoomRatio <= minZoomRatio + 0.05f) return@setOnClickListener
            val nextZoom = when {
                currentZoomRatio < 0.95f -> minOf(1.0f, currentZoomRatio + 0.1f)
                currentZoomRatio < 2.95f -> currentZoomRatio + 0.5f
                else -> currentZoomRatio + 1.0f
            }.coerceIn(minZoomRatio, maxZoomRatio)
            applyCameraZoomRatio(nextZoom)
        }

        binding.btnZoomReset.setOnClickListener {
            if (maxZoomRatio <= minZoomRatio + 0.05f) return@setOnClickListener
            val defaultZoom = 1.0f.coerceIn(minZoomRatio, maxZoomRatio)
            applyCameraZoomRatio(defaultZoom)
        }

        binding.sliderZoom.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                isDraggingZoomSlider = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                isDraggingZoomSlider = false
            }
        })

        binding.sliderZoom.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !isUpdatingZoomUiFromCamera) {
                applyCameraZoomRatio(value, fromSlider = true)
            }
        }
    }

    private fun observeActiveCameraZoomState() {
        observedZoomLiveData?.removeObserver(zoomStateObserver)
        val zoomLiveData = activeCamera?.cameraInfo?.zoomState
        observedZoomLiveData = zoomLiveData
        if (zoomLiveData == null) {
            binding.llZoomControls.visibility = View.GONE
            return
        }
        zoomLiveData.observe(this, zoomStateObserver)
    }

    private fun onCameraZoomStateChanged(state: ZoomState) {
        val rawMin = if (state.minZoomRatio.isFinite() && state.minZoomRatio > 0f) state.minZoomRatio else 1.0f
        val rawMax = if (state.maxZoomRatio.isFinite() && state.maxZoomRatio >= rawMin) state.maxZoomRatio else rawMin
        minZoomRatio = rawMin
        maxZoomRatio = rawMax

        if (maxZoomRatio <= minZoomRatio + 0.05f) {
            currentZoomRatio = minZoomRatio
            binding.llZoomControls.visibility = View.GONE
            return
        }

        binding.llZoomControls.visibility = View.VISIBLE
        val clampedZoom = (if (state.zoomRatio.isFinite()) state.zoomRatio else 1.0f)
            .coerceIn(minZoomRatio, maxZoomRatio)
        currentZoomRatio = clampedZoom

        val presets = computeSupportedZoomPresets(minZoomRatio, maxZoomRatio)
        if (presets != supportedZoomPresets) {
            rebuildZoomPresetButtons(presets)
        }
        updateZoomUiVisuals(clampedZoom, updateSlider = !isDraggingZoomSlider)
    }

    private fun computeSupportedZoomPresets(minZoom: Float, maxZoom: Float): List<Float> {
        val candidates = mutableListOf<Float>()
        if (minZoom < 0.92f) {
            if (minZoom <= 0.52f) {
                candidates.add(0.5f)
            } else {
                val roundedMin = kotlin.math.round(minZoom * 10f) / 10f
                if (roundedMin < 0.95f) {
                    candidates.add(roundedMin)
                }
            }
        }
        listOf(1.0f, 2.0f, 5.0f).forEach { level ->
            if (level >= minZoom - 0.02f && level <= maxZoom + 0.02f) {
                candidates.add(level)
            }
        }
        if (maxZoom in 2.95f..4.90f && candidates.none { kotlin.math.abs(it - 3.0f) < 0.1f }) {
            candidates.add(3.0f)
        }
        if (candidates.isEmpty()) {
            candidates.add(1.0f.coerceIn(minZoom, maxZoom))
        }
        return candidates
            .distinctBy { kotlin.math.round(it * 10f).toInt() }
            .sorted()
    }

    private fun rebuildZoomPresetButtons(presets: List<Float>) {
        supportedZoomPresets = presets
        zoomPresetViews.clear()
        binding.llZoomPresets.removeAllViews()

        val density = resources.displayMetrics.density
        val marginPx = (3 * density).toInt()
        val padH = (9 * density).toInt()

        presets.forEach { preset ->
            val label = if (kotlin.math.abs(preset - preset.toInt()) < 0.05f) {
                "${preset.toInt()}x"
            } else {
                String.format(Locale.US, "%.1fx", preset)
            }
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(padH, 0, padH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    marginStart = marginPx
                    marginEnd = marginPx
                }
                setOnClickListener {
                    val target = preset.coerceIn(minZoomRatio, maxZoomRatio)
                    applyCameraZoomRatio(target)
                }
            }
            binding.llZoomPresets.addView(chip)
            zoomPresetViews.add(preset to chip)
        }
    }

    private fun applyCameraZoomRatio(targetRatio: Float, fromSlider: Boolean = false) {
        val camera = activeCamera ?: return
        if (maxZoomRatio <= minZoomRatio + 0.05f) return
        val clamped = targetRatio.coerceIn(minZoomRatio, maxZoomRatio)
        currentZoomRatio = clamped
        updateZoomUiVisuals(clamped, updateSlider = !fromSlider)
        try {
            camera.cameraControl.setZoomRatio(clamped)
        } catch (_: Exception) {
            // Keep preview/capture/recording resilient if sensor rejects a transient zoom request
        }
    }

    private fun updateZoomUiVisuals(zoomRatio: Float, updateSlider: Boolean) {
        binding.tvZoomLevel.text = String.format(Locale.US, "%.1fx", zoomRatio)

        val defaultZoom = 1.0f.coerceIn(minZoomRatio, maxZoomRatio)
        val isAtDefault = kotlin.math.abs(zoomRatio - defaultZoom) <= 0.03f
        binding.btnZoomReset.alpha = if (isAtDefault) 0.55f else 1.0f
        binding.btnZoomOut.alpha = if (zoomRatio <= minZoomRatio + 0.02f) 0.45f else 1.0f
        binding.btnZoomIn.alpha = if (zoomRatio >= maxZoomRatio - 0.02f) 0.45f else 1.0f

        val closest = zoomPresetViews.minByOrNull { kotlin.math.abs(it.first - zoomRatio) }
        val activeColor = ContextCompat.getColor(this, R.color.gold_on_primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        zoomPresetViews.forEach { (preset, view) ->
            val isSelected = closest != null &&
                kotlin.math.abs(closest.first - preset) < 0.01f &&
                kotlin.math.abs(preset - zoomRatio) <= 0.12f
            if (isSelected) {
                view.setBackgroundResource(R.drawable.bg_mode_tab_active)
                view.setTextColor(activeColor)
            } else {
                view.background = null
                view.setTextColor(inactiveColor)
            }
        }

        if (updateSlider && maxZoomRatio > minZoomRatio + 0.05f) {
            isUpdatingZoomUiFromCamera = true
            try {
                val slider = binding.sliderZoom
                val safeFrom = minZoomRatio
                val safeTo = maxZoomRatio
                val safeVal = zoomRatio.coerceIn(safeFrom, safeTo)
                // Keep Material Slider invariants (valueFrom < valueTo, value in range) valid at every step
                slider.value = slider.value.coerceIn(slider.valueFrom, slider.valueTo)
                if (slider.valueFrom > safeFrom) slider.valueFrom = safeFrom
                if (slider.valueTo < safeTo) slider.valueTo = safeTo
                slider.value = safeVal
                slider.valueFrom = safeFrom
                slider.valueTo = safeTo
            } catch (_: Exception) {
                // Guard against transient Material Slider state rounding issues
            } finally {
                isUpdatingZoomUiFromCamera = false
            }
        }
    }

    private fun switchFrontRearCamera() {
        if (isRecordingVideo) return
        val provider = cameraProvider ?: return
        val nextFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        val testSelector = CameraSelector.Builder().requireLensFacing(nextFacing).build()
        if (runCatching { provider.hasCamera(testSelector) }.getOrDefault(false)) {
            lensFacing = nextFacing
            isTorchEnabled = false
            bindCameraUseCases(provider)
        } else {
            Toast.makeText(this, "Requested camera lens not available on this device", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleVideoTorch() {
        val hasFlash = activeCamera?.cameraInfo?.hasFlashUnit() == true
        if (!hasFlash) {
            isTorchEnabled = false
            syncFlashUiWithHardware()
            Toast.makeText(this, "Torch not supported on active camera lens", Toast.LENGTH_SHORT).show()
            return
        }
        isTorchEnabled = !isTorchEnabled
        activeCamera?.cameraControl?.enableTorch(isTorchEnabled)
        syncFlashUiWithHardware()
    }

    private fun cycleFlashMode() {
        val hasFlash = activeCamera?.cameraInfo?.hasFlashUnit() == true
        if (!hasFlash) {
            flashMode = ImageCapture.FLASH_MODE_OFF
            syncFlashUiWithHardware()
            Toast.makeText(this, "Flash not supported on active camera lens", Toast.LENGTH_SHORT).show()
            return
        }

        flashMode = when (flashMode) {
            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
            ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_OFF
            else -> ImageCapture.FLASH_MODE_AUTO
        }
        imageCapture?.flashMode = flashMode
        syncFlashUiWithHardware()
    }

    private fun syncFlashUiWithHardware() {
        val hasFlash = activeCamera?.cameraInfo?.hasFlashUnit() == true
        if (!hasFlash) {
            binding.btnFlash.text = "OFF"
            binding.btnFlash.setIconResource(R.drawable.ic_flash_off)
            binding.btnFlash.alpha = 0.6f
            return
        }
        binding.btnFlash.alpha = 1.0f
        if (isVideoMode) {
            if (isTorchEnabled) {
                binding.btnFlash.text = "ON"
                binding.btnFlash.setIconResource(R.drawable.ic_flash_on)
            } else {
                binding.btnFlash.text = "OFF"
                binding.btnFlash.setIconResource(R.drawable.ic_flash_off)
            }
            return
        }
        when (flashMode) {
            ImageCapture.FLASH_MODE_ON -> {
                binding.btnFlash.text = "ON"
                binding.btnFlash.setIconResource(R.drawable.ic_flash_on)
            }
            ImageCapture.FLASH_MODE_OFF -> {
                binding.btnFlash.text = "OFF"
                binding.btnFlash.setIconResource(R.drawable.ic_flash_off)
            }
            else -> {
                binding.btnFlash.text = "AUTO"
                binding.btnFlash.setIconResource(R.drawable.ic_flash_auto)
            }
        }
    }

    private fun captureAndOpenPostCaptureEditor() {
        val capture = imageCapture ?: run {
            Toast.makeText(this, "Camera is not ready yet", Toast.LENGTH_SHORT).show()
            return
        }
        if (isCapturingPhoto) return
        isCapturingPhoto = true
        binding.btnCapture.isEnabled = false

        binding.shutterFlashOverlay.alpha = 0.85f
        binding.shutterFlashOverlay.animate()
            .alpha(0f)
            .setDuration(180L)
            .start()

        val captureMomentMillis = PhotoMetadataEngine.normalizeToSecondMillis(System.currentTimeMillis())
        val capturedConfig = effectiveConfigForRole(watermarkConfig.copy())
        val capturedGps = gpsSnapshot.copy()
        val capturedWeather = if (capturedConfig.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM) {
            latestWeatherSnapshot?.takeIf { it.hasData }
        } else {
            null
        }
        val isFront = lensFacing == CameraSelector.LENS_FACING_FRONT

        val rawTempFile = File(cacheDir, "raw_capture_$captureMomentMillis.jpg")
        val captureMetadata = ImageCapture.Metadata().apply {
            if (capturedGps.hasFix) {
                location = Location("gps").apply {
                    latitude = capturedGps.latitude
                    longitude = capturedGps.longitude
                    if (capturedGps.hasAltitude) {
                        altitude = capturedGps.altitudeMeters
                    }
                    time = captureMomentMillis
                }
            }
        }
        val outputOptions = ImageCapture.OutputFileOptions.Builder(rawTempFile)
            .setMetadata(captureMetadata)
            .build()

        capture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        var editorRawFile: File? = null
                        var directSavedUri: Uri? = null
                        try {
                            if (capturedConfig.saveOriginalPhoto) {
                                PhotoStorageManager.saveOriginalCapturedPhoto(
                                    context = this@MainActivity,
                                    rawJpegFile = rawTempFile,
                                    captureMillis = captureMomentMillis
                                )
                            }

                            if (capturedConfig.openEditorAfterCapture) {
                                // Pass the untouched raw sensor JPEG directly to avoid double JPEG compression
                                editorRawFile = rawTempFile
                            } else {
                                val rawSourceExif = PhotoStorageManager.readSourcePhotoExif(
                                    context = this@MainActivity,
                                    uri = Uri.fromFile(rawTempFile),
                                    filePath = rawTempFile.absolutePath
                                )
                                val oriented = PhotoStorageManager.decodeAndOrientTempCapture(
                                    tempFile = rawTempFile,
                                    isFrontCamera = isFront,
                                    preset = capturedConfig.resolutionPreset
                                )
                                if (oriented != null) {
                                    directSavedUri = PhotoStorageManager.processAndSaveWatermarkedPhoto(
                                        context = this@MainActivity,
                                        sourceBitmap = oriented,
                                        config = capturedConfig,
                                        gps = capturedGps,
                                        captureDeviceMillis = captureMomentMillis,
                                        originalSourceExif = rawSourceExif,
                                        weatherSnapshot = capturedWeather,
                                        rawOriginalFile = rawTempFile,
                                        isFrontCamera = isFront
                                    )
                                    oriented.recycle()
                                }
                            }
                        } finally {
                            if (editorRawFile == null && rawTempFile.exists()) {
                                rawTempFile.delete()
                            }
                        }

                        withContext(Dispatchers.Main) {
                            isCapturingPhoto = false
                            binding.btnCapture.isEnabled = true

                            if (capturedConfig.openEditorAfterCapture && editorRawFile != null && editorRawFile.exists()) {
                                val editIntent = Intent(this@MainActivity, PostCaptureEditActivity::class.java).apply {
                                    putExtra("temp_photo_path", editorRawFile.absolutePath)
                                    putExtra("is_raw_camera_file", true)
                                    putExtra("is_front_camera", isFront)
                                    putExtra("capture_millis", captureMomentMillis)
                                    putExtra("gps_has_fix", capturedGps.hasFix)
                                    putExtra("gps_lat", capturedGps.latitude)
                                    putExtra("gps_lon", capturedGps.longitude)
                                    putExtra("gps_has_alt", capturedGps.hasAltitude)
                                    putExtra("gps_alt", capturedGps.altitudeMeters)
                                    putExtra("gps_is_msl", capturedGps.isMslAltitude)
                                    putExtra("gps_acc", capturedGps.accuracyMeters)
                                    putExtra("gps_time", capturedGps.gpsTimestampMillis)
                                    putExtra("gps_city", capturedGps.city)
                                    putExtra("gps_district", capturedGps.district)
                                    putExtra("gps_province", capturedGps.province)
                                    putExtra("gps_country", capturedGps.country)
                                    putExtra("gps_street", capturedGps.streetAddress)
                                    putExtra("gps_offline", capturedGps.isOfflineAddress)
                                    if (capturedWeather != null && capturedWeather.hasData) {
                                        putExtra("weather_json", OpenMeteoWeatherProvider.weatherToJson(capturedWeather).toString())
                                    }
                                }
                                postCaptureEditLauncher.launch(editIntent)
                            } else if (!capturedConfig.openEditorAfterCapture && directSavedUri != null) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Saved GPS photo to ${PhotoStorageManager.RELATIVE_PICTURES_PATH}",
                                    Toast.LENGTH_SHORT
                                ).show()
                                refreshGalleryBadge()
                            } else {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Failed to process captured image",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    if (rawTempFile.exists()) rawTempFile.delete()
                    isCapturingPhoto = false
                    binding.btnCapture.isEnabled = true
                    Toast.makeText(
                        this@MainActivity,
                        "Capture error: ${exception.localizedMessage ?: "Camera failure"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        )
    }

    @SuppressLint("MissingPermission")
    private fun toggleVideoRecording() {
        if (isProcessingVideo) return
        val currentRecording = activeRecording
        if (isRecordingVideo && currentRecording != null) {
            binding.btnCapture.isEnabled = false
            currentRecording.stop()
            return
        }

        val capture = videoCapture ?: run {
            Toast.makeText(this, "Video camera is not ready yet", Toast.LENGTH_SHORT).show()
            return
        }

        val captureMomentMillis = System.currentTimeMillis()
        val capturedConfig = effectiveConfigForRole(watermarkConfig.copy())
        val capturedGps = gpsSnapshot.copy()
        val capturedWeather = if (capturedConfig.watermarkStyle == WatermarkStyle.GPS_CAM_PREMIUM) {
            latestWeatherSnapshot?.takeIf { it.hasData }
        } else {
            null
        }
        val rawTempVid = File(cacheDir, "raw_video_$captureMomentMillis.mp4")

        val outputOptions = FileOutputOptions.Builder(rawTempVid).build()
        var pending = capture.output.prepareRecording(this, outputOptions)
        if (hasAudioPermission()) {
            pending = pending.withAudioEnabled()
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    isRecordingVideo = true
                    recordingStartElapsedMs = SystemClock.elapsedRealtime()
                    recordedVideoGpsTimeline.clear()
                    val seedGps = gpsSnapshot.copy()
                    activeVideoCaptureGpsSeed = seedGps
                    if (seedGps.hasFix) {
                        recordedVideoGpsTimeline.add(VideoGpsKeyframe(offsetMs = 0L, gps = seedGps))
                    }
                    binding.tvRecTimer.text = "00:00"
                    binding.llRecTimer.visibility = View.VISIBLE
                    binding.tvModePhoto.isEnabled = false
                    binding.tvModeVideo.isEnabled = false
                    binding.btnSwitchCamera.isEnabled = false
                    binding.btnGallery.isEnabled = false
                    binding.btnCapture.isEnabled = true
                    updateModeToggleUi()
                    clockHandler.post(recTimerRunnable)
                }

                is VideoRecordEvent.Finalize -> {
                    isRecordingVideo = false
                    activeRecording = null
                    clockHandler.removeCallbacks(recTimerRunnable)
                    binding.llRecTimer.visibility = View.GONE
                    binding.tvModePhoto.isEnabled = true
                    binding.tvModeVideo.isEnabled = true
                    binding.btnSwitchCamera.isEnabled = true
                    binding.btnGallery.isEnabled = true
                    binding.btnCapture.isEnabled = true
                    updateModeToggleUi()

                    val timelineSnapshot = recordedVideoGpsTimeline.toList()
                    val startGps = timelineSnapshot.firstOrNull()?.gps ?: activeVideoCaptureGpsSeed ?: capturedGps
                    recordedVideoGpsTimeline.clear()
                    activeVideoCaptureGpsSeed = null

                    val usableFile = rawTempVid.exists() && rawTempVid.length() > 1024L
                    if (event.hasError() && !usableFile) {
                        runCatching { if (rawTempVid.exists()) rawTempVid.delete() }
                        Toast.makeText(
                            this,
                            "Video recording error (${event.error})",
                            Toast.LENGTH_LONG
                        ).show()
                        return@start
                    }

                    if (capturedConfig.openEditorAfterCapture && AuthManager.isAdmin(this)) {
                        val editIntent = Intent(this@MainActivity, PostCaptureEditActivity::class.java).apply {
                            putExtra("temp_video_path", rawTempVid.absolutePath)
                            putExtra("capture_millis", captureMomentMillis)
                            putExtra("gps_has_fix", startGps.hasFix)
                            putExtra("gps_lat", startGps.latitude)
                            putExtra("gps_lon", startGps.longitude)
                            putExtra("gps_has_alt", startGps.hasAltitude)
                            putExtra("gps_alt", startGps.altitudeMeters)
                            putExtra("gps_is_msl", startGps.isMslAltitude)
                            putExtra("gps_acc", startGps.accuracyMeters)
                            putExtra("gps_time", startGps.gpsTimestampMillis)
                            putExtra("gps_city", startGps.city)
                            putExtra("gps_district", startGps.district)
                            putExtra("gps_province", startGps.province)
                            putExtra("gps_country", startGps.country)
                            putExtra("gps_street", startGps.streetAddress)
                            putExtra("gps_offline", startGps.isOfflineAddress)
                            putExtra("gps_timeline_json", PhotoStorageManager.gpsTimelineToJsonString(timelineSnapshot))
                            if (capturedWeather != null && capturedWeather.hasData) {
                                putExtra("weather_json", OpenMeteoWeatherProvider.weatherToJson(capturedWeather).toString())
                            }
                        }
                        postCaptureEditLauncher.launch(editIntent)
                    } else {
                        isProcessingVideo = true
                        binding.btnCapture.isEnabled = false
                        binding.tvVideoProcessingStatus.text = "Applying GPS watermark to video..."
                        binding.llVideoProcessing.visibility = View.VISIBLE

                        lifecycleScope.launch(Dispatchers.IO) {
                            val savedPair = try {
                                PhotoStorageManager.processAndSaveWatermarkedVideo(
                                    context = this@MainActivity,
                                    sourceFile = rawTempVid,
                                    config = capturedConfig,
                                    gps = startGps,
                                    gpsTimeline = timelineSnapshot,
                                    captureDeviceMillis = captureMomentMillis,
                                    replaceExistingWatermark = false,
                                    weatherSnapshot = capturedWeather
                                ) { progress ->
                                    val pct = (progress * 100f).toInt().coerceIn(0, 100)
                                    runOnUiThread {
                                        binding.tvVideoProcessingStatus.text = "Rendering GPS watermark ($pct%)..."
                                    }
                                }
                            } finally {
                                runCatching { if (rawTempVid.exists()) rawTempVid.delete() }
                            }

                            withContext(Dispatchers.Main) {
                                isProcessingVideo = false
                                binding.btnCapture.isEnabled = true
                                binding.llVideoProcessing.visibility = View.GONE
                                if (savedPair != null) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Saved GPS video to ${PhotoStorageManager.RELATIVE_MOVIES_PATH}",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    refreshGalleryBadge()
                                } else {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Failed to process recorded video",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun appendRecordingGpsKeyframe(offsetMs: Long, snap: GpsSnapshot) {
        val last = recordedVideoGpsTimeline.lastOrNull()
        if (last != null && kotlin.math.abs(offsetMs - last.offsetMs) < 350L) {
            recordedVideoGpsTimeline[recordedVideoGpsTimeline.lastIndex] =
                VideoGpsKeyframe(offsetMs = last.offsetMs, gps = snap)
        } else {
            recordedVideoGpsTimeline.add(VideoGpsKeyframe(offsetMs = offsetMs, gps = snap))
        }
    }

    private fun refreshGalleryBadge() {
        lifecycleScope.launch(Dispatchers.IO) {
            val savedList = PhotoStorageManager.listSavedPhotos(this@MainActivity)
            val latest = savedList.firstOrNull()
            val thumb = latest?.let {
                PhotoStorageManager.loadMediaThumbnail(
                    context = this@MainActivity,
                    uri = it.uri,
                    isVideo = it.isVideo,
                    filePath = it.filePath
                )
            }
            withContext(Dispatchers.Main) {
                binding.tvPhotoCount.text = savedList.size.toString()
                if (thumb != null) {
                    binding.ivGalleryThumb.setImageBitmap(thumb)
                } else if (latest != null && !latest.isVideo) {
                    binding.ivGalleryThumb.setImageURI(latest.uri)
                } else {
                    binding.ivGalleryThumb.setImageDrawable(null)
                }
            }
        }
    }
}
