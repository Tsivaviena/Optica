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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class OpticaScreen {
    CAMERA,
    DIAGNOSTICS
}

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val camera2Engine = Camera2Engine(appContext)
    private val cameraXEngine = CameraXEngine(appContext)
    private val aiRepository = HalAiAnalyzerRepository()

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

    private var openJob: Job? = null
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

            val discovered = TucanaLensProfiler.discoverAllLenses(appContext)
            _lenses.value = discovered
            val initialId = discovered.firstOrNull { it.id == "0" }?.id
                ?: discovered.firstOrNull()?.id
                ?: "0"
            _selectedLensId.value = initialId
            refreshLogPreviewText()

            withContext(Dispatchers.Main) {
                openSelectedLens()
            }
        }
    }

    fun refreshStorageAfterPermissionChange() {
        viewModelScope.launch(Dispatchers.IO) {
            SingleLogFileWriter.refreshDestination(appContext)
            refreshLogPreviewText()
        }
    }

    fun attachCamera2Surface(textureView: TextureView, rotation: Int) {
        boundTextureView = textureView
        displayRotation = rotation
        if (_engineMode.value == EngineMode.CAMERA2 && _lenses.value.isNotEmpty()) {
            openSelectedLens()
        }
    }

    fun attachCameraXView(previewView: PreviewView, lifecycleOwner: LifecycleOwner) {
        boundPreviewView = previewView
        boundLifecycleOwner = lifecycleOwner
        if (_engineMode.value == EngineMode.CAMERAX && _lenses.value.isNotEmpty()) {
            openSelectedLens()
        }
    }

    fun selectLens(lensId: String) {
        if (_isSweepingAll.value) return
        if (_selectedLensId.value == lensId && sessionState.value is EngineSessionState.Active) return
        _selectedLensId.value = lensId
        // Reset zoom to 1x and RAW flag when switching to a lens without RAW
        val profile = _lenses.value.firstOrNull { it.id == lensId }
        _controls.value = _controls.value.copy(
            zoomRatio = 1f,
            captureRawIfSupported = _controls.value.captureRawIfSupported && (profile?.hasRawCapability == true),
            torchEnabled = false
        )
        openSelectedLens()
    }

    fun toggleEngineMode(targetMode: EngineMode? = null) {
        if (_isSweepingAll.value) return
        val next = targetMode ?: if (_engineMode.value == EngineMode.CAMERA2) EngineMode.CAMERAX else EngineMode.CAMERA2
        if (next == _engineMode.value) return
        _engineMode.value = next
        SingleLogFileWriter.logEvent(
            severity = DiagnosticSeverity.INFO,
            title = "Bascule Moteur -> ${next.shortLabel}",
            symptom = "Changement de moteur sur l'objectif ID ${_selectedLensId.value}",
            directCause = "Action utilisateur pour comparer Camera2 vs CameraX.",
            engine = next,
            cameraId = _selectedLensId.value
        )
        openSelectedLens()
    }

    fun openSelectedLens() {
        val profile = _lenses.value.firstOrNull { it.id == _selectedLensId.value } ?: return
        openJob?.cancel()
        openJob = viewModelScope.launch {
            updateBadge(profile.id, LensTestBadge.PROBING)
            val mode = _engineMode.value
            val success: Boolean = if (mode == EngineMode.CAMERA2) {
                cameraXEngine.release()
                val tv = boundTextureView
                if (tv == null || !tv.isAvailable) {
                    false
                } else {
                    camera2Engine.openLens(profile, tv, _controls.value, _systemAudit.value, displayRotation)
                }
            } else {
                camera2Engine.release()
                val pv = boundPreviewView
                val lo = boundLifecycleOwner
                if (pv == null || lo == null) {
                    false
                } else {
                    cameraXEngine.openLens(profile, pv, lo, _controls.value)
                }
            }

            if (success) {
                val activeState = sessionState.value
                val badge = if (activeState is EngineSessionState.Active && activeState.info.fallbackTier > 0) {
                    LensTestBadge.FALLBACK_ACTIVE
                } else {
                    LensTestBadge.WORKING
                }
                updateBadge(profile.id, badge)
            } else if (boundTextureView?.isAvailable == true || _engineMode.value == EngineMode.CAMERAX) {
                updateBadge(profile.id, LensTestBadge.FAILED)
            }
        }
    }

    fun runAllLensesDiagnosticSweep() {
        if (_isSweepingAll.value) return
        val allLenses = _lenses.value
        if (allLenses.isEmpty()) return

        // Prioritize physical Tucana lenses 0, 2, 5, 3, 4, 1
        val priorityIds = listOf("0", "2", "5", "3", "4", "1")
        val targets = priorityIds.mapNotNull { pid -> allLenses.firstOrNull { it.id == pid } }
            .ifEmpty { allLenses.take(6) }
        val originalId = _selectedLensId.value

        openJob?.cancel()
        openJob = viewModelScope.launch {
            _isSweepingAll.value = true
            val mode = _engineMode.value
            SingleLogFileWriter.appendRawSection(
                "SWEEP_MULTI_OBJECTIFS_${mode.shortLabel}",
                "Démarrage du test séquentiel sur ${targets.size} objectifs (${targets.joinToString { "${it.displayShort}(${it.id})" }})"
            )

            val summaryLines = mutableListOf<String>()
            for (lens in targets) {
                _selectedLensId.value = lens.id
                updateBadge(lens.id, LensTestBadge.PROBING)
                val ok = if (mode == EngineMode.CAMERA2) {
                    cameraXEngine.release()
                    val tv = boundTextureView
                    if (tv != null && tv.isAvailable) {
                        camera2Engine.openLens(lens, tv, _controls.value, _systemAudit.value, displayRotation)
                    } else false
                } else {
                    camera2Engine.release()
                    val pv = boundPreviewView
                    val lo = boundLifecycleOwner
                    if (pv != null && lo != null) {
                        cameraXEngine.openLens(lens, pv, lo, _controls.value)
                    } else false
                }

                val st = if (mode == EngineMode.CAMERA2) camera2Engine.sessionState.value else cameraXEngine.sessionState.value
                val badge = when {
                    !ok -> LensTestBadge.FAILED
                    st is EngineSessionState.Active && st.info.fallbackTier > 0 -> LensTestBadge.FALLBACK_ACTIVE
                    else -> LensTestBadge.WORKING
                }
                updateBadge(lens.id, badge)
                val detail = if (st is EngineSessionState.Active) {
                    "OK (Palier ${st.info.fallbackTier}: ${st.info.activeSurfaceDesc})"
                } else if (st is EngineSessionState.Failed) {
                    "ÉCHEC (${st.report.directCause})"
                } else "INDÉTERMINÉ"
                summaryLines.add("ID=${lens.id} [${lens.displayShort} / ${lens.sensorName}] -> $detail")
                delay(450)
            }

            SingleLogFileWriter.appendRawSection("BILAN_SWEEP_${mode.shortLabel}", summaryLines.joinToString("\n"))
            _isSweepingAll.value = false
            _statusToast.value = "Test terminé : ${summaryLines.count { "-> OK" in it }}/${targets.size} objectifs actifs"
            _selectedLensId.value = originalId
            openSelectedLens()
        }
    }

    fun capturePhoto(rotationDegrees: Int = 0) {
        viewModelScope.launch {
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
        }
    }

    fun toggleVideoRecording() {
        val tv = boundTextureView ?: return
        if (_engineMode.value != EngineMode.CAMERA2) {
            _statusToast.value = "Vidéo disponible en mode CAM2"
            return
        }
        viewModelScope.launch {
            val uri = camera2Engine.toggleVideoRecording(tv, displayRotation)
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
        _currentScreen.value = screen
        if (screen == OpticaScreen.DIAGNOSTICS) {
            refreshLogPreviewText()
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
        openJob?.cancel()
        viewModelScope.launch {
            camera2Engine.release()
            cameraXEngine.release()
        }
    }

    private fun updateBadge(lensId: String, badge: LensTestBadge) {
        _lensBadges.value = _lensBadges.value + (lensId to badge)
    }

    override fun onCleared() {
        super.onCleared()
        viewModelScope.launch {
            camera2Engine.release()
            cameraXEngine.release()
        }
    }
}
