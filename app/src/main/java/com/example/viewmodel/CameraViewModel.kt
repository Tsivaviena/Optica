package com.example.viewmodel

import android.app.Application
import android.view.Surface
import android.view.TextureView
import androidx.camera.view.PreviewView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.example.ai.AiAnalysisUiState
import com.example.ai.HalAiAnalyzerRepository
import com.example.camera.Camera2Engine
import com.example.camera.CameraHalAvailabilityTracker
import com.example.camera.CameraXEngine
import com.example.camera.EngineSessionState
import com.example.camera.LiveTelemetry
import com.example.camera.ManualControlsState
import com.example.diagnostics.CameraLensProfile
import com.example.diagnostics.DiagnosticEvent
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EngineMode
import com.example.diagnostics.LensTestBadge
import com.example.diagnostics.LogStorageStatus
import com.example.diagnostics.RootHalProbe
import com.example.diagnostics.SingleLogFileWriter
import com.example.diagnostics.SystemHalAudit
import com.example.diagnostics.TucanaLensProfiler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class OpticaScreen {
    CAMERA,
    DIAGNOSTICS
}

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val availabilityTracker = CameraHalAvailabilityTracker(appContext)
    private val camera2Engine = Camera2Engine(appContext, availabilityTracker)
    private val cameraXEngine = CameraXEngine(appContext, availabilityTracker)
    private val aiRepository = HalAiAnalyzerRepository()

    private val engineOpMutex = Mutex()
    private val desiredRequestVersion = AtomicLong(0L)
    private var activeEngineJob: Job? = null
    private val autoFallbackAttemptedLensIds = mutableSetOf<String>()
    private val failedSessionKeys = mutableSetOf<String>()
    private val isCapturingPhoto = AtomicBoolean(false)

    private fun cancelPendingEngineWork(): Long {
        val version = desiredRequestVersion.incrementAndGet()
        activeEngineJob?.cancel()
        return version
    }

    private val _currentScreen = MutableStateFlow(OpticaScreen.CAMERA)
    val currentScreen: StateFlow<OpticaScreen> = _currentScreen.asStateFlow()

    private val _lenses = MutableStateFlow<List<CameraLensProfile>>(emptyList())
    val lenses: StateFlow<List<CameraLensProfile>> = _lenses.asStateFlow()

    private val _selectedLensId = MutableStateFlow("0")
    val selectedLensId: StateFlow<String> = _selectedLensId.asStateFlow()

    private val _engineMode = MutableStateFlow(EngineMode.CAMERA2)
    val engineMode: StateFlow<EngineMode> = _engineMode.asStateFlow()

    private val _controls = MutableStateFlow(ManualControlsState())
    val controls: StateFlow<ManualControlsState> = _controls.asStateFlow()

    private val _lensBadges = MutableStateFlow<Map<String, LensTestBadge>>(emptyMap())
    val lensBadges: StateFlow<Map<String, LensTestBadge>> = _lensBadges.asStateFlow()

    private val _systemAudit = MutableStateFlow<SystemHalAudit?>(null)
    val systemAudit: StateFlow<SystemHalAudit?> = _systemAudit.asStateFlow()

    private val _aiState = MutableStateFlow<AiAnalysisUiState>(AiAnalysisUiState.Idle)
    val aiState: StateFlow<AiAnalysisUiState> = _aiState.asStateFlow()

    private val _isProPanelVisible = MutableStateFlow(false)
    val isProPanelVisible: StateFlow<Boolean> = _isProPanelVisible.asStateFlow()

    private val _isLensMatrixVisible = MutableStateFlow(false)
    val isLensMatrixVisible: StateFlow<Boolean> = _isLensMatrixVisible.asStateFlow()

    private val _isGridEnabled = MutableStateFlow(true)
    val isGridEnabled: StateFlow<Boolean> = _isGridEnabled.asStateFlow()

    private val _statusToast = MutableStateFlow<String?>(null)
    val statusToast: StateFlow<String?> = _statusToast.asStateFlow()

    private val _isSweepingAll = MutableStateFlow(false)
    val isSweepingAll: StateFlow<Boolean> = _isSweepingAll.asStateFlow()

    private val _isCapturingHalDump = MutableStateFlow(false)
    val isCapturingHalDump: StateFlow<Boolean> = _isCapturingHalDump.asStateFlow()

    private val _logPreviewText = MutableStateFlow("")
    val logPreviewText: StateFlow<String> = _logPreviewText.asStateFlow()

    val events: StateFlow<List<DiagnosticEvent>> = SingleLogFileWriter.events
    val storageStatus: StateFlow<LogStorageStatus> = SingleLogFileWriter.storageStatus
    val telemetry: StateFlow<LiveTelemetry> = camera2Engine.telemetry
    val isRecordingVideo: StateFlow<Boolean> = camera2Engine.isRecordingVideo

    val sessionState: StateFlow<EngineSessionState> = combine(
        _engineMode,
        camera2Engine.sessionState,
        cameraXEngine.sessionState
    ) { mode, s2, sx ->
        if (mode == EngineMode.CAMERA2) s2 else sx
    }.stateIn(viewModelScope, SharingStarted.Eagerly, EngineSessionState.Idle)

    private var boundTextureView: TextureView? = null
    private var boundPreviewView: PreviewView? = null
    private var boundLifecycleOwner: LifecycleOwner? = null
    private var displayRotation: Int = Surface.ROTATION_0

    private var aiJob: Job? = null
    private var hasInitializedHardware = false

    fun initializeHardwareInventoryIfNeeded() {
        if (hasInitializedHardware) return
        hasInitializedHardware = true
        viewModelScope.launch(Dispatchers.IO) {
            SingleLogFileWriter.refreshDestination(appContext)
            val audit = RootHalProbe.collectSystemHalAudit(appContext)
            _systemAudit.value = audit

            SingleLogFileWriter.logEvent(
                severity = if (audit.isPackageWhitelisted) DiagnosticSeverity.INFO else DiagnosticSeverity.WARN,
                title = "Audit Whitelist Aux & Props Tucana",
                symptom = "Package=${audit.packageName} | Whitelist=${audit.isPackageWhitelisted} | Root=${audit.isRootAvailable}",
                directCause = if (audit.isPackageWhitelisted) {
                    "Package autorisé dans vendor.camera.aux.packagelist (${audit.auxPackageList})."
                } else {
                    "ATTENTION: Package absent de vendor.camera.aux.packagelist (${audit.auxPackageList})!"
                },
                nestedCauses = listOf(
                    "camera.disable_zsl_mode=${audit.disableZslProp}",
                    "ro.mist.camera=${audit.mistCameraProp}",
                    "ro.product.device=${audit.productDevice}"
                ),
                engine = null,
                cameraId = null
            )

            if (SingleLogFileWriter.events.value.any { it.severity == DiagnosticSeverity.FATAL }) {
                val crashLogcat = RootHalProbe.captureCrashBufferSync(lines = 80)
                if (crashLogcat.isNotBlank()) {
                    SingleLogFileWriter.appendRawSection("PREVIOUS_SESSION_CRASH_LOGCAT", crashLogcat)
                }
            }

            val discovered = TucanaLensProfiler.discoverAllLenses(appContext)
            _lenses.value = discovered
            val initialId = discovered.firstOrNull { it.id == "0" }?.id
                ?: discovered.firstOrNull()?.id
                ?: "0"
            _selectedLensId.value = initialId
            refreshLogPreviewText()

            withContext(Dispatchers.Main) {
                if (_currentScreen.value == OpticaScreen.CAMERA) {
                    scheduleOpenSelectedLens(onlyIfNotActive = true)
                }
            }
        }
    }

    fun refreshStorageAfterPermissionChange() {
        viewModelScope.launch(Dispatchers.IO) {
            SingleLogFileWriter.refreshDestination(appContext)
            refreshLogPreviewText()
        }
    }

    fun detachCamera2TextureView(textureView: TextureView) {
        camera2Engine.onTextureDestroyedBlocking(textureView)
        if (boundTextureView === textureView) {
            boundTextureView = null
            if (_engineMode.value == EngineMode.CAMERA2) {
                cancelPendingEngineWork()
                activeEngineJob = viewModelScope.launch(Dispatchers.IO) {
                    engineOpMutex.withLock {
                        if (boundTextureView == null && _engineMode.value == EngineMode.CAMERA2) {
                            camera2Engine.release()
                        }
                    }
                }
            }
        }
    }

    fun attachCamera2TextureView(textureView: TextureView, rotation: Int) {
        if (!textureView.isAvailable) return
        val viewChanged = boundTextureView !== textureView
        boundTextureView = textureView
        displayRotation = rotation
        if (!viewChanged &&
            _engineMode.value == EngineMode.CAMERA2 &&
            (camera2Engine.sessionState.value is EngineSessionState.Active ||
                camera2Engine.sessionState.value is EngineSessionState.Switching)
        ) {
            return
        }
        if (_engineMode.value == EngineMode.CAMERA2 &&
            _currentScreen.value == OpticaScreen.CAMERA &&
            _lenses.value.isNotEmpty()
        ) {
            scheduleOpenSelectedLens(onlyIfNotActive = true)
        }
    }

    fun attachCameraXView(previewView: PreviewView, lifecycleOwner: LifecycleOwner) {
        boundPreviewView = previewView
        boundLifecycleOwner = lifecycleOwner
        if (_engineMode.value == EngineMode.CAMERAX &&
            _currentScreen.value == OpticaScreen.CAMERA &&
            _lenses.value.isNotEmpty()
        ) {
            scheduleOpenSelectedLens(onlyIfNotActive = true)
        }
    }

    fun selectLens(lensId: String) {
        if (_isSweepingAll.value) return
        val activeState = sessionState.value
        if (_selectedLensId.value == lensId &&
            activeState is EngineSessionState.Active &&
            activeState.info.lensId == lensId
        ) {
            return
        }
        autoFallbackAttemptedLensIds.remove(lensId)
        failedSessionKeys.remove("${_engineMode.value.name}:$lensId")
        SingleLogFileWriter.logBreadcrumb("UI_SELECT_LENS", "Sélection objectif ID=$lensId", _engineMode.value, lensId)
        _selectedLensId.value = lensId
        val profile = _lenses.value.firstOrNull { it.id == lensId }
        _controls.value = _controls.value.copy(
            zoomRatio = 1f,
            captureRawIfSupported = _controls.value.captureRawIfSupported && (profile?.hasRawCapability == true),
            torchEnabled = false
        )
        scheduleOpenSelectedLens(onlyIfNotActive = false)
    }

    fun toggleEngineMode(targetMode: EngineMode? = null) {
        if (_isSweepingAll.value) return
        val next = targetMode ?: if (_engineMode.value == EngineMode.CAMERA2) EngineMode.CAMERAX else EngineMode.CAMERA2
        if (next == _engineMode.value) return

        val lensIdSnapshot = _selectedLensId.value
        autoFallbackAttemptedLensIds.remove(lensIdSnapshot)
        failedSessionKeys.remove("${next.name}:$lensIdSnapshot")
        SingleLogFileWriter.logBreadcrumb("UI_SWITCH_ENGINE", "Bascule moteur vers ${next.shortLabel}", next, lensIdSnapshot)
        val targetVersion = cancelPendingEngineWork()
        activeEngineJob = viewModelScope.launch(Dispatchers.IO) {
            engineOpMutex.withLock {
                if (desiredRequestVersion.get() != targetVersion) return@withLock

                val lensId = _selectedLensId.value
                if (next == EngineMode.CAMERAX && !cameraXEngine.isCameraAvailableInCameraX(lensId)) {
                    SingleLogFileWriter.logEvent(
                        severity = DiagnosticSeverity.WARN,
                        title = "Bascule CAMX bloquée sur capteur masqué ID $lensId",
                        symptom = "ID $lensId absent de CameraX availableCameraInfos",
                        directCause = "Sur Tucana, les capteurs auxiliaires cachés ne sont accessibles qu'en Camera2.",
                        remediation = "Maintien en mode CAM2 pour cet objectif.",
                        engine = EngineMode.CAMERAX,
                        cameraId = lensId
                    )
                    _statusToast.value = "ID $lensId masqué pour CameraX — conservé en CAM2"
                    return@withLock
                }

                // Always release the outgoing engine BEFORE changing _engineMode so Compose never
                // tears down TextureView or PreviewView while a HAL stream is still running.
                if (_engineMode.value == EngineMode.CAMERA2) {
                    camera2Engine.release()
                    boundTextureView = null
                } else {
                    cameraXEngine.release()
                    boundPreviewView = null
                }

                SingleLogFileWriter.logEvent(
                    severity = DiagnosticSeverity.INFO,
                    title = "Bascule Moteur -> ${next.shortLabel}",
                    symptom = "Changement de moteur sur l'objectif ID $lensId",
                    directCause = "Action utilisateur pour comparer Camera2 vs CameraX.",
                    engine = next,
                    cameraId = lensId
                )
                _engineMode.value = next
            }
        }
    }

    fun openSelectedLens() {
        val currentId = _selectedLensId.value
        autoFallbackAttemptedLensIds.remove(currentId)
        failedSessionKeys.remove("${_engineMode.value.name}:$currentId")
        scheduleOpenSelectedLens(onlyIfNotActive = false)
    }

    fun resumeCameraIfNeeded() {
        if (_currentScreen.value == OpticaScreen.CAMERA && _lenses.value.isNotEmpty()) {
            scheduleOpenSelectedLens(onlyIfNotActive = true)
        }
    }

    private fun scheduleOpenSelectedLens(onlyIfNotActive: Boolean) {
        if (_isSweepingAll.value) return
        val targetVersion = cancelPendingEngineWork()
        activeEngineJob = viewModelScope.launch(Dispatchers.IO) {
            engineOpMutex.withLock {
                if (desiredRequestVersion.get() != targetVersion) return@withLock
                performOpenCurrentSelectionLocked(onlyIfNotActive = onlyIfNotActive)
            }
        }
    }

    private suspend fun performOpenCurrentSelectionLocked(onlyIfNotActive: Boolean) {
        if (_currentScreen.value != OpticaScreen.CAMERA) return
        val profile = _lenses.value.firstOrNull { it.id == _selectedLensId.value } ?: return
        val mode = _engineMode.value

        val sessionKey = "${mode.name}:${profile.id}"
        if (onlyIfNotActive) {
            val currentState = if (mode == EngineMode.CAMERA2) {
                camera2Engine.sessionState.value
            } else {
                cameraXEngine.sessionState.value
            }
            if (sessionKey in failedSessionKeys ||
                (currentState is EngineSessionState.Active && currentState.info.lensId == profile.id) ||
                (currentState is EngineSessionState.Failed && currentState.lensId == profile.id)
            ) {
                return
            }
        }

        if (mode == EngineMode.CAMERAX && !cameraXEngine.isCameraAvailableInCameraX(profile.id)) {
            val prevCamXId = cameraXEngine.getCurrentLensId()
            cameraXEngine.release()
            boundPreviewView = null
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.INFO,
                title = "Bascule auto CAMX -> CAM2 sur ID ${profile.id}",
                symptom = "Capteur ${profile.displayShort} (ID ${profile.id}) non exposé à CameraX.",
                directCause = "HAL CamX Tucana n'expose ce capteur aux qu'aux appels directs Camera2.",
                nestedCauses = listOfNotNull(prevCamXId?.let { "Capteur CameraX précédent ID $it libéré proprement." }),
                engine = EngineMode.CAMERA2,
                cameraId = profile.id
            )
            _statusToast.value = "ID ${profile.id} (${profile.displayShort}) masqué pour CameraX → bascule CAM2"
            _engineMode.value = EngineMode.CAMERA2
            return
        }

        updateBadge(profile.id, LensTestBadge.PROBING)
        val success: Boolean = if (mode == EngineMode.CAMERA2) {
            val prevCamXId = cameraXEngine.getCurrentLensId()
            if (prevCamXId != null) {
                cameraXEngine.release()
                boundPreviewView = null
            }
            val tv = boundTextureView
            if (tv == null || !tv.isAvailable) {
                false
            } else {
                camera2Engine.openLens(
                    profile = profile,
                    textureView = tv,
                    controls = _controls.value,
                    audit = _systemAudit.value,
                    displayRotation = displayRotation,
                    previouslyActiveId = prevCamXId
                )
            }
        } else {
            val prevCam2Id = camera2Engine.getCurrentLensId()
            if (prevCam2Id != null) {
                camera2Engine.release()
                boundTextureView = null
            }
            val pv = boundPreviewView
            val lo = boundLifecycleOwner
            if (pv == null || lo == null) {
                false
            } else {
                cameraXEngine.openLens(
                    profile = profile,
                    previewView = pv,
                    lifecycleOwner = lo,
                    controls = _controls.value,
                    previouslyActiveId = prevCam2Id
                )
            }
        }

        val isPeriscopeTele = (profile.id == "5") || (profile.roleId == 23)
        if (success) {
            failedSessionKeys.remove(sessionKey)
            val activeState = if (mode == EngineMode.CAMERA2) camera2Engine.sessionState.value else cameraXEngine.sessionState.value
            val badge = if (activeState is EngineSessionState.Active && activeState.info.fallbackTier > 0) {
                LensTestBadge.FALLBACK_ACTIVE
            } else {
                LensTestBadge.WORKING
            }
            updateBadge(profile.id, badge)
        } else if (mode == EngineMode.CAMERA2 &&
            !isPeriscopeTele &&
            !camera2Engine.didLastCloseHangBinder() &&
            boundTextureView?.isAvailable == true &&
            desiredRequestVersion.get() != 0L &&
            profile.id !in autoFallbackAttemptedLensIds &&
            cameraXEngine.isCameraAvailableInCameraX(profile.id)
        ) {
            autoFallbackAttemptedLensIds.add(profile.id)
            SingleLogFileWriter.logEvent(
                severity = DiagnosticSeverity.WARN,
                title = "Bascule auto CAM2 -> CAMX sur ID ${profile.id}",
                symptom = "Camera2 n'a reçu aucune trame exploitable sur ${profile.displayShort} (ID ${profile.id}).",
                directCause = "Tentative unique de récupération via CameraX qui gère son propre graphe de surfaces.",
                engine = EngineMode.CAMERAX,
                cameraId = profile.id
            )
            camera2Engine.release()
            boundTextureView = null
            _statusToast.value = "CAM2 bloqué sur ID ${profile.id} → bascule auto CAMX"
            _engineMode.value = EngineMode.CAMERAX
        } else if ((mode == EngineMode.CAMERA2 && boundTextureView?.isAvailable == true) ||
            (mode == EngineMode.CAMERAX && boundPreviewView != null)
        ) {
            failedSessionKeys.add(sessionKey)
            updateBadge(profile.id, LensTestBadge.FAILED)
        }
    }

    fun runAllLensesDiagnosticSweep() {
        if (_isSweepingAll.value) return
        val allLenses = _lenses.value
        if (allLenses.isEmpty()) return

        SingleLogFileWriter.logBreadcrumb("UI_SWEEP_ALL", "Lancement test séquentiel multi-objectifs", _engineMode.value, _selectedLensId.value)
        // Put ID 5 last so a vendor stall on ov08a10 never poisons healthy lenses (0, 2, 3, 4, 1)
        val priorityIds = listOf("0", "2", "3", "4", "1", "5")
        val targets = priorityIds.mapNotNull { pid -> allLenses.firstOrNull { it.id == pid } }
            .ifEmpty { allLenses.take(6) }
        val originalId = _selectedLensId.value

        cancelPendingEngineWork()
        activeEngineJob = viewModelScope.launch(Dispatchers.IO) {
            engineOpMutex.withLock {
                _isSweepingAll.value = true
                var lastWorkingId: String? = null
                try {
                    val mode = _engineMode.value
                    SingleLogFileWriter.appendRawSection(
                        "SWEEP_MULTI_OBJECTIFS_${mode.shortLabel}",
                        "Démarrage du test séquentiel sur ${targets.size} objectifs (${targets.joinToString { "${it.displayShort}(${it.id})" }})"
                    )

                    val summaryLines = mutableListOf<String>()
                    for (lens in targets) {
                        if (_currentScreen.value != OpticaScreen.CAMERA) break
                        _selectedLensId.value = lens.id
                        updateBadge(lens.id, LensTestBadge.PROBING)

                        val ok = if (mode == EngineMode.CAMERA2) {
                            val prevCamX = cameraXEngine.getCurrentLensId()
                            if (prevCamX != null) cameraXEngine.release()
                            val tv = boundTextureView
                            if (tv != null && tv.isAvailable) {
                                camera2Engine.openLens(lens, tv, _controls.value, _systemAudit.value, displayRotation, prevCamX)
                            } else false
                        } else {
                            val prevCam2 = camera2Engine.getCurrentLensId()
                            if (prevCam2 != null) camera2Engine.release()
                            val pv = boundPreviewView
                            val lo = boundLifecycleOwner
                            if (pv != null && lo != null) {
                                cameraXEngine.openLens(lens, pv, lo, _controls.value, prevCam2)
                            } else false
                        }

                        if (ok) {
                            lastWorkingId = lens.id
                        }
                        val st = if (mode == EngineMode.CAMERA2) camera2Engine.sessionState.value else cameraXEngine.sessionState.value
                        val badge = when {
                            !ok -> LensTestBadge.FAILED
                            st is EngineSessionState.Active && st.info.fallbackTier > 0 -> LensTestBadge.FALLBACK_ACTIVE
                            else -> LensTestBadge.WORKING
                        }
                        updateBadge(lens.id, badge)
                        val detail = when {
                            st is EngineSessionState.Active -> "OK (Palier ${st.info.fallbackTier}: ${st.info.activeSurfaceDesc})"
                            st is EngineSessionState.Failed -> "ÉCHEC (${st.report.directCause})"
                            else -> "INDÉTERMINÉ"
                        }
                        summaryLines.add("ID=${lens.id} [${lens.displayShort} / ${lens.sensorName}] -> $detail")
                        delay(300)
                    }

                    SingleLogFileWriter.appendRawSection("BILAN_SWEEP_${mode.shortLabel}", summaryLines.joinToString("\n"))
                    _statusToast.value = "Test terminé : ${summaryLines.count { "-> OK" in it }}/${targets.size} objectifs actifs"
                    val originalWorking = summaryLines.any { it.startsWith("ID=$originalId ") && "-> OK" in it }
                    _selectedLensId.value = if (originalWorking) originalId else (lastWorkingId ?: originalId)
                } finally {
                    _isSweepingAll.value = false
                }
                performOpenCurrentSelectionLocked(onlyIfNotActive = true)
            }
        }
    }

    fun capturePhoto(rotationDegrees: Int = 0) {
        if (!isCapturingPhoto.compareAndSet(false, true)) return
        SingleLogFileWriter.logBreadcrumb("UI_CAPTURE_PHOTO", "Appui bouton photo", _engineMode.value, _selectedLensId.value)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val uri = if (_engineMode.value == EngineMode.CAMERA2) {
                    camera2Engine.captureStillPhoto(rotationDegrees)
                } else {
                    cameraXEngine.capturePhoto()
                }
                _statusToast.value = if (uri != null) {
                    "Photo enregistrée dans Pictures/OPTICA"
                } else {
                    "Échec capture (voir console HAL)"
                }
            } finally {
                isCapturingPhoto.set(false)
            }
        }
    }

    fun toggleVideoRecording() {
        val tv = boundTextureView ?: return
        if (_engineMode.value != EngineMode.CAMERA2) {
            _statusToast.value = "Vidéo disponible en mode CAM2"
            return
        }
        SingleLogFileWriter.logBreadcrumb("UI_TOGGLE_VIDEO", "Appui bouton vidéo", EngineMode.CAMERA2, _selectedLensId.value)
        viewModelScope.launch(Dispatchers.IO) {
            val uri = camera2Engine.toggleVideoRecording(tv)
            if (uri != null) {
                _statusToast.value = "Vidéo enregistrée dans Movies/OPTICA"
            }
        }
    }

    fun triggerTapToFocus(normX: Float, normY: Float) {
        if (_engineMode.value == EngineMode.CAMERA2) {
            camera2Engine.triggerTapToFocus(normX, normY)
        }
    }

    fun updateControls(transform: (ManualControlsState) -> ManualControlsState) {
        val next = transform(_controls.value)
        _controls.value = next
        if (_engineMode.value == EngineMode.CAMERA2) {
            camera2Engine.updateControls(next)
        } else {
            cameraXEngine.updateQuickControls(next)
        }
    }

    fun setScreen(screen: OpticaScreen) {
        if (screen == _currentScreen.value) return
        SingleLogFileWriter.logBreadcrumb("UI_NAVIGATE", "Navigation vers $screen", _engineMode.value, _selectedLensId.value)
        if (screen == OpticaScreen.DIAGNOSTICS) {
            cancelPendingEngineWork()
            activeEngineJob = viewModelScope.launch(Dispatchers.IO) {
                engineOpMutex.withLock {
                    camera2Engine.release()
                    cameraXEngine.release()
                    boundTextureView = null
                    boundPreviewView = null
                    _currentScreen.value = OpticaScreen.DIAGNOSTICS
                    refreshLogPreviewText()
                }
            }
        } else {
            _currentScreen.value = OpticaScreen.CAMERA
        }
    }

    fun setProPanelVisible(visible: Boolean) {
        _isProPanelVisible.value = visible
    }

    fun setLensMatrixVisible(visible: Boolean) {
        _isLensMatrixVisible.value = visible
    }

    fun toggleGrid() {
        _isGridEnabled.value = !_isGridEnabled.value
    }

    fun clearStatusToast() {
        _statusToast.value = null
    }

    fun captureHalAndLogcatSnapshot() {
        if (_isCapturingHalDump.value) return
        viewModelScope.launch {
            _isCapturingHalDump.value = true
            RootHalProbe.captureFullHalDiagnostics(appContext)
            refreshLogPreviewText()
            _isCapturingHalDump.value = false
            _statusToast.value = "Snapshot HAL/logcat ajouté au fichier unique"
        }
    }

    fun clearLogFile() {
        viewModelScope.launch(Dispatchers.IO) {
            SingleLogFileWriter.clearLogs(appContext)
            refreshLogPreviewText()
        }
    }

    fun refreshLogPreviewText() {
        viewModelScope.launch(Dispatchers.IO) {
            _logPreviewText.value = SingleLogFileWriter.readFullLogTail()
        }
    }

    fun runAiRootCauseAnalysis(customQuestion: String? = null) {
        SingleLogFileWriter.logBreadcrumb("UI_RUN_AI", "Analyse Gemini AI demandée", _engineMode.value, _selectedLensId.value)
        aiJob?.cancel()
        aiJob = viewModelScope.launch {
            val logContent = withContext(Dispatchers.IO) {
                SingleLogFileWriter.readFullLogTail(maxChars = 32_000)
            }
            if (logContent.isBlank()) {
                _aiState.value = AiAnalysisUiState.Error("Le journal est encore vide.")
                return@launch
            }
            aiRepository.analyzeHalLogsStream(logContent, customQuestion).collect { state ->
                _aiState.value = state
            }
        }
    }

    fun releaseCamerasOnPause() {
        cancelPendingEngineWork()
        activeEngineJob = viewModelScope.launch(Dispatchers.IO) {
            engineOpMutex.withLock {
                camera2Engine.release()
                cameraXEngine.release()
            }
        }
    }

    private fun updateBadge(lensId: String, badge: LensTestBadge) {
        _lensBadges.value = _lensBadges.value + (lensId to badge)
    }

    override fun onCleared() {
        super.onCleared()
        cancelPendingEngineWork()
        availabilityTracker.unregister()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            withContext(NonCancellable) {
                engineOpMutex.withLock {
                    camera2Engine.release()
                    cameraXEngine.release()
                }
            }
        }
    }
}
