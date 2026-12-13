package com.example.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.example.diagnostics.CameraLensProfile
import com.example.diagnostics.CausalFailureAnalyzer
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EngineMode
import com.example.diagnostics.SingleLogFileWriter
import com.example.diagnostics.SystemHalAudit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

class Camera2Engine(
    private val context: Context,
    private val availabilityTracker: CameraHalAvailabilityTracker
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val switchMutex = Mutex()

    private var handlerThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var deviceClosedSignal: CompletableDeferred<Unit>? = null
    private val deviceDeadFlag = AtomicBoolean(false)
    private val surfaceDetachedFlag = AtomicBoolean(false)
    private val lastBinderHangFlag = AtomicBoolean(false)

    // TextureView + SurfaceTexture -> Surface(st) (HW_TEXTURE usage, matches LMC 8.8 0x10020100 without HW_COMPOSER)
    private var activeTextureView: TextureView? = null
    private var previewSurfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    private var mediaRecorder: MediaRecorder? = null
    private var activeVideoFile: File? = null

    private var currentProfile: CameraLensProfile? = null
    private var currentCharacteristics: CameraCharacteristics? = null
    private var currentAudit: SystemHalAudit? = null
    private var currentDisplayRotation: Int = Surface.ROTATION_0
    private var latestControls: ManualControlsState = ManualControlsState()
    private var latestTotalResult: TotalCaptureResult? = null
    private var activeFpsRange: Range<Int>? = null
    private var activeFallbackTier: Int = 0
    private var activeRawStream: Boolean = false
    private var activeMinimalControls: Boolean = false
    private var activeTargetYuvInRepeating: Boolean = false
    private var activeTargetRawInRepeating: Boolean = false
    private var activeLmcSceneControls: Boolean = false

    private val frameCounter = AtomicLong(0L)
    @Volatile
    private var pendingFirstFrameSignal: CompletableDeferred<Boolean>? = null

    private val _sessionState = MutableStateFlow<EngineSessionState>(EngineSessionState.Idle)
    val sessionState: StateFlow<EngineSessionState> = _sessionState.asStateFlow()

    private val _telemetry = MutableStateFlow(LiveTelemetry())
    val telemetry: StateFlow<LiveTelemetry> = _telemetry.asStateFlow()

    private val _isRecordingVideo = MutableStateFlow(false)
    val isRecordingVideo: StateFlow<Boolean> = _isRecordingVideo.asStateFlow()

    fun getCurrentLensId(): String? = currentProfile?.id

    fun didLastCloseHangBinder(): Boolean = lastBinderHangFlag.get()

    /**
     * Called inside TextureView.SurfaceTextureListener.onSurfaceTextureDestroyed on Main thread.
     * Clears references immediately and closes the HAL session off-main so a wedged
     * cameraserver never triggers a 5s ANR on the UI thread.
     */
    fun onTextureDestroyedBlocking(textureView: TextureView) {
        if (activeTextureView === textureView || previewSurfaceTexture === textureView.surfaceTexture) {
            surfaceDetachedFlag.set(true)
            pendingFirstFrameSignal?.complete(false)
            activeTextureView = null
            previewSurfaceTexture = null
            val sess = captureSession
            captureSession = null
            if (sess != null) {
                engineScope.launch(Dispatchers.IO) {
                    runCatching { sess.close() }
                }
            }
        }
    }

    private fun ensureHandler(): Handler {
        val existing = backgroundHandler
        if (existing != null && handlerThread?.isAlive == true) return existing
        val thread = HandlerThread("OpticaCam2Thread").apply { start() }
        handlerThread = thread
        return Handler(thread.looper).also { backgroundHandler = it }
    }

    suspend fun openLens(
        profile: CameraLensProfile,
        textureView: TextureView,
        controls: ManualControlsState,
        audit: SystemHalAudit?,
        displayRotation: Int,
        previouslyActiveId: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        switchMutex.withLock {
            val prevId = currentProfile?.id ?: previouslyActiveId
            latestControls = controls
            currentAudit = audit
            currentDisplayRotation = displayRotation
            activeTextureView = textureView
            surfaceDetachedFlag.set(false)
            lastBinderHangFlag.set(false)
            frameCounter.set(0L)

            SingleLogFileWriter.lastActiveEngine = EngineMode.CAMERA2
            SingleLogFileWriter.lastActiveCameraId = profile.id
            SingleLogFileWriter.logBreadcrumb("CAM2_SWITCH_START", "Ouverture objectif ${profile.displayShort} (ID=${profile.id})", EngineMode.CAMERA2, profile.id)
            _sessionState.value = EngineSessionState.Switching(profile.id, EngineMode.CAMERA2)

            val closedCleanly = withContext(NonCancellable) {
                closeActiveResourcesLocked()
            }

            try {
                if (prevId != null && profile.resourceCost >= 98) {
                    availabilityTracker.awaitAvailable(prevId, 1800L)
                    delay(120)
                }
                if (!availabilityTracker.isAvailable(profile.id)) {
                    availabilityTracker.awaitAvailable(profile.id, 1500L)
                }
                currentCoroutineContext().ensureActive()

                val handler = ensureHandler()
                val chars = runCatching { cameraManager.getCameraCharacteristics(profile.id) }
                    .onFailure { err ->
                        val event = if (err is CameraAccessException) {
                            CausalFailureAnalyzer.analyzeCameraAccessException(err, "getCameraCharacteristics", profile, audit)
                        } else {
                            SingleLogFileWriter.logEvent(
                                severity = DiagnosticSeverity.ERROR,
                                title = "Impossible de lire CameraCharacteristics ID ${profile.id}",
                                symptom = err.message ?: err.javaClass.simpleName,
                                directCause = "Accès refusé ou capteur absent.",
                                engine = EngineMode.CAMERA2,
                                cameraId = profile.id
                            )
                        }
                        _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERA2, event)
                    }.getOrNull() ?: return@withLock false

                currentProfile = profile
                currentCharacteristics = chars

                val device = openDeviceWithRetryLocked(profile, audit, prevId, closedCleanly, handler)
                    ?: return@withLock false

                val success = negotiateSessionLadderLocked(
                    initialDevice = device,
                    profile = profile,
                    chars = chars,
                    textureView = textureView,
                    controls = controls,
                    audit = audit,
                    handler = handler
                )

                if (!success && !surfaceDetachedFlag.get()) {
                    val framesZero = frameCounter.get() == 0L
                    val event = SingleLogFileWriter.logEvent(
                        severity = DiagnosticSeverity.ERROR,
                        title = if (framesZero) {
                            "0 trame reçue sur tous les paliers ID ${profile.id}"
                        } else {
                            "Tous les paliers de session ont échoué sur ID ${profile.id}"
                        },
                        symptom = "Échec des paliers sur ${profile.displayName} (${profile.sensorName})",
                        directCause = if (framesZero) {
                            "Le HAL CamX accepte la configuration mais ne délivre aucune trame sur ${profile.sensorName} (ID ${profile.id})."
                        } else {
                            "Aucune combinaison de surfaces acceptée par le HAL CamX."
                        },
                        nestedCauses = listOf(
                            "Vérifiez les détails des paliers précédents dans ce log.",
                            "Si exposé à CameraX, bascule automatique ou manuelle vers CAMX recommandée."
                        ),
                        engine = EngineMode.CAMERA2,
                        cameraId = profile.id
                    )
                    withContext(NonCancellable) { closeActiveResourcesLocked() }
                    _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERA2, event)
                }
                success
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    closeActiveResourcesLocked()
                    if (_sessionState.value is EngineSessionState.Switching) {
                        _sessionState.value = EngineSessionState.Idle
                    }
                }
                throw ce
            }
        }
    }

    private suspend fun openDeviceWithRetryLocked(
        profile: CameraLensProfile,
        audit: SystemHalAudit?,
        prevId: String?,
        closedCleanly: Boolean,
        handler: Handler
    ): CameraDevice? {
        for (attempt in 1..2) {
            val result = openSingleAttemptLocked(profile, audit, prevId, closedCleanly, handler)
            if (result.first != null) {
                return result.first
            }
            val shouldRetry = attempt == 1 && result.second
            if (shouldRetry) {
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Nouvelle tentative d'ouverture ID ${profile.id} après libération HAL",
                    symptom = "Premier essai rejeté pour ressource occupée; attente de libération CamX...",
                    directCause = "Fermeture asynchrone du capteur précédent (coût 98).",
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                withContext(NonCancellable) { closeActiveResourcesLocked() }
                if (prevId != null) availabilityTracker.awaitAvailable(prevId, 1500L)
                delay(450)
            } else {
                break
            }
        }
        return null
    }

    private suspend fun openSingleAttemptLocked(
        profile: CameraLensProfile,
        audit: SystemHalAudit?,
        prevId: String?,
        closedCleanly: Boolean,
        handler: Handler
    ): Pair<CameraDevice?, Boolean> {
        deviceDeadFlag.set(false)
        val openDeferred = CompletableDeferred<Result<CameraDevice>>()
        val closedDeferred = CompletableDeferred<Unit>()
        deviceClosedSignal = closedDeferred
        var retryableBusyError = false

        try {
            @SuppressLint("MissingPermission")
            cameraManager.openCamera(
                profile.id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        SingleLogFileWriter.lastSessionPhase = "CAM2_DEVICE_OPENED"
                        if (!openDeferred.isCompleted) {
                            openDeferred.complete(Result.success(camera))
                        } else {
                            runCatching { camera.close() }
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        deviceDeadFlag.set(true)
                        SingleLogFileWriter.logEvent(
                            severity = DiagnosticSeverity.WARN,
                            title = "CameraDevice déconnecté (ID ${profile.id})",
                            symptom = "onDisconnected() appelé par le HAL",
                            directCause = "Priorité reprise par le système ou changement de service.",
                            engine = EngineMode.CAMERA2,
                            cameraId = profile.id
                        )
                        runCatching { camera.close() }
                        if (!openDeferred.isCompleted) {
                            openDeferred.complete(Result.failure(IllegalStateException("CameraDevice disconnected")))
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        deviceDeadFlag.set(true)
                        if (error == ERROR_MAX_CAMERAS_IN_USE || error == ERROR_CAMERA_IN_USE) {
                            retryableBusyError = true
                        }
                        val event = CausalFailureAnalyzer.analyzeCamera2DeviceError(
                            errorCode = error,
                            profile = profile,
                            audit = audit,
                            previousLensId = prevId,
                            previousClosedCleanly = closedCleanly
                        )
                        runCatching { camera.close() }
                        if (!openDeferred.isCompleted) {
                            openDeferred.complete(Result.failure(IllegalStateException("CameraDevice error=$error")))
                        } else if (_sessionState.value !is EngineSessionState.Switching) {
                            _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERA2, event)
                        }
                    }

                    override fun onClosed(camera: CameraDevice) {
                        deviceDeadFlag.set(true)
                        closedDeferred.complete(Unit)
                    }
                },
                handler
            )
        } catch (e: CameraAccessException) {
            retryableBusyError = e.reason == CameraAccessException.MAX_CAMERAS_IN_USE ||
                e.reason == CameraAccessException.CAMERA_IN_USE
            val event = CausalFailureAnalyzer.analyzeCameraAccessException(e, "openCamera", profile, audit)
            if (!retryableBusyError) {
                _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERA2, event)
            }
            return null to retryableBusyError
        } catch (e: SecurityException) {
            val event = SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "SecurityException openCamera ID ${profile.id}",
                symptom = e.message ?: "Permission caméra refusée",
                directCause = "Permission CAMERA manquante ou package non autorisé pour aux.",
                nestedCauses = listOf("Package=${context.packageName}, aux.packagelist=${audit?.auxPackageList}"),
                engine = EngineMode.CAMERA2,
                cameraId = profile.id
            )
            _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERA2, event)
            return null to false
        }

        val deviceResult = withTimeoutOrNull(4500L) { openDeferred.await() }
        if (deviceResult == null || deviceResult.isFailure) {
            if (!retryableBusyError) {
                val reason = deviceResult?.exceptionOrNull()?.message ?: "Timeout 4500ms sur CameraDevice.StateCallback.onOpened"
                val event = SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.ERROR,
                    title = "Timeout ou échec d'ouverture Camera2 ID ${profile.id}",
                    symptom = reason,
                    directCause = "Le HAL CamX n'a pas ouvert le capteur ${profile.sensorName} dans le délai imparti.",
                    nestedCauses = listOf(
                        "Fermeture précédente propre=$closedCleanly (ID précédent=$prevId)",
                        "Coût ressource capteur=${profile.resourceCost}/100"
                    ),
                    remediation = "Libération forcée ; essayer de rouvrir ou basculer vers CameraX.",
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERA2, event)
            }
            withContext(NonCancellable) { closeActiveResourcesLocked() }
            return null to retryableBusyError
        }

        val dev = deviceResult.getOrThrow()
        cameraDevice = dev
        return dev to false
    }

    private suspend fun negotiateSessionLadderLocked(
        initialDevice: CameraDevice,
        profile: CameraLensProfile,
        chars: CameraCharacteristics,
        textureView: TextureView,
        controls: ManualControlsState,
        audit: SystemHalAudit?,
        handler: Handler
    ): Boolean {
        var device = initialDevice
        val isAlgoUpNode = (profile.logicalType == 6) || (profile.id.toIntOrNull() in 12..14)
        val isPeriscopeTele = (profile.id == "5") || (profile.roleId == 23)
        val wantsRaw = !isAlgoUpNode && !isPeriscopeTele && controls.captureRawIfSupported && profile.hasRawCapability && profile.rawSizes.isNotEmpty()

        if (controls.captureRawIfSupported && !profile.hasRawCapability && !isPeriscopeTele) {
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.WARN,
                title = "RAW ignoré sur ${profile.displayShort} (ID ${profile.id})",
                symptom = "Capture RAW demandée mais REQUEST_AVAILABLE_CAPABILITIES_RAW absent.",
                directCause = "Protection anti-piège RAW fantôme Tucana activée (évite onConfigureFailed).",
                nestedCauses = profile.quirks,
                engine = EngineMode.CAMERA2,
                cameraId = profile.id
            )
        }

        // Aperture-aligned preview sizes: 1440x1080 (or 1280x960) 4:3
        val fullPreview = pickOptimalPreviewSize(profile.previewSizes, maxWidth = 1440)
        val safePreview = pickOptimalPreviewSize(profile.previewSizes, maxWidth = 1280)
        val tinyPreview = pickOptimalPreviewSize(profile.previewSizes, maxWidth = 1024)
        val maxJpeg = profile.jpegSizes.firstOrNull() ?: fullPreview
        val matchedJpeg = profile.jpegSizes.firstOrNull { it == fullPreview }
            ?: profile.jpegSizes.firstOrNull { it.width <= 1440 }
            ?: maxJpeg
        val yuvDiagSize = profile.yuvSizes.firstOrNull { it.width == 640 && it.height == 480 }
            ?: profile.yuvSizes.lastOrNull()
            ?: Size(640, 480)

        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val raw10Sizes = streamMap?.getOutputSizes(ImageFormat.RAW10)?.sortedByDescending { it.width * it.height }.orEmpty()
        val rawSensorSizes = streamMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.sortedByDescending { it.width * it.height }.orEmpty()
        val lmcRawFormatAndSize: Pair<Int, Size>? = when {
            raw10Sizes.isNotEmpty() -> ImageFormat.RAW10 to raw10Sizes.first()
            rawSensorSizes.isNotEmpty() -> ImageFormat.RAW_SENSOR to rawSensorSizes.first()
            else -> null
        }
        val fixed30FpsRange = profile.availableFpsRanges.firstOrNull { it.lower == 30 && it.upper == 30 }
        val safe8to30FpsRange = profile.availableFpsRanges.firstOrNull { it.lower == 8 && it.upper == 30 }
            ?: profile.preferredSafeFpsRange

        data class TierSpec(
            val tier: Int,
            val desc: String,
            val previewSize: Size,
            val jpegSize: Size?,
            val yuvSize: Size?,
            val includeRaw: Boolean,
            val rawFormat: Int = ImageFormat.RAW_SENSOR,
            val rawSizeOverride: Size? = null,
            val drainRawDuringPreview: Boolean = false,
            val targetYuvInRepeating: Boolean = false,
            val targetRawInRepeating: Boolean = false,
            val lmcSceneControls: Boolean = false,
            val readerMaxImages: Int = 2,
            val useSessionConfig: Boolean,
            val minimalControls: Boolean,
            val overrideFpsRange: Range<Int>? = null
        )

        val tiers = when {
            isAlgoUpNode -> listOf(
                TierSpec(0, "AlgoUp_PreviewOnly", tinyPreview, null, null, includeRaw = false, useSessionConfig = false, minimalControls = true)
            )
            isPeriscopeTele -> buildList {
                // Grounded in LMC 8.8 Device 5 dump (Dump_d38ddf42.txt):
                // ZERO ImageFormat.JPEG stream; 1440x1080 PRIVATE + 3264x2448 RAW10 + 640x480 YUV_420_888,
                // all 3 streams targeted in every repeating request, OperationMode NORMAL, [8,30], ZSL=false, OIS=ON.
                add(
                    TierSpec(
                        tier = 0,
                        desc = if (lmcRawFormatAndSize != null) "LMC88_Exact_Preview+RAW10+YUV" else "LMC88_Preview+YUV",
                        previewSize = fullPreview,
                        jpegSize = null,
                        yuvSize = yuvDiagSize,
                        includeRaw = lmcRawFormatAndSize != null,
                        rawFormat = lmcRawFormatAndSize?.first ?: ImageFormat.RAW10,
                        rawSizeOverride = lmcRawFormatAndSize?.second,
                        drainRawDuringPreview = true,
                        targetYuvInRepeating = true,
                        targetRawInRepeating = lmcRawFormatAndSize != null,
                        lmcSceneControls = true,
                        readerMaxImages = 8,
                        useSessionConfig = true,
                        minimalControls = false,
                        overrideFpsRange = safe8to30FpsRange
                    )
                )
                add(
                    TierSpec(
                        tier = 1,
                        desc = "LMC_Preview+YUV_640x480",
                        previewSize = fullPreview,
                        jpegSize = null,
                        yuvSize = yuvDiagSize,
                        includeRaw = false,
                        targetYuvInRepeating = true,
                        lmcSceneControls = true,
                        readerMaxImages = 8,
                        useSessionConfig = true,
                        minimalControls = false,
                        overrideFpsRange = safe8to30FpsRange
                    )
                )
                add(
                    TierSpec(
                        tier = 2,
                        desc = "LMC_30fps_Preview+YUV",
                        previewSize = fullPreview,
                        jpegSize = null,
                        yuvSize = yuvDiagSize,
                        includeRaw = false,
                        targetYuvInRepeating = true,
                        readerMaxImages = 8,
                        useSessionConfig = false,
                        minimalControls = true,
                        overrideFpsRange = fixed30FpsRange
                    )
                )
                add(
                    TierSpec(
                        tier = 3,
                        desc = "PureMinimal_PreviewOnly",
                        previewSize = fullPreview,
                        jpegSize = null,
                        yuvSize = null,
                        includeRaw = false,
                        useSessionConfig = false,
                        minimalControls = true,
                        overrideFpsRange = null
                    )
                )
            }
            else -> listOf(
                TierSpec(0, "Preview+JPEG" + if (wantsRaw) "+RAW" else "", fullPreview, maxJpeg, null, includeRaw = wantsRaw, useSessionConfig = true, minimalControls = false),
                TierSpec(1, "Legacy_MinimalNoOIS_Preview+JPEG", fullPreview, matchedJpeg, null, includeRaw = false, useSessionConfig = false, minimalControls = true),
                TierSpec(2, "Legacy_MinimalNoOIS_Preview+YUV+JPEG", safePreview, matchedJpeg, yuvDiagSize, includeRaw = false, useSessionConfig = false, minimalControls = true),
                TierSpec(3, "PureMinimal_PreviewOnly", tinyPreview, null, null, includeRaw = false, useSessionConfig = false, minimalControls = true)
            )
        }

        for (spec in tiers) {
            currentCoroutineContext().ensureActive()
            if (surfaceDetachedFlag.get()) return false

            if (deviceDeadFlag.get()) {
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Réouverture fraîche CameraDevice ID ${profile.id} avant Palier ${spec.tier}",
                    symptom = "Le CameraDevice précédent a été fermé ou réinitialisé.",
                    directCause = "Évite d'appeler createCaptureSession sur un descripteur fermé/bloqué.",
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                val closedCleanly = withContext(NonCancellable) { closeActiveResourcesLocked() }
                if (!closedCleanly) {
                    SingleLogFileWriter.logEvent(
                        severity = DiagnosticSeverity.WARN,
                        title = "Arrêt paliers Camera2 (HAL bloqué sur ID ${profile.id})",
                        symptom = "La fermeture du descripteur précédent a expiré.",
                        directCause = "cameraserver retient encore le capteur ID ${profile.id}; inutile de prolonger l'attente.",
                        engine = EngineMode.CAMERA2,
                        cameraId = profile.id
                    )
                    return false
                }
                availabilityTracker.awaitAvailable(profile.id, 1500L)
                delay(280)
                currentCoroutineContext().ensureActive()
                val reopened = openSingleAttemptLocked(profile, audit, profile.id, true, handler).first
                    ?: return false
                device = reopened
            }

            SingleLogFileWriter.logBreadcrumb("CAM2_SESSION_TIER_${spec.tier}", "Config ${spec.desc} (${spec.previewSize.width}x${spec.previewSize.height})", EngineMode.CAMERA2, profile.id)
            closeReadersOnlyLocked()

            val prevSurf = ensureTextureSurfaceReady(textureView, spec.previewSize, currentDisplayRotation)
            if (prevSurf == null || !prevSurf.isValid || surfaceDetachedFlag.get()) {
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "TextureView indisponible",
                    symptom = "SurfaceTexture invalide lors de la configuration ID ${profile.id}",
                    directCause = "La vue aperçu a été détachée ou détruite pendant la négociation.",
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                return false
            }

            val surfaces = mutableListOf<Surface>(prevSurf)
            if (spec.yuvSize != null) {
                val yr = ImageReader.newInstance(spec.yuvSize.width, spec.yuvSize.height, ImageFormat.YUV_420_888, spec.readerMaxImages)
                yr.setOnImageAvailableListener({ reader ->
                    runCatching { reader.acquireLatestImage()?.close() }
                }, handler)
                yuvReader = yr
                surfaces.add(yr.surface)
            }
            if (spec.jpegSize != null) {
                val jr = ImageReader.newInstance(spec.jpegSize.width, spec.jpegSize.height, ImageFormat.JPEG, 2)
                jpegReader = jr
                surfaces.add(jr.surface)
            }
            val rawSz = spec.rawSizeOverride ?: profile.rawSizes.firstOrNull()
            if (spec.includeRaw && rawSz != null) {
                val rr = ImageReader.newInstance(rawSz.width, rawSz.height, spec.rawFormat, spec.readerMaxImages)
                if (spec.drainRawDuringPreview) {
                    rr.setOnImageAvailableListener({ reader ->
                        runCatching { reader.acquireLatestImage()?.close() }
                    }, handler)
                }
                rawReader = rr
                surfaces.add(rr.surface)
            }

            val sessionDeferred = CompletableDeferred<CameraCaptureSession?>()
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!sessionDeferred.isCompleted) {
                        sessionDeferred.complete(session)
                    } else {
                        engineScope.launch(Dispatchers.IO) { runCatching { session.close() } }
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    CausalFailureAnalyzer.analyzeSessionConfigureFailed(
                        profile = profile,
                        tierIndex = spec.tier,
                        surfaceSummary = spec.desc,
                        fpsRange = spec.overrideFpsRange?.toString()
                            ?: if (spec.minimalControls) "default" else (profile.preferredSafeFpsRange?.toString() ?: "default"),
                        zslEnabled = !controls.forceZslOff,
                        rawRequested = spec.includeRaw,
                        audit = audit
                    )
                    engineScope.launch(Dispatchers.IO) { runCatching { session.close() } }
                    if (!sessionDeferred.isCompleted) {
                        sessionDeferred.complete(null)
                    }
                }
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && spec.useSessionConfig) {
                    val outputConfigs = surfaces.map { OutputConfiguration(it) }
                    val sessionConfig = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        outputConfigs,
                        Dispatchers.Default.asExecutor(),
                        callback
                    )
                    val sessionFps = spec.overrideFpsRange ?: profile.preferredSafeFpsRange
                    if (!isAlgoUpNode && sessionFps != null) {
                        val sessionParamsBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        runCatching {
                            sessionParamsBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, sessionFps)
                        }
                        sessionConfig.sessionParameters = sessionParamsBuilder.build()
                    }
                    device.createCaptureSession(sessionConfig)
                } else {
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(surfaces, callback, handler)
                }
            } catch (e: Exception) {
                if (e is CameraAccessException && e.reason == CameraAccessException.CAMERA_ERROR) {
                    deviceDeadFlag.set(true)
                }
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Exception createCaptureSession Palier ${spec.tier} (ID ${profile.id})",
                    symptom = "${e.javaClass.simpleName}: ${e.message}",
                    directCause = "Rejet immédiat avant onConfigured pour ${spec.desc}.",
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                continue
            }

            val session = withTimeoutOrNull(3500L) { sessionDeferred.await() }
            if (session != null && !deviceDeadFlag.get() && !surfaceDetachedFlag.get() && prevSurf.isValid) {
                captureSession = session
                activeFpsRange = spec.overrideFpsRange ?: if (spec.minimalControls) null else profile.preferredSafeFpsRange
                activeFallbackTier = spec.tier
                activeRawStream = spec.includeRaw && !spec.drainRawDuringPreview
                activeMinimalControls = spec.minimalControls
                activeTargetYuvInRepeating = spec.targetYuvInRepeating
                activeTargetRawInRepeating = spec.targetRawInRepeating
                activeLmcSceneControls = spec.lmcSceneControls

                frameCounter.set(0L)
                val firstFrameSignal = CompletableDeferred<Boolean>()
                pendingFirstFrameSignal = firstFrameSignal

                val started = runCatching {
                    startRepeatingPreviewLocked(
                        device = device,
                        session = session,
                        profile = profile,
                        chars = chars,
                        prevSurf = prevSurf,
                        controls = controls,
                        handler = handler,
                        minimalControls = spec.minimalControls,
                        overrideFpsRange = spec.overrideFpsRange,
                        targetYuv = spec.targetYuvInRepeating,
                        targetRaw = spec.targetRawInRepeating,
                        lmcSceneControls = spec.lmcSceneControls
                    )
                    true
                }.onFailure { err ->
                    pendingFirstFrameSignal = null
                    SingleLogFileWriter.logEvent(
                        severity = DiagnosticSeverity.WARN,
                        title = "Échec setRepeatingRequest Palier ${spec.tier} (ID ${profile.id})",
                        symptom = err.message ?: err.javaClass.simpleName,
                        directCause = "La session configurée a rejeté la requête répétitive.",
                        engine = EngineMode.CAMERA2,
                        cameraId = profile.id
                    )
                }.getOrDefault(false)

                if (!started) {
                    closeSessionWithTimeoutLocked(session)
                    captureSession = null
                    deviceDeadFlag.set(true)
                    continue
                }

                // Wait for real frame delivery (working lenses deliver frame #1 in ~150-700ms).
                val firstFrameOk = withTimeoutOrNull(2200L) { firstFrameSignal.await() } == true
                pendingFirstFrameSignal = null

                if (!firstFrameOk || deviceDeadFlag.get() || surfaceDetachedFlag.get()) {
                    SingleLogFileWriter.logEvent(
                        severity = DiagnosticSeverity.WARN,
                        title = "0 trame reçue en 2200ms au Palier ${spec.tier} [${spec.desc}] (ID ${profile.id})",
                        symptom = "Session [${spec.desc}] configurée mais onCaptureCompleted() n'a livré aucune image.",
                        directCause = "Pipeline capteur ${profile.sensorName} figé au palier ${spec.tier} — fermeture complète du CameraDevice avant palier suivant.",
                        engine = EngineMode.CAMERA2,
                        cameraId = profile.id
                    )
                    // CRITICAL: Once a session delivers 0 frames, reusing the same CameraDevice
                    // causes waitUntilIdle: Connection timed out (-110). Always reopen fresh!
                    deviceDeadFlag.set(true)
                    continue
                }

                val info = SessionActiveInfo(
                    lensId = profile.id,
                    engine = EngineMode.CAMERA2,
                    fallbackTier = spec.tier,
                    activeSurfaceDesc = spec.desc,
                    previewSize = spec.previewSize,
                    jpegSize = spec.jpegSize,
                    activeFpsRange = activeFpsRange,
                    rawActive = activeRawStream,
                    oisActive = !spec.minimalControls && profile.supportsOis
                )
                _sessionState.value = EngineSessionState.Active(info)
                SingleLogFileWriter.logBreadcrumb("CAM2_STREAMING_TIER_${spec.tier}", "Streaming vérifié ${spec.desc}", EngineMode.CAMERA2, profile.id)
                SingleLogFileWriter.logEvent(
                    severity = if (spec.tier == 0) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN,
                    title = "Session Camera2 active sur ${profile.displayShort} (ID ${profile.id})",
                    symptom = "Streaming vérifié au palier ${spec.tier} [${spec.desc}] Preview=${spec.previewSize.width}x${spec.previewSize.height}",
                    directCause = if (spec.tier == 0) "Configuration nominale acceptée avec trames confirmées." else "Flux récupéré avec trames confirmées au palier ${spec.tier}.",
                    nestedCauses = if (spec.tier > 0) listOf("Les paliers précédents ont échoué ou livré 0 trame (voir événements antérieurs).") else emptyList(),
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                return true
            } else if (session != null) {
                closeSessionWithTimeoutLocked(session)
            }
        }
        return false
    }

    private suspend fun ensureTextureSurfaceReady(
        textureView: TextureView,
        targetSize: Size,
        displayRotation: Int
    ): Surface? = withContext(Dispatchers.Main) {
        val st = textureView.surfaceTexture
        if (!textureView.isAvailable || st == null || surfaceDetachedFlag.get()) {
            return@withContext null
        }

        st.setDefaultBufferSize(targetSize.width, targetSize.height)
        configureTextureTransform(textureView, targetSize, displayRotation)

        val existing = previewSurface
        if (previewSurfaceTexture === st && existing != null && existing.isValid) {
            return@withContext existing
        }

        runCatching { existing?.release() }
        val newSurface = Surface(st)
        previewSurfaceTexture = st
        previewSurface = newSurface
        newSurface
    }

    private fun configureTextureTransform(
        textureView: TextureView,
        previewSize: Size,
        displayRotation: Int
    ) {
        val viewWidth = textureView.width
        val viewHeight = textureView.height
        if (viewWidth == 0 || viewHeight == 0) return

        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
            val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(
                viewHeight.toFloat() / previewSize.height.toFloat(),
                viewWidth.toFloat() / previewSize.width.toFloat()
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (displayRotation - 2)).toFloat(), centerX, centerY)
        } else if (displayRotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, centerX, centerY)
        }
        textureView.setTransform(matrix)
    }

    private fun buildPreviewRequestBuilder(
        device: CameraDevice,
        profile: CameraLensProfile,
        chars: CameraCharacteristics,
        prevSurf: Surface,
        controls: ManualControlsState,
        minimalControls: Boolean = false,
        overrideFpsRange: Range<Int>? = null,
        targetYuv: Boolean = activeTargetYuvInRepeating,
        targetRaw: Boolean = activeTargetRawInRepeating,
        lmcSceneControls: Boolean = activeLmcSceneControls
    ): CaptureRequest.Builder {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        builder.addTarget(prevSurf)
        if (targetYuv) {
            yuvReader?.surface?.takeIf { it.isValid }?.let { builder.addTarget(it) }
        }
        if (targetRaw) {
            rawReader?.surface?.takeIf { it.isValid }?.let { builder.addTarget(it) }
        }
        if (minimalControls) {
            applyMinimalControls(builder, profile, controls, overrideFpsRange)
        } else {
            applyCommonControls(builder, profile, chars, controls, overrideFpsRange)
            if (lmcSceneControls) {
                applyLmcSceneOverlay(builder, chars, controls)
            }
        }
        return builder
    }

    private fun applyLmcSceneOverlay(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        controls: ManualControlsState
    ) {
        runCatching {
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_PREVIEW)
        }
        if (!controls.isManualExposureEnabled) {
            val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: intArrayOf()
            if (CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY in sceneModes) {
                runCatching {
                    builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
                    builder.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY)
                }
            }
        }
        runCatching {
            builder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        val faceModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: intArrayOf()
        if (CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in faceModes) {
            runCatching {
                builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)
            }
        }
    }

    private fun applyMinimalControls(
        builder: CaptureRequest.Builder,
        profile: CameraLensProfile,
        controls: ManualControlsState,
        overrideFpsRange: Range<Int>? = null
    ) {
        if (overrideFpsRange != null) {
            runCatching { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, overrideFpsRange) }
        }
        if (profile.isFixedFocus) {
            runCatching { builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF) }
        } else if (controls.isManualFocusEnabled) {
            runCatching {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    controls.focusDiopters.coerceIn(0f, profile.minFocusDistance)
                )
            }
        }
        if (controls.isManualExposureEnabled) {
            runCatching {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                val clampedIso = profile.sensitivityRange?.let { controls.iso.coerceIn(it.lower, it.upper) } ?: controls.iso
                val clampedExp = profile.exposureTimeRangeNs?.let { controls.exposureTimeNs.coerceIn(it.lower, it.upper) }
                    ?: controls.exposureTimeNs
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
            }
        }
    }

    private fun applyCommonControls(
        builder: CaptureRequest.Builder,
        profile: CameraLensProfile,
        chars: CameraCharacteristics,
        controls: ManualControlsState,
        overrideFpsRange: Range<Int>? = null
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && controls.forceZslOff) {
            runCatching { builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, false) }
        }

        (overrideFpsRange ?: profile.preferredSafeFpsRange)?.let { fps ->
            runCatching { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps) }
        }

        // Apply OIS ONLY when LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION confirms hardware OIS on THIS sensor
        if (profile.supportsOis) {
            runCatching {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }
        }

        if (controls.isManualExposureEnabled) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val clampedIso = profile.sensitivityRange?.let { controls.iso.coerceIn(it.lower, it.upper) } ?: controls.iso
            val clampedExp = profile.exposureTimeRangeNs?.let { controls.exposureTimeNs.coerceIn(it.lower, it.upper) }
                ?: controls.exposureTimeNs
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            if (aeRange != null && aeRange.lower < aeRange.upper) {
                builder.set(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    controls.evCompensation.coerceIn(aeRange.lower, aeRange.upper)
                )
            }
        }

        if (profile.isFixedFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        } else if (controls.isManualFocusEnabled) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                controls.focusDiopters.coerceIn(0f, profile.minFocusDistance)
            )
        } else {
            val afMode = when {
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in profile.afModes ->
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                CameraMetadata.CONTROL_AF_MODE_AUTO in profile.afModes ->
                    CameraMetadata.CONTROL_AF_MODE_AUTO
                else -> CameraMetadata.CONTROL_AF_MODE_OFF
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        runCatching { builder.set(CaptureRequest.CONTROL_AWB_MODE, controls.awbMode) }

        if (profile.supportsFlash && controls.torchEnabled) {
            builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        } else {
            builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
        }

        val clampedZoom = controls.zoomRatio.coerceIn(1f, profile.maxDigitalZoom.coerceAtLeast(1f))
        if (clampedZoom > 1.01f) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom) }
            } else {
                val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                if (activeArray != null) {
                    val cropW = (activeArray.width() / clampedZoom).roundToInt()
                    val cropH = (activeArray.height() / clampedZoom).roundToInt()
                    val left = (activeArray.width() - cropW) / 2
                    val top = (activeArray.height() - cropH) / 2
                    builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
                }
            }
        }
    }

    private fun startRepeatingPreviewLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        profile: CameraLensProfile,
        chars: CameraCharacteristics,
        prevSurf: Surface,
        controls: ManualControlsState,
        handler: Handler,
        minimalControls: Boolean = activeMinimalControls,
        overrideFpsRange: Range<Int>? = activeFpsRange,
        targetYuv: Boolean = activeTargetYuvInRepeating,
        targetRaw: Boolean = activeTargetRawInRepeating,
        lmcSceneControls: Boolean = activeLmcSceneControls
    ) {
        val builder = buildPreviewRequestBuilder(
            device = device,
            profile = profile,
            chars = chars,
            prevSurf = prevSurf,
            controls = controls,
            minimalControls = minimalControls,
            overrideFpsRange = overrideFpsRange,
            targetYuv = targetYuv,
            targetRaw = targetRaw,
            lmcSceneControls = lmcSceneControls
        )
        session.setRepeatingRequest(
            builder.build(),
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    latestTotalResult = result
                    val count = frameCounter.incrementAndGet()
                    if (count == 1L) {
                        pendingFirstFrameSignal?.complete(true)
                        SingleLogFileWriter.logBreadcrumb(
                            "CAM2_FIRST_FRAME_OK",
                            "1ère trame reçue sur ${profile.displayShort} (ID=${profile.id})",
                            EngineMode.CAMERA2,
                            profile.id
                        )
                    }
                    if (count % 4 == 0L) {
                        val afStateStr = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
                            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "LOCKED"
                            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN,
                            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "SCAN"
                            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "UNFOCUSED"
                            else -> "AUTO"
                        }
                        val aeStateStr = when (result.get(CaptureResult.CONTROL_AE_STATE)) {
                            CaptureResult.CONTROL_AE_STATE_CONVERGED -> "CONV"
                            CaptureResult.CONTROL_AE_STATE_SEARCHING -> "SEARCH"
                            CaptureResult.CONTROL_AE_STATE_LOCKED -> "LOCK"
                            else -> "AUTO"
                        }
                        _telemetry.value = LiveTelemetry(
                            iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                            exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                            afState = afStateStr,
                            aeState = aeStateStr,
                            lensPositionDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                            frameCount = count
                        )
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    if (failure.reason != CaptureFailure.REASON_FLUSHED) {
                        CausalFailureAnalyzer.analyzeCaptureFailure(failure, profile)
                    }
                }
            },
            handler
        )
    }

    fun updateControls(controls: ManualControlsState) {
        latestControls = controls
        engineScope.launch {
            switchMutex.withLock {
                if (deviceDeadFlag.get() || surfaceDetachedFlag.get()) return@withLock
                val dev = cameraDevice ?: return@withLock
                val sess = captureSession ?: return@withLock
                val prof = currentProfile ?: return@withLock
                val chars = currentCharacteristics ?: return@withLock
                val surf = previewSurface ?: return@withLock
                if (!surf.isValid) return@withLock
                val handler = ensureHandler()
                runCatching {
                    startRepeatingPreviewLocked(dev, sess, prof, chars, surf, controls, handler, activeMinimalControls)
                }
            }
        }
    }

    fun triggerTapToFocus(normX: Float, normY: Float) {
        engineScope.launch {
            switchMutex.withLock {
                if (deviceDeadFlag.get() || surfaceDetachedFlag.get()) return@withLock
                val dev = cameraDevice ?: return@withLock
                val sess = captureSession ?: return@withLock
                val prof = currentProfile ?: return@withLock
                val chars = currentCharacteristics ?: return@withLock
                val surf = previewSurface ?: return@withLock
                if (!surf.isValid || prof.isFixedFocus || latestControls.isManualFocusEnabled) return@withLock

                val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@withLock
                val cx = (normX.coerceIn(0.05f, 0.95f) * activeRect.width()).roundToInt()
                val cy = (normY.coerceIn(0.05f, 0.95f) * activeRect.height()).roundToInt()
                val halfBox = (activeRect.width() * 0.08f).roundToInt().coerceAtLeast(60)
                val meterRect = MeteringRectangle(
                    (cx - halfBox).coerceAtLeast(0),
                    (cy - halfBox).coerceAtLeast(0),
                    (halfBox * 2).coerceAtMost(activeRect.width()),
                    (halfBox * 2).coerceAtMost(activeRect.height()),
                    MeteringRectangle.METERING_WEIGHT_MAX - 1
                )

                val handler = ensureHandler()
                runCatching {
                    val triggerBuilder = buildPreviewRequestBuilder(dev, prof, chars, surf, latestControls)
                    triggerBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meterRect))
                    triggerBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meterRect))
                    triggerBuilder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                    triggerBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    sess.capture(triggerBuilder.build(), null, handler)
                }
            }
        }
    }

    suspend fun captureStillPhoto(sensorOrientationHint: Int): Uri? = withContext(Dispatchers.IO) {
        switchMutex.withLock {
            if (deviceDeadFlag.get() || surfaceDetachedFlag.get()) return@withLock null
        val dev = cameraDevice ?: return@withLock null
        val sess = captureSession ?: return@withLock null
        val prof = currentProfile ?: return@withLock null
        val chars = currentCharacteristics ?: return@withLock null
        val jr = jpegReader
        if (jr == null) {
            val tv = activeTextureView
            if (tv == null) {
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Capture impossible sur palier sans JPEG (ID ${prof.id})",
                    symptom = "Aucun flux JPEG ni TextureView actif au palier $activeFallbackTier",
                    directCause = "La surface aperçu n'est plus disponible.",
                    engine = EngineMode.CAMERA2,
                    cameraId = prof.id
                )
                return@withLock null
            }
            SingleLogFileWriter.logBreadcrumb("CAM2_CAPTURE_PREVIEW_STILL", "Capture JPEG depuis flux aperçu (sans JPEG HAL) ID ${prof.id}", EngineMode.CAMERA2, prof.id)
            val bitmap = withContext(Dispatchers.Main) {
                runCatching { tv.bitmap }.getOrNull()
            } ?: return@withLock null
            val bytes = runCatching {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    out.toByteArray()
                }
            }.also {
                runCatching { bitmap.recycle() }
            }.getOrNull() ?: return@withLock null
            return@withLock MediaSaver.saveJpegBytes(context, bytes, prof.id, prof.displayShort)
        }

        SingleLogFileWriter.logBreadcrumb("CAM2_CAPTURE_STILL", "Déclenchement JPEG sur ID ${prof.id}", EngineMode.CAMERA2, prof.id)
        val handler = ensureHandler()
        val jpegResultDeferred = CompletableDeferred<Uri?>()

        jr.setOnImageAvailableListener({ reader ->
            runCatching {
                val img = reader.acquireLatestImage()
                if (img != null) {
                    img.use {
                        val buf = it.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        val uri = MediaSaver.saveJpegBytes(context, bytes, prof.id, prof.displayShort)
                        if (!jpegResultDeferred.isCompleted) jpegResultDeferred.complete(uri)
                    }
                } else if (!jpegResultDeferred.isCompleted) {
                    jpegResultDeferred.complete(null)
                }
            }.onFailure {
                if (!jpegResultDeferred.isCompleted) jpegResultDeferred.complete(null)
            }
        }, handler)

        val rr = rawReader
        if (rr != null && activeRawStream) {
            rr.setOnImageAvailableListener({ reader ->
                runCatching {
                    val img = reader.acquireLatestImage()
                    if (img != null) {
                        img.use { rawImg ->
                            val res = latestTotalResult
                            if (res != null) {
                                MediaSaver.saveRawDng(context, rawImg, chars, res, prof.id, prof.displayShort)
                            }
                        }
                    }
                }
            }, handler)
        }

        val template = if (prof.id.toIntOrNull() in 6..14) {
            CameraDevice.TEMPLATE_PREVIEW
        } else {
            CameraDevice.TEMPLATE_STILL_CAPTURE
        }

        runCatching {
            val capBuilder = dev.createCaptureRequest(template)
            capBuilder.addTarget(jr.surface)
            if (rr != null && activeRawStream) {
                capBuilder.addTarget(rr.surface)
            }
            if (activeMinimalControls) {
                applyMinimalControls(capBuilder, prof, latestControls, activeFpsRange)
            } else {
                applyCommonControls(capBuilder, prof, chars, latestControls)
            }
            val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val jpegOrient = if (prof.facing == CameraCharacteristics.LENS_FACING_FRONT) {
                (sensorOrient + sensorOrientationHint) % 360
            } else {
                (sensorOrient - sensorOrientationHint + 360) % 360
            }
            capBuilder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrient)

            sess.capture(
                capBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        latestTotalResult = result
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        CausalFailureAnalyzer.analyzeCaptureFailure(failure, prof)
                        if (!jpegResultDeferred.isCompleted) {
                            jpegResultDeferred.complete(null)
                        }
                    }
                },
                handler
            )
        }.onFailure { err ->
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Exception captureStillPhoto ID ${prof.id}",
                symptom = err.message ?: err.javaClass.simpleName,
                directCause = "Impossible de soumettre la requête de capture.",
                engine = EngineMode.CAMERA2,
                cameraId = prof.id
            )
            return@withLock null
        }

            withTimeoutOrNull(6000L) { jpegResultDeferred.await() }
        }
    }

    suspend fun toggleVideoRecording(
        textureView: TextureView
    ): Uri? = withContext(Dispatchers.IO) {
        switchMutex.withLock {
            val prof = currentProfile ?: return@withLock null
        val dev = cameraDevice ?: return@withLock null
        val chars = currentCharacteristics ?: return@withLock null
        val handler = ensureHandler()

        if (_isRecordingVideo.value) {
            SingleLogFileWriter.logBreadcrumb("CAM2_VIDEO_STOP", "Arrêt enregistrement vidéo ID ${prof.id}", EngineMode.CAMERA2, prof.id)
            val stopSucceeded = runCatching {
                mediaRecorder?.stop()
                true
            }.onFailure { err ->
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Arrêt MediaRecorder incomplet (ID ${prof.id})",
                    symptom = err.message ?: err.javaClass.simpleName,
                    directCause = "Enregistrement trop court ou aucune image encodée reçue.",
                    engine = EngineMode.CAMERA2,
                    cameraId = prof.id
                )
            }.getOrDefault(false)

            runCatching { mediaRecorder?.reset() }
            runCatching { mediaRecorder?.release() }
            mediaRecorder = null
            _isRecordingVideo.value = false

            val savedUri = if (stopSucceeded) {
                activeVideoFile?.let { file ->
                    MediaSaver.publishVideoToMediaStore(context, file, prof.id)
                }
            } else {
                activeVideoFile?.let { runCatching { it.delete() } }
                null
            }
            activeVideoFile = null
            if (!surfaceDetachedFlag.get() && !deviceDeadFlag.get()) {
                negotiateSessionLadderLocked(dev, prof, chars, textureView, latestControls, currentAudit, handler)
            }
            return@withLock savedUri
        }

        if (deviceDeadFlag.get() || surfaceDetachedFlag.get()) return@withLock null

        SingleLogFileWriter.logBreadcrumb("CAM2_VIDEO_START", "Démarrage enregistrement vidéo ID ${prof.id}", EngineMode.CAMERA2, prof.id)
        val videoSize = pickOptimalPreviewSize(prof.previewSizes, maxWidth = 1440)
        val outFile = MediaSaver.createTempVideoFile(context, prof.id, prof.displayShort)
        activeVideoFile = outFile

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        val prepared = runCatching {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.setVideoEncodingBitRate(12_000_000)
            recorder.setVideoFrameRate(30)
            recorder.setVideoSize(videoSize.width, videoSize.height)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            recorder.setOrientationHint(sensorOrient)
            recorder.prepare()
            true
        }.onFailure { err ->
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Échec préparation MediaRecorder ID ${prof.id}",
                symptom = err.message ?: err.javaClass.simpleName,
                directCause = "Configuration vidéo ${videoSize.width}x${videoSize.height} ou permission audio refusée.",
                engine = EngineMode.CAMERA2,
                cameraId = prof.id
            )
            runCatching { recorder.release() }
        }.getOrDefault(false)

        if (!prepared) {
            runCatching { outFile.delete() }
            activeVideoFile = null
            return@withLock null
        }
        mediaRecorder = recorder

        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        closeReadersOnlyLocked()

        val prevSurf = ensureTextureSurfaceReady(textureView, videoSize, currentDisplayRotation)
        if (prevSurf == null || !prevSurf.isValid) {
            runCatching { recorder.release() }
            mediaRecorder = null
            runCatching { outFile.delete() }
            activeVideoFile = null
            return@withLock null
        }
        val recSurf = recorder.surface

        val sessionDeferred = CompletableDeferred<CameraCaptureSession?>()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!sessionDeferred.isCompleted) {
                    sessionDeferred.complete(session)
                } else {
                    runCatching { session.close() }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runCatching { session.close() }
                if (!sessionDeferred.isCompleted) {
                    sessionDeferred.complete(null)
                }
            }
        }

        runCatching {
            @Suppress("DEPRECATION")
            dev.createCaptureSession(listOf(prevSurf, recSurf), callback, handler)
        }

        val vidSession = withTimeoutOrNull(4000L) { sessionDeferred.await() }
        if (vidSession == null || deviceDeadFlag.get() || surfaceDetachedFlag.get()) {
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Session vidéo rejetée sur ID ${prof.id}",
                symptom = "onConfigureFailed pour Preview + MediaRecorder (${videoSize.width}x${videoSize.height})",
                directCause = "Le HAL CamX n'a pas accepté le flux vidéo sur ce capteur.",
                engine = EngineMode.CAMERA2,
                cameraId = prof.id
            )
            runCatching { vidSession?.close() }
            runCatching { recorder.release() }
            mediaRecorder = null
            runCatching { outFile.delete() }
            activeVideoFile = null
            if (!surfaceDetachedFlag.get() && !deviceDeadFlag.get()) {
                negotiateSessionLadderLocked(dev, prof, chars, textureView, latestControls, currentAudit, handler)
            }
            return@withLock null
        }

        captureSession = vidSession
        val startedOk = runCatching {
            val vidReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(prevSurf)
                addTarget(recSurf)
                applyCommonControls(this, prof, chars, latestControls)
            }
            vidSession.setRepeatingRequest(vidReq.build(), null, handler)
            recorder.start()
            true
        }.onFailure { err ->
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Échec démarrage MediaRecorder ID ${prof.id}",
                symptom = "${err.javaClass.simpleName}: ${err.message}",
                directCause = "MediaRecorder.start() ou TEMPLATE_RECORD rejeté par le HAL.",
                engine = EngineMode.CAMERA2,
                cameraId = prof.id
            )
        }.getOrDefault(false)

        if (!startedOk) {
            runCatching { vidSession.stopRepeating() }
            runCatching { vidSession.close() }
            captureSession = null
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
            mediaRecorder = null
            runCatching { outFile.delete() }
            activeVideoFile = null
            _isRecordingVideo.value = false
            if (!surfaceDetachedFlag.get() && !deviceDeadFlag.get()) {
                negotiateSessionLadderLocked(dev, prof, chars, textureView, latestControls, currentAudit, handler)
            }
            return@withLock null
        }

        _isRecordingVideo.value = true
        SingleLogFileWriter.logEvent(
            severity = DiagnosticSeverity.INFO,
            title = "Enregistrement vidéo démarré (ID ${prof.id})",
            symptom = "Résolution ${videoSize.width}x${videoSize.height} @ 30fps",
            directCause = "Session TEMPLATE_RECORD active.",
            engine = EngineMode.CAMERA2,
            cameraId = prof.id
        )
        null
        }
    }

    suspend fun release() = withContext(Dispatchers.IO) {
        switchMutex.withLock {
            val prevId = currentProfile?.id
            withContext(NonCancellable) {
                closeActiveResourcesLocked()
            }
            activeTextureView = null
            previewSurfaceTexture = null
            currentProfile = null
            _sessionState.value = EngineSessionState.Idle
            if (prevId != null) {
                availabilityTracker.awaitAvailable(prevId, 1600L)
            }
        }
    }

    private suspend fun closeSessionWithTimeoutLocked(session: CameraCaptureSession): Boolean {
        val job = engineScope.launch(Dispatchers.IO) {
            runCatching { session.stopRepeating() }
            runCatching { session.close() }
        }
        return withTimeoutOrNull(1400L) {
            job.join()
            true
        } ?: false
    }

    private suspend fun closeActiveResourcesLocked(): Boolean {
        pendingFirstFrameSignal?.complete(false)
        pendingFirstFrameSignal = null

        if (_isRecordingVideo.value) {
            runCatching { mediaRecorder?.stop() }
            runCatching { mediaRecorder?.reset() }
            runCatching { mediaRecorder?.release() }
            mediaRecorder = null
            _isRecordingVideo.value = false
        }

        val sess = captureSession
        captureSession = null
        val dev = cameraDevice
        cameraDevice = null
        val closedSignal = deviceClosedSignal
        deviceClosedSignal = null

        // Run Binder close calls on a separate IO job with a strict timeout so a wedged
        // cameraserver (e.g. ID 5 ov08a10 0-frame stall) NEVER deadlocks the entire app.
        val binderCloseFinished = if (sess != null || dev != null) {
            val closeJob = engineScope.launch(Dispatchers.IO) {
                if (sess != null) {
                    runCatching { sess.stopRepeating() }
                    runCatching { sess.close() }
                }
                if (dev != null) {
                    runCatching { dev.close() }
                }
            }
            withTimeoutOrNull(1800L) {
                closeJob.join()
                true
            } ?: false
        } else true

        closeReadersOnlyLocked()

        if (!binderCloseFinished && dev != null) {
            lastBinderHangFlag.set(true)
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Blocage Binder lors de la fermeture HAL (ID ${dev.id})",
                symptom = "session.close() / dev.close() n'a pas répondu sous 1800ms",
                directCause = "cameraserver/CamX est figé sur l'objectif ID ${dev.id}; déverrouillage forcé du mutex applicatif pour éviter le gel de l'interface.",
                engine = EngineMode.CAMERA2,
                cameraId = dev.id
            )
            return false
        }

        return if (dev != null) {
            val closedInTime = if (closedSignal != null) {
                withTimeoutOrNull(1600L) { closedSignal.await() } != null
            } else true
            if (!closedInTime) {
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Fermeture lente CameraDevice (${dev.id})",
                    symptom = "Timeout 1600ms en attendant StateCallback.onClosed()",
                    directCause = "Le HAL CamX libère encore les buffers ou le capteur physique (coût 98).",
                    nestedCauses = listOf("Un échec ERROR_MAX_CAMERAS_IN_USE sur l'objectif suivant peut découler de ce retard."),
                    engine = EngineMode.CAMERA2,
                    cameraId = dev.id
                )
            }
            closedInTime
        } else true
    }

    private fun closeReadersOnlyLocked() {
        runCatching { jpegReader?.setOnImageAvailableListener(null, null) }
        runCatching { jpegReader?.close() }
        jpegReader = null
        runCatching { yuvReader?.setOnImageAvailableListener(null, null) }
        runCatching { yuvReader?.close() }
        yuvReader = null
        runCatching { rawReader?.setOnImageAvailableListener(null, null) }
        runCatching { rawReader?.close() }
        rawReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        previewSurfaceTexture = null
    }

    private fun pickOptimalPreviewSize(sizes: List<Size>, maxWidth: Int): Size {
        val candidates43 = sizes.filter {
            it.width <= maxWidth &&
                abs((it.width.toFloat() / it.height.toFloat()) - (4f / 3f)) < 0.08f
        }
        return candidates43.maxByOrNull { it.width * it.height }
            ?: sizes.firstOrNull { it.width <= maxWidth }
            ?: sizes.lastOrNull()
            ?: Size(1280, 960)
    }
}
