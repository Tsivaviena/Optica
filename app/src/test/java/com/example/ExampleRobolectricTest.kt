package com.example

import com.example.camera.ManualControlsState
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EngineMode
import com.example.diagnostics.LensTestBadge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleRobolectricTest {

    @Test
    fun buildConfig_matches_snapcam_package_for_tucana_aux() {
        assertEquals("org.codeaurora.snapcam", BuildConfig.APPLICATION_ID)
    }

    @Test
    fun default_manual_controls_disable_zsl_for_tucana() {
        val controls = ManualControlsState()
        assertTrue(controls.forceZslOff)
        assertFalse(controls.captureRawIfSupported)
        assertEquals(1f, controls.zoomRatio)
    }

    @Test
    fun engine_modes_and_badges_are_consistent() {
        assertEquals("CAM2", EngineMode.CAMERA2.shortLabel)
        assertEquals("CAMX", EngineMode.CAMERAX.shortLabel)
        assertTrue(DiagnosticSeverity.FATAL > DiagnosticSeverity.ERROR)
        assertEquals(5, LensTestBadge.entries.size)
    }
}
