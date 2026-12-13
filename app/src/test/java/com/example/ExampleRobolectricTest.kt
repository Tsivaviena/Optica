package com.example

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.util.Range
import android.util.Size
import androidx.test.core.app.ApplicationProvider
import com.example.diagnostics.CameraLensProfile
import com.example.diagnostics.CausalFailureAnalyzer
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.SingleLogFileWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `app name and package match OPTICA snapcam`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("OPTICA", appName)
        assertEquals("org.codeaurora.snapcam", context.packageName)
    }

    @Test
    fun `causal failure analyzer detects resource cost 98 and ghost raw trap`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SingleLogFileWriter.init(context)

        val tele5x = CameraLensProfile(
            id = "5",
            displayShort = "5x",
            displayName = "Téléobjectif 5x",
            sensorName = "ov08a10",
            facing = CameraCharacteristics.LENS_FACING_BACK,
            facingLabel = "BACK",
            focalLengthMm = 8.74f,
            aperture = 2.0f,
            hardwareLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL,
            hardwareLevelLabel = "FULL",
            roleId = 23,
            logicalType = 0,
            isPhysical = true,
            physicalSubIds = emptySet(),
            resourceCost = 98,
            hasRawCapability = false,
            declaresRawStreamFormats = true,
            hasGhostRawTrap = true,
            supportsOis = true,
            teleOisSupported = true,
            supportsFlash = false,
            afModes = listOf(1, 4),
            isFixedFocus = false,
            minFocusDistance = 2.0f,
            maxDigitalZoom = 10f,
            availableFpsRanges = listOf(Range(15, 15), Range(30, 30), Range(8, 30)),
            preferredSafeFpsRange = Range(8, 30),
            jpegSizes = listOf(Size(3264, 2448)),
            yuvSizes = listOf(Size(3264, 2448)),
            previewSizes = listOf(Size(1920, 1440)),
            rawSizes = emptyList(),
            sensitivityRange = Range(100, 1600),
            exposureTimeRangeNs = Range(45088L, 369327080L),
            quirks = emptyList()
        )

        val devErr = CausalFailureAnalyzer.analyzeCamera2DeviceError(
            errorCode = CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE,
            profile = tele5x,
            audit = null,
            previousLensId = "0",
            previousClosedCleanly = false
        )
        assertEquals(DiagnosticSeverity.ERROR, devErr.severity)
        assertTrue(devErr.nestedCauses.any { it.contains("98") })

        val cfgErr = CausalFailureAnalyzer.analyzeSessionConfigureFailed(
            profile = tele5x,
            tierIndex = 0,
            surfaceSummary = "Preview+RAW+JPEG",
            fpsRange = "[8, 30]",
            zslEnabled = true,
            rawRequested = true,
            audit = null
        )
        assertTrue(cfgErr.nestedCauses.any { it.contains("RAW") })
        assertTrue(SingleLogFileWriter.readFullLogTail().contains("ov08a10"))
    }
}
