package com.shamail.gpscam

import com.shamail.gpscam.data.CoordFormat
import com.shamail.gpscam.data.GpsSnapshot
import com.shamail.gpscam.data.TimestampMode
import com.shamail.gpscam.data.WatermarkConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostCaptureEditorSettingTest {

    @Test
    fun openEditorAfterCapture_defaultsToOn() {
        val defaultConfig = WatermarkConfig()
        assertTrue(defaultConfig.openEditorAfterCapture)
        assertTrue(defaultConfig.shouldOpenEditorAfterCapture(isAdmin = true))
    }

    @Test
    fun modeA_enabled_opensEditorForAuthenticatedAdmin() {
        val cfg = WatermarkConfig(openEditorAfterCapture = true)
        assertTrue(cfg.shouldOpenEditorAfterCapture(isAdmin = true))
        assertFalse(cfg.shouldOpenEditorAfterCapture(isAdmin = false))
    }

    @Test
    fun modeB_disabled_returnsDirectToCameraWithoutOpeningEditor() {
        val cfg = WatermarkConfig(openEditorAfterCapture = false)
        assertFalse(cfg.shouldOpenEditorAfterCapture(isAdmin = true))
        assertFalse(cfg.shouldOpenEditorAfterCapture(isAdmin = false))
    }

    @Test
    fun gpsUnavailable_doesNotBlockMetadataFormattingInEitherMode() {
        val noFix = GpsSnapshot(hasFix = false)
        val captureMs = 1_795_400_000_000L
        val modeAConfig = WatermarkConfig(
            openEditorAfterCapture = true,
            timestampMode = TimestampMode.AUTO_DEVICE,
            coordFormat = CoordFormat.DMS
        )
        val modeBConfig = modeAConfig.copy(openEditorAfterCapture = false)

        assertEquals(
            modeAConfig.resolveTimestampMillis(noFix, captureMs),
            modeBConfig.resolveTimestampMillis(noFix, captureMs)
        )
        assertEquals(
            "Lat: --.------°   Lon: --.------°",
            modeBConfig.formatCoordinates(noFix)
        )
        assertEquals("--", WatermarkConfig.toDms(Double.NaN, isLatitude = true))
    }
}
