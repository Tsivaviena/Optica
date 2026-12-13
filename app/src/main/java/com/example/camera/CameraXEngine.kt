package com.example.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.diagnostics.CameraLensProfile
import com.example.diagnostics.CausalFailureAnalyzer
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EngineMode
import com.example.diagnostics.SingleLogFileWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

@OptIn(ExperimentalCamera2Interop::class)
class CameraXEngine(
    private val context: Context
) {
    private val switchMutex = Mutex()
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private var cameraProvider: ProcessCameraProvider? = null
    private var activeCamera: Camera? = null
    private var activeImageCapture: ImageCapture? = null
    private var currentProfile: CameraLensProfile? = null

    private val _sessionState = MutableStateFlow<EngineSessionState>(EngineSessionState.Idle)
    val sessionState: StateFlow<EngineSessionState> = _sessionState.asStateFlow()

    private suspend fun getProvider(): ProcessCameraProvider = withContext(Dispatchers.Main) {
        cameraProvider ?: suspendCancellableProvider().also { cameraProvider = it }
    }

    private suspend fun suspendCancellableProvider(): ProcessCameraProvider {
        val future = ProcessCameraProvider.getInstance(context)
        val deferred = CompletableDeferred<ProcessCameraProvider>()
        future.addListener({
            runCatching { future.get() }
                .onSuccess { deferred.complete(it) }
                .onFailure { deferred.completeExceptionally(it) }
        }, ContextCompat.getMainExecutor(context))
        return deferred.await()
    }

    suspend fun openLens(
        profile: CameraLensProfile,
        previewView: PreviewView,
        lifecycleOwner: LifecycleOwner,
        controls: ManualControlsState
    ): Boolean = switchMutex.withLock {
        val prevId = currentProfile?.id
        SingleLogFileWriter.lastActiveEngine = EngineMode.CAMERAX
        SingleLogFileWriter.lastActiveCameraId = profile.id
        SingleLogFileWriter.lastSessionPhase = "CAMX_BIND_START"
        _sessionState.value = EngineSessionState.Switching(profile.id, EngineMode.CAMERAX)

        val provider = runCatching { getProvider() }.onFailure { err ->
            val event = CausalFailureAnalyzer.analyzeCameraXFailure(err, null, profile, -1)
            _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERAX, event)
        }.getOrNull() ?: return@withLock false

        withContext(Dispatchers.Main) {
            runCatching { provider.unbindAll() }
            activeCamera = null
            activeImageCapture = null
        }

        if (prevId != null && profile.resourceCost >= 98) {
            // CameraX unbindAll releases CameraDevice asynchronously; margin avoids ERROR_MAX_CAMERAS_IN_USE
            delay(350)
        }

        val selector = CameraSelector.Builder()
            .addCameraFilter(
                CameraFilter { cameraInfos ->
                    cameraInfos.filter { info ->
                        Camera2CameraInfo.from(info).cameraId == profile.id
                    }
                }
            )
            .build()

        val safeResSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(Size(1920, 1440), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()

        // 3-tier CameraX bind ladder
        for (tier in 0..2) {
            SingleLogFileWriter.lastSessionPhase = "CAMX_BIND_TIER_$tier"
            val previewBuilder = Preview.Builder()
                .setResolutionSelector(safeResSelector)
            applyCamera2Interop(previewBuilder, profile, controls)
            val preview = previewBuilder.build().apply {
                surfaceProvider = previewView.surfaceProvider
            }

            val imageCapture = if (tier <= 1) {
                val capBuilder = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                applyCamera2Interop(capBuilder, profile, controls)
                capBuilder.build()
            } else null

            val imageAnalysis = if (tier == 0) {
                ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .apply {
                        setAnalyzer(analysisExecutor) { proxy -> proxy.close() }
                    }
            } else null

            val useCases = listOfNotNull(preview, imageCapture, imageAnalysis).toTypedArray()

            val bindResult = withContext(Dispatchers.Main) {
                runCatching {
                    provider.unbindAll()
                    provider.bindToLifecycle(lifecycleOwner, selector, *useCases)
                }
            }

            val boundCamera = bindResult.getOrNull()
            if (boundCamera != null) {
                currentProfile = profile
                activeCamera = boundCamera
                activeImageCapture = imageCapture

                withContext(Dispatchers.Main) {
                    boundCamera.cameraInfo.cameraState.observe(lifecycleOwner) { state ->
                        state.error?.let { err ->
                            val event = CausalFailureAnalyzer.analyzeCameraXFailure(null, err.code, profile, tier)
                            _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERAX, event)
                        }
                    }
                    if (profile.supportsFlash) {
                        boundCamera.cameraControl.enableTorch(controls.torchEnabled)
                    }
                    if (controls.zoomRatio > 1.01f) {
                        boundCamera.cameraControl.setZoomRatio(
                            controls.zoomRatio.coerceIn(1f, profile.maxDigitalZoom.coerceAtLeast(1f))
                        )
                    }
                }

                val desc = when (tier) {
                    0 -> "CamX(Preview+Capture+Analysis)"
                    1 -> "CamX(Preview+Capture)"
                    else -> "CamX(PreviewOnly)"
                }
                val info = SessionActiveInfo(
                    lensId = profile.id,
                    engine = EngineMode.CAMERAX,
                    fallbackTier = tier,
                    activeSurfaceDesc = desc,
                    previewSize = profile.previewSizes.firstOrNull { it.width <= 1920 },
                    jpegSize = profile.jpegSizes.firstOrNull(),
                    activeFpsRange = profile.preferredSafeFpsRange,
                    rawActive = false,
                    oisActive = profile.supportsOis
                )
                _sessionState.value = EngineSessionState.Active(info)
                SingleLogFileWriter.lastSessionPhase = "CAMX_STREAMING_TIER_$tier"
                SingleLogFileWriter.logEvent(
                    severity = if (tier == 0) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN,
                    title = "Session CameraX active sur ${profile.displayShort} (ID ${profile.id})",
                    symptom = "$desc lié avec succès via Camera2CameraFilter",
                    directCause = if (tier == 0) "UseCases nominaux acceptés." else "Récupéré au palier CameraX $tier.",
                    engine = EngineMode.CAMERAX,
                    cameraId = profile.id
                )
                return@withLock true
            } else {
                val err = bindResult.exceptionOrNull()
                val event = CausalFailureAnalyzer.analyzeCameraXFailure(err, null, profile, tier)
                if (tier == 2) {
                    _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERAX, event)
                }
            }
        }
        false
    }

    private fun <T> applyCamera2Interop(
        extendable: androidx.camera.core.ExtendableBuilder<T>,
        profile: CameraLensProfile,
        controls: ManualControlsState
    ) {
        val ext = Camera2Interop.Extender(extendable)
        profile.preferredSafeFpsRange?.let { fps ->
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && controls.forceZslOff) {
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_ENABLE_ZSL, false)
        }
        if (profile.supportsOis) {
            ext.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }
        if (controls.isManualExposureEnabled) {
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val iso = profile.sensitivityRange?.let { controls.iso.coerceIn(it.lower, it.upper) } ?: controls.iso
            val exp = profile.exposureTimeRangeNs?.let { controls.exposureTimeNs.coerceIn(it.lower, it.upper) }
                ?: controls.exposureTimeNs
            ext.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            ext.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
        }
        if (profile.isFixedFocus) {
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        } else if (controls.isManualFocusEnabled) {
            ext.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            ext.setCaptureRequestOption(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                controls.focusDiopters.coerceIn(0f, profile.minFocusDistance)
            )
        }
    }

    fun updateQuickControls(controls: ManualControlsState) {
        val cam = activeCamera ?: return
        val prof = currentProfile ?: return
        if (prof.supportsFlash) {
            cam.cameraControl.enableTorch(controls.torchEnabled)
        }
        cam.cameraControl.setZoomRatio(
            controls.zoomRatio.coerceIn(1f, prof.maxDigitalZoom.coerceAtLeast(1f))
        )
    }

    suspend fun capturePhoto(): Uri? = switchMutex.withLock {
        val capture = activeImageCapture
        val prof = currentProfile ?: return@withLock null
        if (capture == null) {
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.WARN,
                title = "Capture CameraX indisponible sur ID ${prof.id}",
                symptom = "Session active au palier PreviewOnly sans ImageCapture.",
                directCause = "ImageCapture rejeté par le HAL lors du bindToLifecycle.",
                engine = EngineMode.CAMERAX,
                cameraId = prof.id
            )
            return@withLock null
        }

        val deferred = CompletableDeferred<Uri?>()
        val bufferStream = ByteArrayOutputStream()
        val outputOptions = ImageCapture.OutputFileOptions.Builder(bufferStream).build()

        capture.takePicture(
            outputOptions,
            analysisExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    val bytes = bufferStream.toByteArray()
                    val uri = MediaSaver.saveJpegBytes(context, bytes, prof.id, prof.displayShort)
                    deferred.complete(uri)
                }

                override fun onError(exception: ImageCaptureException) {
                    CausalFailureAnalyzer.analyzeCameraXFailure(exception, exception.imageCaptureError, prof, -1)
                    deferred.complete(null)
                }
            }
        )
        withTimeoutOrNull(6000L) { deferred.await() }
    }

    suspend fun release() = switchMutex.withLock {
        withContext(Dispatchers.Main) {
            runCatching { cameraProvider?.unbindAll() }
            activeCamera = null
            activeImageCapture = null
        }
        _sessionState.value = EngineSessionState.Idle
    }
}
