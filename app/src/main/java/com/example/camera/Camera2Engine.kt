package com.example.camera

import android.annotation.SuppressLint
import android.content.Context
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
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

    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var yuvAnalysisReader: ImageReader? = null
    private var detachedSurfaceTexture: SurfaceTexture? = null

    private var mediaRecorder: MediaRecorder? = null
    private var activeVideoFile: File? = null

    private var currentProfile: CameraLensProfile? = null
    private var currentCharacteristics: CameraCharacteristics? = null
    private var currentAudit: SystemHalAudit? = null
    private var latestControls: ManualControlsState = ManualControlsState()
    private var latestTotalResult: TotalCaptureResult? = null
    private var activeFpsRange: Range<Int>? = null
    private var activeFallbackTier: Int = 0
    private var activeRawStream: Boolean = false

    private val frameCounter = AtomicLong(0L)

    private val _sessionState = MutableStateFlow<EngineSessionState>(EngineSessionState.Idle)
    val sessionState: StateFlow<EngineSessionState> = _sessionState.asStateFlow()

    private val _telemetry = MutableStateFlow(LiveTelemetry())
    val telemetry: StateFlow<LiveTelemetry> = _telemetry.asStateFlow()

    private val _isRecordingVideo = MutableStateFlow(false)
    val isRecordingVideo: StateFlow<Boolean> = _isRecordingVideo.asStateFlow()

    fun getCurrentLensId(): String? = currentProfile?.id

    fun deferSurfaceTextureRelease(st: SurfaceTexture) {
        if (captureSession != null || cameraDevice != null) {
            detachedSurfaceTexture = st
        } else {
            runCatching { st.release() }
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
    ): Boolean = switchMutex.withLock {
        val prevId = currentProfile?.id ?: previouslyActiveId
        latestControls = controls
        currentAudit = audit
        SingleLogFileWriter.lastActiveEngine = EngineMode.CAMERA2
        SingleLogFileWriter.lastActiveCameraId = profile.id
        SingleLogFileWriter.lastSessionPhase = "CAM2_SWITCH_START"
        _sessionState.value = EngineSessionState.Switching(profile.id, EngineMode.CAMERA2)

        val closedCleanly = withContext(NonCancellable) {
            closeActiveResourcesLocked()
        }

        if (prevId != null && profile.resourceCost >= 98) {
            availabilityTracker.awaitAvailable(prevId, 1800L)
            delay(120)
        }
        if (!availabilityTracker.isAvailable(profile.id)) {
            availabilityTracker.awaitAvailable(profile.id, 1500L)
        }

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
            displayRotation = displayRotation,
            handler = handler
        )

        if (!success) {
            val event = SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Tous les paliers de session ont échoué sur ID ${profile.id}",
                symptom = "Échec des paliers 0..3 sur ${profile.displayName} (${profile.sensorName})",
                directCause = "Aucune combinaison de surfaces acceptée par le HAL CamX.",
                nestedCauses = listOf(
                    "Vérifiez les détails des paliers précédents dans ce log.",
                    "Si le capteur est bloqué au niveau HAL, tentez une capture root 'dumpsys media.camera' et basculez sur CameraX."
                ),
                engine = EngineMode.CAMERA2,
                cameraId = profile.id
            )
            withContext(NonCancellable) { closeActiveResourcesLocked() }
            _sessionState.value = EngineSessionState.Failed(profile.id, EngineMode.CAMERA2, event)
        }
        success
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
        displayRotation: Int,
        handler: Handler
    ): Boolean {
        var device = initialDevice
        val wantsRaw = controls.captureRawIfSupported && profile.hasRawCapability && profile.rawSizes.isNotEmpty()
        if (controls.captureRawIfSupported && !profile.hasRawCapability) {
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

        val fullPreview = pickOptimalPreviewSize(profile.previewSizes, maxWidth = 1920)
        val safePreview = pickOptimalPreviewSize(profile.previewSizes, maxWidth = 1440)
        val tinyPreview = pickOptimalPreviewSize(profile.previewSizes, maxWidth = 1280)
        val maxJpeg = profile.jpegSizes.firstOrNull() ?: fullPreview
        val safeJpeg = profile.jpegSizes.firstOrNull { it.width <= 2592 } ?: maxJpeg
        val yuvSize = profile.yuvSizes.firstOrNull { it.width <= 640 && it.height <= 480 }
            ?: profile.yuvSizes.lastOrNull()
            ?: Size(640, 480)

        data class TierSpec(
            val tier: Int,
            val desc: String,
            val previewSize: Size,
            val jpegSize: Size?,
            val includeYuv: Boolean,
            val includeRaw: Boolean
        )

        val tiers = listOf(
            TierSpec(0, "Preview+YUV+JPEG" + if (wantsRaw) "+RAW" else "", fullPreview, maxJpeg, includeYuv = true, includeRaw = wantsRaw),
            TierSpec(1, "Preview+JPEG", fullPreview, maxJpeg, includeYuv = false, includeRaw = false),
            TierSpec(2, "Safe4:3_Preview+JPEG", safePreview, safeJpeg, includeYuv = false, includeRaw = false),
            TierSpec(3, "PreviewOnly_Diag", tinyPreview, null, includeYuv = false, includeRaw = false)
        )

        for (spec in tiers) {
            // If the previous tier's Broken pipe / ERROR_CAMERA_DEVICE killed the CameraDevice, reopen it fresh!
            if (deviceDeadFlag.get()) {
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Réouverture fraîche CameraDevice ID ${profile.id} avant Palier ${spec.tier}",
                    symptom = "Le CameraDevice précédent a été fermé par le HAL lors du palier antérieur.",
                    directCause = "Évite d'appeler createCaptureSession sur un descripteur fermé (IllegalStateException).",
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                withContext(NonCancellable) { closeActiveResourcesLocked() }
                availabilityTracker.awaitAvailable(profile.id, 1500L)
                delay(350)
                val reopened = openSingleAttemptLocked(profile, audit, profile.id, true, handler).first
                if (reopened == null) {
                    return false
                }
                device = reopened
            }

            SingleLogFileWriter.lastSessionPhase = "CAM2_SESSION_TIER_${spec.tier}"
            closeReadersOnlyLocked()

            val st = textureView.surfaceTexture
            if (st == null || !textureView.isAvailable) {
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "SurfaceTexture indisponible",
                    symptom = "TextureView.surfaceTexture indisponible lors de la configuration ID ${profile.id}",
                    directCause = "La vue aperçu a été détachée pendant la négociation.",
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                return false
            }

            st.setDefaultBufferSize(spec.previewSize.width, spec.previewSize.height)
            val prevSurf = Surface(st)
            previewSurface = prevSurf

            val surfaces = mutableListOf<Surface>(prevSurf)
            if (spec.jpegSize != null) {
                val jr = ImageReader.newInstance(spec.jpegSize.width, spec.jpegSize.height, ImageFormat.JPEG, 2)
                jpegReader = jr
                surfaces.add(jr.surface)
            }
            if (spec.includeYuv) {
                val yr = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 2)
                yr.setOnImageAvailableListener({ reader ->
                    runCatching { reader.acquireLatestImage()?.close() }
                }, handler)
                yuvAnalysisReader = yr
                surfaces.add(yr.surface)
            }
            if (spec.includeRaw && profile.rawSizes.isNotEmpty()) {
                val rawSz = profile.rawSizes.first()
                val rr = ImageReader.newInstance(rawSz.width, rawSz.height, ImageFormat.RAW_SENSOR, 2)
                rawReader = rr
                surfaces.add(rr.surface)
            }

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
                    CausalFailureAnalyzer.analyzeSessionConfigureFailed(
                        profile = profile,
                        tierIndex = spec.tier,
                        surfaceSummary = spec.desc,
                        fpsRange = profile.preferredSafeFpsRange?.toString() ?: "default",
                        zslEnabled = !controls.forceZslOff,
                        rawRequested = spec.includeRaw,
                        audit = audit
                    )
                    runCatching { session.close() }
                    if (!sessionDeferred.isCompleted) {
                        sessionDeferred.complete(null)
                    }
                }
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val outputConfigs = surfaces.map { OutputConfiguration(it) }
                    val sessionConfig = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        outputConfigs,
                        Dispatchers.Default.asExecutor(),
                        callback
                    )
                    val initialReq = buildPreviewRequestBuilder(device, profile, chars, prevSurf, controls)
                    sessionConfig.sessionParameters = initialReq.build()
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

            val session = withTimeoutOrNull(4000L) { sessionDeferred.await() }
            if (session != null && !deviceDeadFlag.get()) {
                captureSession = session
                activeFpsRange = profile.preferredSafeFpsRange
                activeFallbackTier = spec.tier
                activeRawStream = spec.includeRaw

                textureView.post {
                    runCatching {
                        applyPreviewTransform(
                            textureView = textureView,
                            previewSize = spec.previewSize,
                            displayRotation = displayRotation
                        )
                    }
                }

                val started = runCatching {
                    startRepeatingPreviewLocked(device, session, profile, chars, prevSurf, controls, handler)
                    true
                }.onFailure { err ->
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
                    runCatching { session.close() }
                    captureSession = null
                    continue
                }

                val info = SessionActiveInfo(
                    lensId = profile.id,
                    engine = EngineMode.CAMERA2,
                    fallbackTier = spec.tier,
                    activeSurfaceDesc = spec.desc,
                    previewSize = spec.previewSize,
                    jpegSize = spec.jpegSize,
                    activeFpsRange = profile.preferredSafeFpsRange,
                    rawActive = spec.includeRaw,
                    oisActive = profile.supportsOis
                )
                _sessionState.value = EngineSessionState.Active(info)
                SingleLogFileWriter.lastSessionPhase = "CAM2_STREAMING_TIER_${spec.tier}"
                SingleLogFileWriter.logEvent(
                    severity = if (spec.tier == 0) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN,
                    title = "Session Camera2 active sur ${profile.displayShort} (ID ${profile.id})",
                    symptom = "Streaming démarré au palier ${spec.tier} [${spec.desc}] Preview=${spec.previewSize.width}x${spec.previewSize.height}",
                    directCause = if (spec.tier == 0) "Configuration nominale acceptée par le HAL." else "Flux récupéré via palier de repli ${spec.tier}.",
                    nestedCauses = if (spec.tier > 0) listOf("Les paliers précédents ont échoué (voir événements antérieurs).") else emptyList(),
                    engine = EngineMode.CAMERA2,
                    cameraId = profile.id
                )
                return true
            }
        }
        return false
    }

    private fun buildPreviewRequestBuilder(
        device: CameraDevice,
        profile: CameraLensProfile,
        chars: CameraCharacteristics,
        prevSurf: Surface,
        controls: ManualControlsState
    ): CaptureRequest.Builder {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        builder.addTarget(prevSurf)
        applyCommonControls(builder, profile, chars, controls)
        return builder
    }

    private fun applyCommonControls(
        builder: CaptureRequest.Builder,
        profile: CameraLensProfile,
        chars: CameraCharacteristics,
        controls: ManualControlsState
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && controls.forceZslOff) {
            runCatching { builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, false) }
        }

        profile.preferredSafeFpsRange?.let { fps ->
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
        handler: Handler
    ) {
        val builder = buildPreviewRequestBuilder(device, profile, chars, prevSurf, controls)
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
                if (deviceDeadFlag.get()) return@withLock
                val dev = cameraDevice ?: return@withLock
                val sess = captureSession ?: return@withLock
                val prof = currentProfile ?: return@withLock
                val chars = currentCharacteristics ?: return@withLock
                val surf = previewSurface ?: return@withLock
                if (!surf.isValid) return@withLock
                val handler = ensureHandler()
                runCatching {
                    startRepeatingPreviewLocked(dev, sess, prof, chars, surf, controls, handler)
                }
            }
        }
    }

    fun triggerTapToFocus(normX: Float, normY: Float) {
        engineScope.launch {
            switchMutex.withLock {
                if (deviceDeadFlag.get()) return@withLock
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

    suspend fun captureStillPhoto(sensorOrientationHint: Int): Uri? = switchMutex.withLock {
        if (deviceDeadFlag.get()) return@withLock null
        val dev = cameraDevice ?: return@withLock null
        val sess = captureSession ?: return@withLock null
        val prof = currentProfile ?: return@withLock null
        val chars = currentCharacteristics ?: return@withLock null
        val jr = jpegReader
        if (jr == null) {
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.WARN,
                title = "Capture impossible sur palier PreviewOnly (ID ${prof.id})",
                symptom = "Aucun flux JPEG disponible au palier $activeFallbackTier",
                directCause = "Le capteur a été ouvert uniquement en mode diagnostic Aperçu seul.",
                engine = EngineMode.CAMERA2,
                cameraId = prof.id
            )
            return@withLock null
        }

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
            applyCommonControls(capBuilder, prof, chars, latestControls)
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

    suspend fun toggleVideoRecording(
        textureView: TextureView,
        displayRotation: Int
    ): Uri? = switchMutex.withLock {
        val prof = currentProfile ?: return@withLock null
        val dev = cameraDevice ?: return@withLock null
        val chars = currentCharacteristics ?: return@withLock null
        val handler = ensureHandler()

        if (_isRecordingVideo.value) {
            runCatching { mediaRecorder?.stop() }
            runCatching { mediaRecorder?.reset() }
            runCatching { mediaRecorder?.release() }
            mediaRecorder = null
            _isRecordingVideo.value = false

            val savedUri = activeVideoFile?.let { file ->
                MediaSaver.publishVideoToMediaStore(context, file, prof.id)
            }
            activeVideoFile = null
            negotiateSessionLadderLocked(dev, prof, chars, textureView, latestControls, currentAudit, displayRotation, handler)
            return@withLock savedUri
        }

        val videoSize = pickOptimalPreviewSize(prof.previewSizes, maxWidth = 1920)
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

        if (!prepared) return@withLock null
        mediaRecorder = recorder

        runCatching { captureSession?.close() }
        captureSession = null
        val st = textureView.surfaceTexture ?: return@withLock null
        st.setDefaultBufferSize(videoSize.width, videoSize.height)
        val prevSurf = Surface(st)
        previewSurface = prevSurf
        val recSurf = recorder.surface

        val sessionDeferred = CompletableDeferred<CameraCaptureSession?>()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                sessionDeferred.complete(session)
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                sessionDeferred.complete(null)
            }
        }

        runCatching {
            @Suppress("DEPRECATION")
            dev.createCaptureSession(listOf(prevSurf, recSurf), callback, handler)
        }

        val vidSession = withTimeoutOrNull(4000L) { sessionDeferred.await() }
        if (vidSession == null) {
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.ERROR,
                title = "Session vidéo rejetée sur ID ${prof.id}",
                symptom = "onConfigureFailed pour Preview + MediaRecorder (${videoSize.width}x${videoSize.height})",
                directCause = "Le HAL CamX n'a pas accepté le flux vidéo sur ce capteur.",
                engine = EngineMode.CAMERA2,
                cameraId = prof.id
            )
            runCatching { recorder.release() }
            mediaRecorder = null
            negotiateSessionLadderLocked(dev, prof, chars, textureView, latestControls, currentAudit, displayRotation, handler)
            return@withLock null
        }

        captureSession = vidSession
        val vidReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(prevSurf)
            addTarget(recSurf)
            applyCommonControls(this, prof, chars, latestControls)
        }
        vidSession.setRepeatingRequest(vidReq.build(), null, handler)
        recorder.start()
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

    suspend fun release() = switchMutex.withLock {
        val prevId = currentProfile?.id
        withContext(NonCancellable) {
            closeActiveResourcesLocked()
        }
        currentProfile = null
        _sessionState.value = EngineSessionState.Idle
        if (prevId != null) {
            availabilityTracker.awaitAvailable(prevId, 1600L)
        }
    }

    private suspend fun closeActiveResourcesLocked(): Boolean {
        if (_isRecordingVideo.value) {
            runCatching { mediaRecorder?.stop() }
            runCatching { mediaRecorder?.release() }
            mediaRecorder = null
            _isRecordingVideo.value = false
        }

        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.abortCaptures() }
        runCatching { captureSession?.close() }
        captureSession = null

        closeReadersOnlyLocked()

        val dev = cameraDevice
        cameraDevice = null
        val closedSignal = deviceClosedSignal
        deviceClosedSignal = null

        val result = if (dev != null) {
            runCatching { dev.close() }
            val closedInTime = if (closedSignal != null) {
                withTimeoutOrNull(2500L) { closedSignal.await() } != null
            } else true
            if (!closedInTime) {
                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.WARN,
                    title = "Fermeture lente CameraDevice (${dev.id})",
                    symptom = "Timeout 2500ms en attendant StateCallback.onClosed()",
                    directCause = "Le HAL CamX libère encore les buffers ou le capteur physique (coût 98).",
                    nestedCauses = listOf("Un échec ERROR_MAX_CAMERAS_IN_USE sur l'objectif suivant peut découler de ce retard."),
                    engine = EngineMode.CAMERA2,
                    cameraId = dev.id
                )
            }
            closedInTime
        } else true

        detachedSurfaceTexture?.let { st ->
            runCatching { st.release() }
            detachedSurfaceTexture = null
        }
        return result
    }

    private fun closeReadersOnlyLocked() {
        runCatching { jpegReader?.close() }
        jpegReader = null
        runCatching { rawReader?.close() }
        rawReader = null
        runCatching { yuvAnalysisReader?.close() }
        yuvAnalysisReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
    }

    private fun pickOptimalPreviewSize(sizes: List<Size>, maxWidth: Int): Size {
        val candidates43 = sizes.filter {
            it.width <= maxWidth &&
                kotlin.math.abs((it.width.toFloat() / it.height.toFloat()) - (4f / 3f)) < 0.08f
        }
        return candidates43.maxByOrNull { it.width * it.height }
            ?: sizes.firstOrNull { it.width <= maxWidth }
            ?: sizes.lastOrNull()
            ?: Size(1280, 960)
    }

    private fun applyPreviewTransform(
        textureView: TextureView,
        previewSize: Size,
        displayRotation: Int
    ) {
        val viewWidth = textureView.width.toFloat()
        val viewHeight = textureView.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth, viewHeight)
        val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(viewHeight / previewSize.height, viewWidth / previewSize.width)
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (displayRotation - 2)).toFloat(), centerX, centerY)
        } else {
            val bufAspect = previewSize.height.toFloat() / previewSize.width.toFloat()
            val targetW = viewWidth
            val targetH = targetW / bufAspect
            val scaleX = targetW / viewWidth
            val scaleY = targetH / viewHeight
            matrix.setScale(scaleX, scaleY, centerX, centerY)
            if (displayRotation == Surface.ROTATION_180) {
                matrix.postRotate(180f, centerX, centerY)
            }
        }
        textureView.setTransform(matrix)
    }
}
