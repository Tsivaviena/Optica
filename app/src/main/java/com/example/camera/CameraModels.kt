package com.example.camera

import android.hardware.camera2.CameraMetadata
import android.util.Range
import android.util.Size
import com.example.diagnostics.CausalFailureAnalyzer
import com.example.diagnostics.DiagnosticEvent
import com.example.diagnostics.EngineMode

data class ManualControlsState(
    val isManualExposureEnabled: Boolean = false,
    val iso: Int = 200,
    val exposureTimeNs: Long = 16_666_666L,
    val isManualFocusEnabled: Boolean = false,
    val focusDiopters: Float = 0f,
    val evCompensation: Int = 0,
    val awbMode: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    val captureRawIfSupported: Boolean = false,
    val forceZslOff: Boolean = true,
    val zoomRatio: Float = 1f,
    val torchEnabled: Boolean = false
)

data class SessionActiveInfo(
    val lensId: String,
    val engine: EngineMode,
    val fallbackTier: Int,
    val activeSurfaceDesc: String,
    val previewSize: Size?,
    val jpegSize: Size?,
    val activeFpsRange: Range<Int>?,
    val rawActive: Boolean,
    val oisActive: Boolean
)

data class LiveTelemetry(
    val iso: Int? = null,
    val exposureTimeNs: Long? = null,
    val afState: String = "-",
    val aeState: String = "-",
    val lensPositionDiopters: Float? = null,
    val frameCount: Long = 0L
)

sealed interface EngineSessionState {
    data object Idle : EngineSessionState
    data class Switching(val targetLensId: String, val engine: EngineMode) : EngineSessionState
    data class Active(val info: SessionActiveInfo) : EngineSessionState
    data class Failed(
        val lensId: String,
        val engine: EngineMode,
        val report: DiagnosticEvent
    ) : EngineSessionState
}
