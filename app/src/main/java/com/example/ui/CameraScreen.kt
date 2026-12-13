package com.example.ui

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraMetadata
import android.view.TextureView
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.GridOff
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.camera.EngineSessionState
import com.example.camera.LiveTelemetry
import com.example.camera.ManualControlsState
import com.example.diagnostics.CameraLensProfile
import com.example.diagnostics.EngineMode
import com.example.diagnostics.LensTestBadge
import com.example.diagnostics.LogStorageStatus
import com.example.ui.theme.ActiveEmerald
import com.example.ui.theme.AlertRed
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.OpticalAmber
import com.example.ui.theme.OpticalSurface
import com.example.ui.theme.OpticalSurfaceVariant
import com.example.ui.theme.OpticalVoid
import com.example.ui.theme.TelemetryCyan
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningGold
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
fun CameraScreen(
    lenses: List<CameraLensProfile>,
    selectedLensId: String,
    engineMode: EngineMode,
    sessionState: EngineSessionState,
    telemetry: LiveTelemetry,
    controls: ManualControlsState,
    lensBadges: Map<String, LensTestBadge>,
    storageStatus: LogStorageStatus,
    isProPanelVisible: Boolean,
    isGridEnabled: Boolean,
    isRecordingVideo: Boolean,
    isSweepingAll: Boolean,
    statusToast: String?,
    onSelectLens: (String) -> Unit,
    onToggleEngine: (EngineMode) -> Unit,
    onCapturePhoto: () -> Unit,
    onToggleVideo: () -> Unit,
    onTapToFocus: (Float, Float) -> Unit,
    onUpdateControls: ((ManualControlsState) -> ManualControlsState) -> Unit,
    onToggleProPanel: () -> Unit,
    onToggleGrid: () -> Unit,
    onOpenLensMatrix: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onRunAllLensesSweep: () -> Unit,
    onRequestStoragePermission: () -> Unit,
    onAttachCamera2TextureView: (TextureView, Int) -> Unit,
    onDetachCamera2TextureView: (TextureView) -> Unit,
    onAttachCameraXView: (PreviewView, androidx.lifecycle.LifecycleOwner) -> Unit,
    onDismissToast: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    val currentLens = lenses.firstOrNull { it.id == selectedLensId }

    var focusReticle by remember { mutableStateOf<Offset?>(null) }

    LaunchedEffect(focusReticle) {
        if (focusReticle != null) {
            delay(1300)
            focusReticle = null
        }
    }

    LaunchedEffect(statusToast) {
        if (statusToast != null) {
            delay(2800)
            onDismissToast()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OpticalVoid)
    ) {
        // 1. Live Viewfinder Layer (Camera2 SurfaceView OR CameraX PreviewView)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(selectedLensId, engineMode) {
                    detectTapGestures { offset ->
                        focusReticle = offset
                        val nx = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        val ny = (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                        onTapToFocus(nx, ny)
                    }
                }
        ) {
            if (engineMode == EngineMode.CAMERA2) {
                val activePreviewSize = (sessionState as? EngineSessionState.Active)?.info?.previewSize
                val portraitAspect = remember(activePreviewSize) {
                    if (activePreviewSize != null && activePreviewSize.width > 0 && activePreviewSize.height > 0) {
                        val minD = minOf(activePreviewSize.width, activePreviewSize.height).toFloat()
                        val maxD = maxOf(activePreviewSize.width, activePreviewSize.height).toFloat()
                        (minD / maxD).coerceIn(0.45f, 1.5f)
                    } else {
                        3f / 4f
                    }
                }
                val isLandscapeContainer = maxWidth > maxHeight
                val targetAspect = if (isLandscapeContainer) 1f / portraitAspect else portraitAspect

                AndroidView(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .then(if (isLandscapeContainer) Modifier.fillMaxHeight() else Modifier.fillMaxWidth())
                        .aspectRatio(targetAspect),
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int
                                ) {
                                    val rot = runCatching { display?.rotation }.getOrNull() ?: 0
                                    onAttachCamera2TextureView(this@apply, rot)
                                }

                                override fun onSurfaceTextureSizeChanged(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int
                                ) {
                                    val rot = runCatching { display?.rotation }.getOrNull() ?: 0
                                    onAttachCamera2TextureView(this@apply, rot)
                                }

                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    onDetachCamera2TextureView(this@apply)
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                            }
                        }
                    }
                )
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PreviewView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            scaleType = PreviewView.ScaleType.FIT_CENTER
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            post { onAttachCameraXView(this, lifecycleOwner) }
                        }
                    }
                )
            }

            // Rule-of-Thirds Optical Grid
            if (isGridEnabled) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeColor = Color.White.copy(alpha = 0.16f)
                    val w = size.width
                    val h = size.height
                    drawLine(strokeColor, Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = 1f)
                    drawLine(strokeColor, Offset(w * 2f / 3f, 0f), Offset(w * 2f / 3f, h), strokeWidth = 1f)
                    drawLine(strokeColor, Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = 1f)
                    drawLine(strokeColor, Offset(0f, h * 2f / 3f), Offset(w, h * 2f / 3f), strokeWidth = 1f)
                }
            }

            // Tap-to-focus Optical Reticle
            focusReticle?.let { pos ->
                Box(
                    modifier = Modifier
                        .offset { IntOffset((pos.x - 36.dp.toPx()).roundToInt(), (pos.y - 36.dp.toPx()).roundToInt()) }
                        .size(72.dp)
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawCircle(
                            color = OpticalAmber,
                            radius = size.minDimension / 2.2f,
                            style = Stroke(width = 2.dp.toPx())
                        )
                        drawLine(OpticalAmber, Offset(size.width / 2f, 0f), Offset(size.width / 2f, 10.dp.toPx()), 2.dp.toPx())
                        drawLine(OpticalAmber, Offset(size.width / 2f, size.height - 10.dp.toPx()), Offset(size.width / 2f, size.height), 2.dp.toPx())
                        drawLine(OpticalAmber, Offset(0f, size.height / 2f), Offset(10.dp.toPx(), size.height / 2f), 2.dp.toPx())
                        drawLine(OpticalAmber, Offset(size.width - 10.dp.toPx(), size.height / 2f), Offset(size.width, size.height / 2f), 2.dp.toPx())
                    }
                }
            }

            // Switching / Error Overlay
            if (sessionState is EngineSessionState.Switching) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(14.dp))
                        .background(OpticalVoid.copy(alpha = 0.78f))
                        .border(1.dp, HairlineBorder, RoundedCornerShape(14.dp))
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "Ouverture ID ${sessionState.targetLensId} (${sessionState.engine.shortLabel})...",
                        style = MaterialTheme.typography.labelMedium,
                        color = OpticalAmber
                    )
                }
            } else if (sessionState is EngineSessionState.Failed) {
                Surface(
                    color = OpticalVoid.copy(alpha = 0.90f),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp)
                        .border(1.dp, AlertRed.copy(alpha = 0.7f), RoundedCornerShape(18.dp))
                        .clickable { onOpenDiagnostics() }
                        .testTag("session_error_card")
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "ÉCHEC HAL • ID ${sessionState.lensId} (${sessionState.engine.shortLabel})",
                            style = MaterialTheme.typography.labelLarge,
                            color = AlertRed
                        )
                        Text(
                            text = sessionState.report.directCause,
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextPrimary
                        )
                        if (sessionState.report.nestedCauses.isNotEmpty()) {
                            Text(
                                text = sessionState.report.nestedCauses.first(),
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Text(
                            text = "Touchez pour ouvrir le diagnostic causal complet →",
                            style = MaterialTheme.typography.labelMedium,
                            color = OpticalAmber
                        )
                    }
                }
            }
        }

        // 2. Top Optical HUD Bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(OpticalVoid.copy(alpha = 0.86f), Color.Transparent)
                    )
                )
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Status Pill (opens Diagnostics)
                val (dotColor, statusText) = when (sessionState) {
                    is EngineSessionState.Active -> {
                        val c = if (sessionState.info.fallbackTier == 0) ActiveEmerald else WarningGold
                        c to "ID ${sessionState.info.lensId} • P${sessionState.info.fallbackTier}"
                    }
                    is EngineSessionState.Switching -> OpticalAmber to "SWITCH..."
                    is EngineSessionState.Failed -> AlertRed to "ERR ID ${sessionState.lensId}"
                    EngineSessionState.Idle -> TextSecondary to "INIT"
                }

                Row(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(24.dp))
                        .background(OpticalSurface.copy(alpha = 0.85f))
                        .border(1.dp, HairlineBorder, RoundedCornerShape(24.dp))
                        .clickable { onOpenDiagnostics() }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .testTag("diagnostics_pill_button"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = TextPrimary
                    )
                    Icon(
                        imageVector = Icons.Filled.BugReport,
                        contentDescription = stringResource(R.string.action_open_diagnostics),
                        tint = OpticalAmber,
                        modifier = Modifier.size(16.dp)
                    )
                }

                // Engine Switch (CAM2 / CAMX)
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(OpticalSurface.copy(alpha = 0.88f))
                        .border(1.dp, HairlineBorder, RoundedCornerShape(24.dp))
                        .padding(3.dp)
                        .testTag("engine_toggle_button"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    EngineMode.entries.forEach { mode ->
                        val selected = engineMode == mode
                        val bg = if (selected) {
                            if (mode == EngineMode.CAMERA2) OpticalAmber else TelemetryCyan
                        } else Color.Transparent
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(bg)
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onToggleEngine(mode)
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                                .testTag("engine_${mode.shortLabel.lowercase()}_tab"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = mode.shortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) OpticalVoid else TextSecondary
                            )
                        }
                    }
                }

                // Grid & Torch
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onToggleGrid,
                        modifier = Modifier.testTag("grid_toggle_button")
                    ) {
                        Icon(
                            imageVector = if (isGridEnabled) Icons.Filled.GridOn else Icons.Filled.GridOff,
                            contentDescription = "Grille optique",
                            tint = if (isGridEnabled) OpticalAmber else TextSecondary
                        )
                    }
                    if (currentLens?.supportsFlash == true) {
                        IconButton(
                            onClick = { onUpdateControls { it.copy(torchEnabled = !it.torchEnabled) } },
                            modifier = Modifier.testTag("torch_toggle_button")
                        ) {
                            Icon(
                                imageVector = if (controls.torchEnabled) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                                contentDescription = "Torche",
                                tint = if (controls.torchEnabled) OpticalAmber else TextSecondary
                            )
                        }
                    }
                }
            }

            // Live Telemetry Strip
            val activeInfo = (sessionState as? EngineSessionState.Active)?.info
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(OpticalSurface.copy(alpha = 0.72f))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val sensorTxt = currentLens?.let { "${it.sensorName} ${it.focalLengthMm ?: "-"}mm f/${it.aperture ?: "-"}" } ?: "-"
                Text(
                    text = sensorTxt,
                    style = MaterialTheme.typography.labelSmall,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                val expLabel = telemetry.exposureTimeNs?.let { ns ->
                    val denom = (1_000_000_000.0 / ns).roundToInt().coerceAtLeast(1)
                    "1/${denom}s"
                } ?: "-"
                val isoLabel = telemetry.iso?.let { "ISO$it" } ?: "ISO-"
                val fpsLabel = activeInfo?.activeFpsRange?.let { "${it.lower}-${it.upper}fps" } ?: ""
                Text(
                    text = "$isoLabel • $expLabel • AF:${telemetry.afState} $fpsLabel",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = JetBrainsMonoFontFamily,
                    color = TelemetryCyan
                )
            }

            // Storage permission reminder banner if /sdcard/OPTICA isn't writable yet
            if (!storageStatus.isUsingSdCardTarget) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(OpticalAmber.copy(alpha = 0.16f))
                        .border(1.dp, OpticalAmber.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                        .clickable { onRequestStoragePermission() }
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                        .testTag("grant_sdcard_banner"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            tint = OpticalAmber,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.permission_storage_banner),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextPrimary,
                            maxLines = 2
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.permission_storage_grant),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = OpticalAmber
                    )
                }
            }
        }

        // Toast Feedback Pill
        AnimatedVisibility(
            visible = statusToast != null,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 112.dp)
        ) {
            Surface(
                color = OpticalSurfaceVariant.copy(alpha = 0.94f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.border(1.dp, OpticalAmber.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
            ) {
                Text(
                    text = statusToast.orEmpty(),
                    style = MaterialTheme.typography.labelMedium,
                    color = TextPrimary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }

        // 3. Bottom Pro Panel + Lens Switcher + Action Deck
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, OpticalVoid.copy(alpha = 0.90f), OpticalVoid)
                    )
                )
                .navigationBarsPadding()
                .padding(bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Expandable Pro Controls Panel
            AnimatedVisibility(
                visible = isProPanelVisible && currentLens != null,
                enter = fadeIn(spring()) + slideInVertically(spring()) { it / 2 },
                exit = fadeOut(spring()) + slideOutVertically(spring()) { it / 2 }
            ) {
                currentLens?.let { lens ->
                    ProControlsDeck(
                        lens = lens,
                        controls = controls,
                        engineMode = engineMode,
                        onUpdateControls = onUpdateControls
                    )
                }
            }

            // Quick Physical Lens Pills + All 15 Matrix Chip
            LensQuickSelectorRow(
                lenses = lenses,
                selectedLensId = selectedLensId,
                lensBadges = lensBadges,
                onSelectLens = { id ->
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onSelectLens(id)
                },
                onOpenMatrix = onOpenLensMatrix
            )

            // Primary Capture Deck
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Pro Controls Toggle
                IconButton(
                    onClick = onToggleProPanel,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (isProPanelVisible) OpticalAmber.copy(alpha = 0.22f) else OpticalSurfaceVariant)
                        .border(1.dp, if (isProPanelVisible) OpticalAmber else HairlineBorder, CircleShape)
                        .testTag("pro_controls_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Tune,
                        contentDescription = stringResource(R.string.action_pro_controls),
                        tint = if (isProPanelVisible) OpticalAmber else TextPrimary
                    )
                }

                // Video Record / Stop
                IconButton(
                    onClick = onToggleVideo,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (isRecordingVideo) AlertRed.copy(alpha = 0.24f) else OpticalSurfaceVariant)
                        .border(1.dp, if (isRecordingVideo) AlertRed else HairlineBorder, CircleShape)
                        .testTag("video_button")
                ) {
                    Icon(
                        imageVector = if (isRecordingVideo) Icons.Filled.Stop else Icons.Filled.Videocam,
                        contentDescription = stringResource(if (isRecordingVideo) R.string.action_stop_video else R.string.action_record_video),
                        tint = if (isRecordingVideo) AlertRed else TextPrimary
                    )
                }

                // Optical Shutter Button
                val shutterScale by animateFloatAsState(
                    targetValue = if (sessionState is EngineSessionState.Active) 1f else 0.9f,
                    label = "shutterScale"
                )
                Box(
                    modifier = Modifier
                        .size((72 * shutterScale).dp)
                        .clip(CircleShape)
                        .background(OpticalSurface)
                        .border(3.dp, OpticalAmber, CircleShape)
                        .clickable(enabled = sessionState is EngineSessionState.Active && !isRecordingVideo) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onCapturePhoto()
                        }
                        .padding(6.dp)
                        .testTag("shutter_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                            .background(if (sessionState is EngineSessionState.Active) TextPrimary else TextSecondary.copy(alpha = 0.35f))
                    )
                }

                // Auto Sweep Test All Lenses
                IconButton(
                    onClick = onRunAllLensesSweep,
                    enabled = !isSweepingAll,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (isSweepingAll) TelemetryCyan.copy(alpha = 0.22f) else OpticalSurfaceVariant)
                        .border(1.dp, if (isSweepingAll) TelemetryCyan else HairlineBorder, CircleShape)
                        .testTag("test_all_lenses_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Science,
                        contentDescription = stringResource(R.string.action_auto_probe_all),
                        tint = if (isSweepingAll) TelemetryCyan else TextPrimary
                    )
                }

                // Diagnostics & AI Console Shortcut
                IconButton(
                    onClick = onOpenDiagnostics,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(OpticalSurfaceVariant)
                        .border(1.dp, HairlineBorder, CircleShape)
                        .testTag("open_diagnostics_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.AutoAwesome,
                        contentDescription = stringResource(R.string.action_open_diagnostics),
                        tint = OpticalAmber
                    )
                }
            }
        }
    }
}

@Composable
private fun LensQuickSelectorRow(
    lenses: List<CameraLensProfile>,
    selectedLensId: String,
    lensBadges: Map<String, LensTestBadge>,
    onSelectLens: (String) -> Unit,
    onOpenMatrix: () -> Unit
) {
    // Show Tucana physical lenses first (3:0.6x, 0:1x, 2:2x, 5:5x, 4:Macro, 1:Front)
    val preferredOrder = listOf("3", "0", "2", "5", "4", "1")
    val quickLenses = preferredOrder.mapNotNull { pid -> lenses.firstOrNull { it.id == pid } }
        .ifEmpty { lenses.take(6) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        quickLenses.forEach { lens ->
            val selected = lens.id == selectedLensId
            val badge = lensBadges[lens.id] ?: LensTestBadge.UNTESTED
            val badgeDot = when (badge) {
                LensTestBadge.WORKING -> ActiveEmerald
                LensTestBadge.FALLBACK_ACTIVE -> WarningGold
                LensTestBadge.FAILED -> AlertRed
                LensTestBadge.PROBING -> TelemetryCyan
                LensTestBadge.UNTESTED -> Color.Transparent
            }
            val borderColor = when {
                selected -> OpticalAmber
                badge == LensTestBadge.FAILED -> AlertRed.copy(alpha = 0.7f)
                else -> HairlineBorder
            }

            Row(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(22.dp))
                    .background(if (selected) OpticalAmber.copy(alpha = 0.22f) else OpticalSurface.copy(alpha = 0.85f))
                    .border(1.5.dp, borderColor, RoundedCornerShape(22.dp))
                    .clickable { onSelectLens(lens.id) }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("lens_pill_${lens.id}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                if (badgeDot != Color.Transparent) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(badgeDot)
                    )
                }
                Text(
                    text = lens.displayShort,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) OpticalAmber else TextPrimary
                )
                Text(
                    text = "#${lens.id}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
            }
        }

        // Open Full 0..14 Matrix
        Row(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(RoundedCornerShape(22.dp))
                .background(OpticalSurfaceVariant.copy(alpha = 0.9f))
                .border(1.dp, TelemetryCyan.copy(alpha = 0.55f), RoundedCornerShape(22.dp))
                .clickable { onOpenMatrix() }
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("lens_matrix_button"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.ViewModule,
                contentDescription = stringResource(R.string.action_open_lens_matrix),
                tint = TelemetryCyan,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = "ALL (${lenses.size})",
                style = MaterialTheme.typography.labelMedium,
                color = TelemetryCyan
            )
        }
    }
}

@Composable
private fun ProControlsDeck(
    lens: CameraLensProfile,
    controls: ManualControlsState,
    engineMode: EngineMode,
    onUpdateControls: ((ManualControlsState) -> ManualControlsState) -> Unit
) {
    Surface(
        color = OpticalSurface.copy(alpha = 0.92f),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .border(1.dp, HairlineBorder, RoundedCornerShape(18.dp))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "CONTRÔLES PRO • ${lens.displayName}",
                    style = MaterialTheme.typography.labelMedium,
                    color = OpticalAmber
                )
                // ZSL Off safety toggle
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "ZSL OFF",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                    Switch(
                        checked = controls.forceZslOff,
                        onCheckedChange = { checked -> onUpdateControls { it.copy(forceZslOff = checked) } },
                        colors = SwitchDefaults.colors(checkedThumbColor = OpticalVoid, checkedTrackColor = OpticalAmber),
                        modifier = Modifier.testTag("zsl_off_switch")
                    )
                }
            }

            // Zoom Slider
            if (lens.maxDigitalZoom > 1.05f) {
                val maxZ = lens.maxDigitalZoom.coerceAtMost(20f)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "ZOOM ${String.format("%.1fx", controls.zoomRatio)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextPrimary,
                        modifier = Modifier.width(86.dp)
                    )
                    Slider(
                        value = controls.zoomRatio.coerceIn(1f, maxZ),
                        onValueChange = { z -> onUpdateControls { it.copy(zoomRatio = z) } },
                        valueRange = 1f..maxZ,
                        colors = SliderDefaults.colors(thumbColor = OpticalAmber, activeTrackColor = OpticalAmber),
                        modifier = Modifier.weight(1f).testTag("zoom_slider")
                    )
                }
            }

            // Manual Exposure (ISO)
            val isoMin = (lens.sensitivityRange?.lower ?: 100).toFloat()
            val isoMax = (lens.sensitivityRange?.upper ?: 3200).toFloat().coerceAtLeast(isoMin + 100f)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (controls.isManualExposureEnabled) "ISO ${controls.iso}" else "AE AUTO",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (controls.isManualExposureEnabled) OpticalAmber else TextSecondary,
                    modifier = Modifier
                        .width(86.dp)
                        .clickable { onUpdateControls { it.copy(isManualExposureEnabled = !it.isManualExposureEnabled) } }
                )
                Slider(
                    value = controls.iso.toFloat().coerceIn(isoMin, isoMax),
                    onValueChange = { v ->
                        onUpdateControls { it.copy(isManualExposureEnabled = true, iso = v.roundToInt()) }
                    },
                    valueRange = isoMin..isoMax,
                    colors = SliderDefaults.colors(thumbColor = TelemetryCyan, activeTrackColor = TelemetryCyan),
                    modifier = Modifier.weight(1f).testTag("iso_slider")
                )
            }

            // Manual Focus
            if (!lens.isFixedFocus && lens.minFocusDistance > 0f) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (controls.isManualFocusEnabled) {
                            "MF ${String.format("%.1f", controls.focusDiopters)}"
                        } else "AF AUTO",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (controls.isManualFocusEnabled) OpticalAmber else TextSecondary,
                        modifier = Modifier
                            .width(86.dp)
                            .clickable { onUpdateControls { it.copy(isManualFocusEnabled = !it.isManualFocusEnabled) } }
                    )
                    Slider(
                        value = controls.focusDiopters.coerceIn(0f, lens.minFocusDistance),
                        onValueChange = { d ->
                            onUpdateControls { it.copy(isManualFocusEnabled = true, focusDiopters = d) }
                        },
                        valueRange = 0f..lens.minFocusDistance,
                        colors = SliderDefaults.colors(thumbColor = OpticalAmber, activeTrackColor = OpticalAmber),
                        modifier = Modifier.weight(1f).testTag("focus_slider")
                    )
                }
            }

            // RAW DNG toggle (only enabled if sensor has true RAW capability, explaining Ghost RAW trap otherwise)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (lens.hasRawCapability) "Capture RAW (.DNG)" else "RAW désactivé (non supporté par HAL)",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (lens.hasRawCapability) TextPrimary else WarningGold
                    )
                    if (lens.hasGhostRawTrap) {
                        Text(
                            text = "Piège détecté : formats RAW listés mais CAPABILITIES_RAW absent",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 9.sp,
                            color = TextSecondary
                        )
                    }
                }
                Switch(
                    checked = controls.captureRawIfSupported && lens.hasRawCapability,
                    enabled = lens.hasRawCapability && engineMode == EngineMode.CAMERA2,
                    onCheckedChange = { checked ->
                        onUpdateControls { it.copy(captureRawIfSupported = checked) }
                    },
                    modifier = Modifier.testTag("raw_toggle_switch")
                )
            }
        }
    }
}
