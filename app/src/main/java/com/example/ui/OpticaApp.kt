package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.R
import com.example.diagnostics.SingleLogFileWriter
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.OpticalAmber
import com.example.ui.theme.OpticalSurface
import com.example.ui.theme.OpticalVoid
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.viewmodel.CameraViewModel
import com.example.viewmodel.OpticaScreen

@Composable
fun OpticaApp(
    viewModel: CameraViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasCameraPermission = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        viewModel.refreshStorageAfterPermissionChange()
    }

    val allFilesSettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshStorageAfterPermissionChange()
    }

    val requestAllFilesAccess: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
            }
            runCatching { allFilesSettingsLauncher.launch(intent) }.onFailure {
                allFilesSettingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                )
            )
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            val req = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                req.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                req.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            permissionLauncher.launch(req.toTypedArray())
        }
    }

    LaunchedEffect(hasCameraPermission) {
        if (hasCameraPermission) {
            viewModel.initializeHardwareInventoryIfNeeded()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.refreshStorageAfterPermissionChange()
                    if (hasCameraPermission) {
                        viewModel.resumeCameraIfNeeded()
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    viewModel.releaseCamerasOnPause()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    if (!hasCameraPermission) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(OpticalVoid)
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(OpticalSurface, RoundedCornerShape(24.dp))
                    .border(1.dp, HairlineBorder, RoundedCornerShape(24.dp))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.CameraAlt,
                    contentDescription = null,
                    tint = OpticalAmber,
                    modifier = Modifier.size(48.dp)
                )
                Text(
                    text = stringResource(R.string.permission_camera_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPrimary,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = stringResource(R.string.permission_camera_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(4.dp))
                Button(
                    onClick = {
                        permissionLauncher.launch(
                            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = OpticalAmber, contentColor = OpticalVoid),
                    modifier = Modifier.testTag("grant_camera_permission_button")
                ) {
                    Text(stringResource(R.string.permission_camera_button))
                }
            }
        }
        return
    }

    val currentScreen by viewModel.currentScreen.collectAsStateWithLifecycle()
    val lenses by viewModel.lenses.collectAsStateWithLifecycle()
    val selectedLensId by viewModel.selectedLensId.collectAsStateWithLifecycle()
    val engineMode by viewModel.engineMode.collectAsStateWithLifecycle()
    val sessionState by viewModel.sessionState.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val controls by viewModel.controls.collectAsStateWithLifecycle()
    val lensBadges by viewModel.lensBadges.collectAsStateWithLifecycle()
    val storageStatus by viewModel.storageStatus.collectAsStateWithLifecycle()
    val systemAudit by viewModel.systemAudit.collectAsStateWithLifecycle()
    val isProPanelVisible by viewModel.isProPanelVisible.collectAsStateWithLifecycle()
    val isLensMatrixVisible by viewModel.isLensMatrixVisible.collectAsStateWithLifecycle()
    val isGridEnabled by viewModel.isGridEnabled.collectAsStateWithLifecycle()
    val isRecordingVideo by viewModel.isRecordingVideo.collectAsStateWithLifecycle()
    val isSweepingAll by viewModel.isSweepingAll.collectAsStateWithLifecycle()
    val isCapturingHalDump by viewModel.isCapturingHalDump.collectAsStateWithLifecycle()
    val statusToast by viewModel.statusToast.collectAsStateWithLifecycle()
    val events by viewModel.events.collectAsStateWithLifecycle()
    val aiState by viewModel.aiState.collectAsStateWithLifecycle()
    val logPreviewText by viewModel.logPreviewText.collectAsStateWithLifecycle()

    when (currentScreen) {
        OpticaScreen.CAMERA -> {
            CameraScreen(
                lenses = lenses,
                selectedLensId = selectedLensId,
                engineMode = engineMode,
                sessionState = sessionState,
                telemetry = telemetry,
                controls = controls,
                lensBadges = lensBadges,
                storageStatus = storageStatus,
                isProPanelVisible = isProPanelVisible,
                isGridEnabled = isGridEnabled,
                isRecordingVideo = isRecordingVideo,
                isSweepingAll = isSweepingAll,
                statusToast = statusToast,
                onSelectLens = viewModel::selectLens,
                onToggleEngine = viewModel::toggleEngineMode,
                onCapturePhoto = { viewModel.capturePhoto(0) },
                onToggleVideo = viewModel::toggleVideoRecording,
                onTapToFocus = viewModel::triggerTapToFocus,
                onUpdateControls = viewModel::updateControls,
                onToggleProPanel = { viewModel.setProPanelVisible(!isProPanelVisible) },
                onToggleGrid = viewModel::toggleGrid,
                onOpenLensMatrix = { viewModel.setLensMatrixVisible(true) },
                onOpenDiagnostics = { viewModel.setScreen(OpticaScreen.DIAGNOSTICS) },
                onRunAllLensesSweep = viewModel::runAllLensesDiagnosticSweep,
                onRequestStoragePermission = requestAllFilesAccess,
                onAttachCamera2TextureView = viewModel::attachCamera2TextureView,
                onDetachCamera2TextureView = viewModel::detachCamera2TextureView,
                onAttachCameraXView = viewModel::attachCameraXView,
                onDismissToast = viewModel::clearStatusToast
            )

            if (isLensMatrixVisible) {
                LensMatrixSheet(
                    lenses = lenses,
                    selectedLensId = selectedLensId,
                    lensBadges = lensBadges,
                    onSelectLens = viewModel::selectLens,
                    onDismiss = { viewModel.setLensMatrixVisible(false) }
                )
            }
        }

        OpticaScreen.DIAGNOSTICS -> {
            DiagnosticsScreen(
                events = events,
                storageStatus = storageStatus,
                systemAudit = systemAudit,
                aiState = aiState,
                logPreviewText = logPreviewText,
                isCapturingHalDump = isCapturingHalDump,
                onBack = { viewModel.setScreen(OpticaScreen.CAMERA) },
                onRequestStoragePermission = requestAllFilesAccess,
                onShareLogFile = {
                    val file = SingleLogFileWriter.getActiveLogFile() ?: return@DiagnosticsScreen
                    runCatching {
                        val uri = FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.fileprovider",
                            file
                        )
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, "OPTICA Tucana HAL Diagnostic Log")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(shareIntent, "Partager le log OPTICA"))
                    }
                },
                onClearLogs = viewModel::clearLogFile,
                onCaptureHalSnapshot = viewModel::captureHalAndLogcatSnapshot,
                onRunAiAnalysis = viewModel::runAiRootCauseAnalysis
            )
        }
    }
}
