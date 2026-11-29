package com.shamail.gpscam.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.UseCase
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import com.shamail.gpscam.data.VideoQualityTier
import com.shamail.gpscam.data.VideoResolutionPref
import kotlin.math.min
import kotlin.math.roundToInt

enum class WhiteBalanceOption(val label: String, val camera2Mode: Int) {
    AUTO("Auto", CaptureRequest.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("Daylight", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("Cloudy", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    INCANDESCENT("Tungsten", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("Fluorescent", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT)
}

enum class CameraSceneMode(val label: String) {
    AUTO("Auto"),
    HDR("HDR"),
    NIGHT("Night")
}

data class ProControlState(
    val exposureCompIndex: Int = 0,
    val manualIso: Int? = null,
    val manualShutterNs: Long? = null,
    val whiteBalance: WhiteBalanceOption = WhiteBalanceOption.AUTO,
    val manualFocusDistance: Float? = null,
    val sceneMode: CameraSceneMode = CameraSceneMode.AUTO
) {
    fun isAllAuto(): Boolean {
        return exposureCompIndex == 0 &&
            manualIso == null &&
            manualShutterNs == null &&
            whiteBalance == WhiteBalanceOption.AUTO &&
            manualFocusDistance == null &&
            sceneMode == CameraSceneMode.AUTO
    }
}

data class CameraHardwareCapabilities(
    val maxPhotoSize: Size? = null,
    val supportedJpegSizes: List<Size> = emptyList(),
    val supportedVideoQualities: List<Quality> = emptyList(),
    val fps60Qualities: Set<Quality> = emptySet(),
    val supportsAeCompensation: Boolean = false,
    val aeCompRange: Range<Int> = Range(0, 0),
    val aeCompStep: Float = 0f,
    val supportsManualSensor: Boolean = false,
    val isoRange: Range<Int>? = null,
    val shutterRangeNs: Range<Long>? = null,
    val supportedWhiteBalanceModes: List<WhiteBalanceOption> = listOf(WhiteBalanceOption.AUTO),
    val supportsManualFocus: Boolean = false,
    val minFocusDistanceDiopters: Float = 0f,
    val supportedAfModes: Set<Int> = emptySet(),
    val supportedAeModes: Set<Int> = emptySet(),
    val supportsHdrExtension: Boolean = false,
    val supportsHdrSceneMode: Boolean = false,
    val supportsNightExtension: Boolean = false,
    val supportsNightSceneMode: Boolean = false,
    val supportsEis: Boolean = false,
    val supportsOis: Boolean = false
) {
    val supportsAnyHdr: Boolean get() = supportsHdrExtension || supportsHdrSceneMode
    val supportsAnyNight: Boolean get() = supportsNightExtension || supportsNightSceneMode
    val supportsAnyStabilization: Boolean get() = supportsEis || supportsOis

    fun isQualitySupported(quality: Quality): Boolean = supportedVideoQualities.contains(quality)

    fun is60FpsSupported(quality: Quality): Boolean = fps60Qualities.contains(quality)

    fun resolveVideoQuality(pref: VideoResolutionPref): Quality {
        val preferredOrder = when (pref) {
            VideoResolutionPref.AUTO_MAX -> listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
            VideoResolutionPref.UHD_4K -> listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
            VideoResolutionPref.FHD_1080 -> listOf(Quality.FHD, Quality.HD, Quality.SD, Quality.UHD)
            VideoResolutionPref.HD_720 -> listOf(Quality.HD, Quality.FHD, Quality.SD, Quality.UHD)
        }
        return preferredOrder.firstOrNull { supportedVideoQualities.contains(it) } ?: Quality.FHD
    }

    fun resolveVideoFps(quality: Quality, requestedFps: Int): Int {
        return if (requestedFps >= 60 && fps60Qualities.contains(quality)) 60 else 30
    }
}

object CameraCapabilitiesInspector {

    @OptIn(ExperimentalCamera2Interop::class)
    fun inspect(
        cameraInfo: CameraInfo,
        selector: CameraSelector,
        extensionsManager: ExtensionsManager?
    ): CameraHardwareCapabilities {
        val cam2Info = runCatching { Camera2CameraInfo.from(cameraInfo) }.getOrNull()

        val streamMap = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        }.getOrNull()

        val jpegSizes = runCatching {
            streamMap?.getOutputSizes(ImageFormat.JPEG)
                ?.sortedByDescending { it.width.toLong() * it.height.toLong() }
                ?: emptyList()
        }.getOrDefault(emptyList())

        val supportedQualities = runCatching {
            val videoCaps = Recorder.getVideoCapabilities(cameraInfo)
            val sdrList = videoCaps.getSupportedQualities(DynamicRange.SDR)
            if (sdrList.isNotEmpty()) sdrList else QualitySelector.getSupportedQualities(cameraInfo)
        }.getOrElse {
            runCatching { QualitySelector.getSupportedQualities(cameraInfo) }.getOrDefault(emptyList())
        }

        val aeFpsRanges = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList()
                ?: emptyList()
        }.getOrDefault(emptyList())
        val has60FpsAeRange = aeFpsRanges.any { it.upper >= 60 }

        val fps60Qualities = mutableSetOf<Quality>()
        if (has60FpsAeRange && streamMap != null) {
            supportedQualities.forEach { q ->
                val expectedSize = qualityNominalSize(q)
                val recorderSizes = runCatching {
                    streamMap.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
                }.getOrDefault(emptyList())
                val matchedSize = recorderSizes.firstOrNull {
                    it.width == expectedSize.width && it.height == expectedSize.height
                } ?: recorderSizes.firstOrNull {
                    min(it.width, it.height) == min(expectedSize.width, expectedSize.height)
                }
                if (matchedSize != null) {
                    val minDurNs = runCatching {
                        streamMap.getOutputMinFrameDuration(MediaRecorder::class.java, matchedSize)
                    }.getOrDefault(0L)
                    if (minDurNs <= 0L || minDurNs <= 17_250_000L) {
                        fps60Qualities.add(q)
                    }
                }
            }
        }

        val expState = cameraInfo.exposureState
        val supportsAeComp = expState.isExposureCompensationSupported &&
            expState.exposureCompensationRange.upper > expState.exposureCompensationRange.lower

        val hwLevel = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        }.getOrNull()
        val capabilitiesArr = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        }.getOrNull()?.toSet() ?: emptySet()

        val aeModes = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
        }.getOrNull()?.toSet() ?: emptySet()
        val afModes = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        }.getOrNull()?.toSet() ?: emptySet()
        val awbModes = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        }.getOrNull()?.toSet() ?: emptySet()

        val isoRange = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        }.getOrNull()
        val shutterRange = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        }.getOrNull()

        val hasManualSensorCap = capabilitiesArr.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        ) || hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
            hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3

        val supportsManualSensor = hwLevel != CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY &&
            hasManualSensorCap &&
            aeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF) &&
            isoRange != null && isoRange.upper > isoRange.lower &&
            shutterRange != null && shutterRange.upper > shutterRange.lower

        val whiteBalanceList = WhiteBalanceOption.values().filter { opt ->
            opt == WhiteBalanceOption.AUTO || awbModes.contains(opt.camera2Mode)
        }.ifEmpty { listOf(WhiteBalanceOption.AUTO) }

        val minFocusDist = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        }.getOrNull() ?: 0f
        val supportsManualFocus = minFocusDist > 0.05f &&
            afModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)

        val sceneModes = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
        }.getOrNull()?.toSet() ?: emptySet()

        val supportsHdrExt = runCatching {
            extensionsManager?.isExtensionAvailable(selector, ExtensionMode.HDR) == true
        }.getOrDefault(false)
        val supportsNightExt = runCatching {
            extensionsManager?.isExtensionAvailable(selector, ExtensionMode.NIGHT) == true
        }.getOrDefault(false)

        val supportsHdrScene = sceneModes.contains(CaptureRequest.CONTROL_SCENE_MODE_HDR)
        val supportsNightScene = sceneModes.contains(CaptureRequest.CONTROL_SCENE_MODE_NIGHT)

        val eisModes = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        }.getOrNull()?.toSet() ?: emptySet()
        val oisModes = runCatching {
            cam2Info?.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        }.getOrNull()?.toSet() ?: emptySet()

        val supportsEis = eisModes.any {
            it == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON ||
                it == 2 // CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION (API 33+)
        }
        val supportsOis = oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)

        return CameraHardwareCapabilities(
            maxPhotoSize = jpegSizes.firstOrNull(),
            supportedJpegSizes = jpegSizes,
            supportedVideoQualities = supportedQualities,
            fps60Qualities = fps60Qualities,
            supportsAeCompensation = supportsAeComp,
            aeCompRange = expState.exposureCompensationRange,
            aeCompStep = expState.exposureCompensationStep.toFloat(),
            supportsManualSensor = supportsManualSensor,
            isoRange = isoRange,
            shutterRangeNs = shutterRange,
            supportedWhiteBalanceModes = whiteBalanceList,
            supportsManualFocus = supportsManualFocus,
            minFocusDistanceDiopters = minFocusDist,
            supportedAfModes = afModes,
            supportedAeModes = aeModes,
            supportsHdrExtension = supportsHdrExt,
            supportsHdrSceneMode = supportsHdrScene,
            supportsNightExtension = supportsNightExt,
            supportsNightSceneMode = supportsNightScene,
            supportsEis = supportsEis,
            supportsOis = supportsOis
        )
    }

    fun getMaxNativePhotoSizes(cameraInfo: CameraInfo): List<Size> {
        return runCatching {
            @OptIn(ExperimentalCamera2Interop::class)
            val cam2Info = Camera2CameraInfo.from(cameraInfo)
            val map = cam2Info.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            map?.getOutputSizes(ImageFormat.JPEG)
                ?.sortedByDescending { it.width.toLong() * it.height.toLong() }
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    fun qualityNominalSize(quality: Quality): Size {
        return when (quality) {
            Quality.UHD -> Size(3840, 2160)
            Quality.FHD -> Size(1920, 1080)
            Quality.HD -> Size(1280, 720)
            else -> Size(720, 480)
        }
    }

    fun qualityShortLabel(quality: Quality): String {
        return when (quality) {
            Quality.UHD -> "4K"
            Quality.FHD -> "1080p"
            Quality.HD -> "720p"
            else -> "480p"
        }
    }

    fun computeVideoEncodingBitrate(
        width: Int,
        height: Int,
        fps: Int,
        tier: VideoQualityTier
    ): Int {
        val shortEdge = min(width, height)
        val base30 = when {
            shortEdge >= 2160 -> when (tier) {
                VideoQualityTier.STANDARD -> 28_000_000
                VideoQualityTier.HIGH -> 42_000_000
                VideoQualityTier.MAXIMUM -> 56_000_000
            }
            shortEdge >= 1080 -> when (tier) {
                VideoQualityTier.STANDARD -> 10_000_000
                VideoQualityTier.HIGH -> 16_000_000
                VideoQualityTier.MAXIMUM -> 24_000_000
            }
            shortEdge >= 720 -> when (tier) {
                VideoQualityTier.STANDARD -> 5_000_000
                VideoQualityTier.HIGH -> 8_500_000
                VideoQualityTier.MAXIMUM -> 12_000_000
            }
            else -> when (tier) {
                VideoQualityTier.STANDARD -> 3_000_000
                VideoQualityTier.HIGH -> 4_500_000
                VideoQualityTier.MAXIMUM -> 6_500_000
            }
        }
        val fpsMultiplier = if (fps >= 55) 1.45 else 1.0
        return (base30 * fpsMultiplier).roundToInt()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun <T> applyInitialStabilizationAndFps(
        extender: Camera2Interop.Extender<T>,
        isVideoMode: Boolean,
        enableStabilization: Boolean,
        caps: CameraHardwareCapabilities,
        targetFps: Int? = null
    ) {
        if (enableStabilization) {
            if (caps.supportsEis) {
                extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                )
            }
            if (caps.supportsOis) {
                extender.setCaptureRequestOption(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }
        } else if (isVideoMode && caps.supportsEis) {
            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        if (isVideoMode && targetFps != null) {
            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(targetFps, targetFps)
            )
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applyProControlsToCamera(
        camera: Camera?,
        caps: CameraHardwareCapabilities,
        state: ProControlState,
        isVideoMode: Boolean,
        usingVendorExtension: Boolean,
        enableStabilization: Boolean
    ) {
        if (camera == null) return

        // 1. Exposure Compensation via standard CameraX CameraControl (when not in manual AE_OFF)
        if (caps.supportsAeCompensation && state.manualIso == null && state.manualShutterNs == null) {
            val clampedEv = state.exposureCompIndex.coerceIn(caps.aeCompRange.lower, caps.aeCompRange.upper)
            runCatching {
                camera.cameraControl.setExposureCompensationIndex(clampedEv)
            }
        }

        // Vendor extension sessions manage their own HAL pipeline; avoid overriding Camera2 capture requests on top of them
        if (usingVendorExtension) return

        val builder = CaptureRequestOptions.Builder()

        // 2. Manual ISO & Shutter Speed vs Auto Exposure
        val wantsManualAe = caps.supportsManualSensor && (state.manualIso != null || state.manualShutterNs != null)
        if (wantsManualAe) {
            val isoRange = caps.isoRange!!
            val shutterRange = caps.shutterRangeNs!!
            val iso = (state.manualIso ?: 200).coerceIn(isoRange.lower, isoRange.upper)
            val shutterNs = (state.manualShutterNs ?: 10_000_000L).coerceIn(shutterRange.lower, shutterRange.upper)
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterNs)
            builder.setCaptureRequestOption(
                CaptureRequest.SENSOR_FRAME_DURATION,
                maxOf(33_333_333L, shutterNs)
            )
        } else if (caps.supportedAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON)) {
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        // 3. White Balance
        val wbOption = if (caps.supportedWhiteBalanceModes.contains(state.whiteBalance)) {
            state.whiteBalance
        } else {
            WhiteBalanceOption.AUTO
        }
        builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wbOption.camera2Mode)

        // 4. Focus Mode (Manual vs Continuous AF)
        if (state.manualFocusDistance != null && caps.supportsManualFocus) {
            val clampedDist = state.manualFocusDistance.coerceIn(0f, caps.minFocusDistanceDiopters)
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, clampedDist)
        } else {
            val preferredAf = if (isVideoMode && caps.supportedAfModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else if (caps.supportedAfModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            } else if (caps.supportedAfModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                CaptureRequest.CONTROL_AF_MODE_AUTO
            } else {
                null
            }
            if (preferredAf != null) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, preferredAf)
            }
        }

        // 5. Scene Mode fallback (HDR / Night when vendor CameraX Extension wasn't used)
        if (!wantsManualAe) {
            when (state.sceneMode) {
                CameraSceneMode.HDR -> if (caps.supportsHdrSceneMode) {
                    builder.setCaptureRequestOption(
                        CaptureRequest.CONTROL_MODE,
                        CaptureRequest.CONTROL_MODE_USE_SCENE_MODE
                    )
                    builder.setCaptureRequestOption(
                        CaptureRequest.CONTROL_SCENE_MODE,
                        CaptureRequest.CONTROL_SCENE_MODE_HDR
                    )
                }
                CameraSceneMode.NIGHT -> if (caps.supportsNightSceneMode) {
                    builder.setCaptureRequestOption(
                        CaptureRequest.CONTROL_MODE,
                        CaptureRequest.CONTROL_MODE_USE_SCENE_MODE
                    )
                    builder.setCaptureRequestOption(
                        CaptureRequest.CONTROL_SCENE_MODE,
                        CaptureRequest.CONTROL_SCENE_MODE_NIGHT
                    )
                }
                CameraSceneMode.AUTO -> {
                    builder.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    builder.setCaptureRequestOption(
                        CaptureRequest.CONTROL_SCENE_MODE,
                        CaptureRequest.CONTROL_SCENE_MODE_DISABLED
                    )
                }
            }
        }

        // 6. Optical & Electronic Stabilization reinforcement
        if (caps.supportsOis) {
            builder.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (enableStabilization) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        if (caps.supportsEis && isVideoMode) {
            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (enableStabilization) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        runCatching {
            Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(builder.build())
        }
    }

    fun formatShutterSpeed(ns: Long): String {
        if (ns <= 0L) return "Auto"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.45) {
            String.format(java.util.Locale.US, "%.1fs", sec)
        } else {
            val denom = (1_000_000_000.0 / ns).roundToInt().coerceAtLeast(1)
            "1/${denom}s"
        }
    }
}
