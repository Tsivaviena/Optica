package com.example

import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EngineMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun engineMode_labels_match_ui_switcher() {
        assertEquals("CAM2", EngineMode.CAMERA2.shortLabel)
        assertEquals("CAMX", EngineMode.CAMERAX.shortLabel)
    }

    @Test
    fun diagnosticSeverity_ordering_preserves_fatal_above_error() {
        assertEquals(true, DiagnosticSeverity.FATAL > DiagnosticSeverity.ERROR)
        assertEquals(true, DiagnosticSeverity.ERROR > DiagnosticSeverity.WARN)
    }
}
