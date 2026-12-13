package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.AiAnalysisUiState
import com.example.diagnostics.DiagnosticEvent
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.LogStorageStatus
import com.example.diagnostics.SystemHalAudit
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

@Composable
fun DiagnosticsScreen(
    events: List<DiagnosticEvent>,
    storageStatus: LogStorageStatus,
    systemAudit: SystemHalAudit?,
    aiState: AiAnalysisUiState,
    logPreviewText: String,
    isCapturingHalDump: Boolean,
    onBack: () -> Unit,
    onRequestStoragePermission: () -> Unit,
    onShareLogFile: () -> Unit,
    onClearLogs: () -> Unit,
    onCaptureHalSnapshot: () -> Unit,
    onRunAiAnalysis: (String?) -> Unit
) {
    BackHandler { onBack() }

    var showRawFile by remember { mutableStateOf(false) }
    var customQuestion by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OpticalVoid)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top App Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(OpticalSurface)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("diagnostics_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = TextPrimary
                    )
                }
                Column {
                    Text(
                        text = "CONSOLE DIAGNOSTIC HAL",
                        style = MaterialTheme.typography.titleMedium,
                        color = OpticalAmber
                    )
                    Text(
                        text = "${storageStatus.eventCount} événements • ${storageStatus.bytesWritten / 1024} Ko",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
            }

            Row {
                IconButton(
                    onClick = onShareLogFile,
                    modifier = Modifier.testTag("share_log_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Share,
                        contentDescription = stringResource(R.string.action_share_log),
                        tint = TelemetryCyan
                    )
                }
                IconButton(
                    onClick = onClearLogs,
                    modifier = Modifier.testTag("clear_log_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = "Effacer le log",
                        tint = TextSecondary
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(Modifier.height(4.dp)) }

            // 1. Single Log File Card
            item {
                Surface(
                    color = OpticalSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            1.dp,
                            if (storageStatus.isUsingSdCardTarget) ActiveEmerald.copy(alpha = 0.5f) else WarningGold.copy(alpha = 0.6f),
                            RoundedCornerShape(16.dp)
                        )
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "FICHIER LOG UNIQUE (.TXT)",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (storageStatus.isUsingSdCardTarget) ActiveEmerald else WarningGold
                            )
                            Text(
                                text = if (storageStatus.isUsingSdCardTarget) "SDCARD DIRECT" else "REPLI ACTIF",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (storageStatus.isUsingSdCardTarget) ActiveEmerald else WarningGold
                            )
                        }
                        SelectionContainer {
                            Text(
                                text = storageStatus.activePath,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = TextPrimary
                            )
                        }
                        if (!storageStatus.isUsingSdCardTarget) {
                            Text(
                                text = "Autorisez l'accès à tous les fichiers pour écrire directement dans ${storageStatus.targetSdCardPath} (les logs existants seront fusionnés automatiquement).",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                            Button(
                                onClick = onRequestStoragePermission,
                                colors = ButtonDefaults.buttonColors(containerColor = OpticalAmber, contentColor = OpticalVoid),
                                modifier = Modifier.testTag("grant_all_files_button")
                            ) {
                                Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Autoriser /sdcard/OPTICA/log")
                            }
                        }
                    }
                }
            }

            // 2. System & Whitelist Audit Card
            item {
                systemAudit?.let { audit ->
                    Surface(
                        color = OpticalSurface,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, HairlineBorder, RoundedCornerShape(16.dp))
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text(
                                text = "AUDIT SYSTÈME & WHITELIST TUCANA",
                                style = MaterialTheme.typography.labelMedium,
                                color = TelemetryCyan
                            )
                            Text(
                                text = "Appareil : ${audit.deviceModel} (${audit.productDevice}) | Package : ${audit.packageName}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextPrimary
                            )
                            Text(
                                text = "Whitelist Aux : ${if (audit.isPackageWhitelisted) "AUTORISÉ" else "BLOQUÉ"} (${audit.auxPackageList})",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (audit.isPackageWhitelisted) ActiveEmerald else AlertRed
                            )
                            Text(
                                text = "ZSL Prop : ${audit.disableZslProp} | Root (su) : ${if (audit.isRootAvailable) "DISPONIBLE" else "NON DÉTECTÉ"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                    }
                }
            }

            // 3. Capture Root/Logcat + AI Analysis Actions
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onCaptureHalSnapshot,
                        enabled = !isCapturingHalDump,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("capture_hal_button")
                    ) {
                        if (isCapturingHalDump) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = TelemetryCyan)
                        } else {
                            Icon(Icons.Filled.Terminal, contentDescription = null, modifier = Modifier.size(18.dp), tint = TelemetryCyan)
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Logcat + HAL", style = MaterialTheme.typography.labelMedium, color = TelemetryCyan)
                    }

                    Button(
                        onClick = { onRunAiAnalysis(customQuestion.takeIf { it.isNotBlank() }) },
                        colors = ButtonDefaults.buttonColors(containerColor = OpticalAmber, contentColor = OpticalVoid),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("ai_analyze_button")
                    ) {
                        Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Analyser IA", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // 4. AI Deep Root-Cause Analyzer (gemini-4-carbon ThinkingLevel.HIGH)
            item {
                Surface(
                    color = OpticalSurface,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, OpticalAmber.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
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
                                text = "ANALYSEUR IA CAUSAL (THINKING HIGH)",
                                style = MaterialTheme.typography.labelMedium,
                                color = OpticalAmber
                            )
                            Text(
                                text = "gemini-4-carbon",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = customQuestion,
                                onValueChange = { customQuestion = it },
                                placeholder = {
                                    Text(
                                        "Question ciblée (ex: Pourquoi ID 5 échoue en CamX ?)",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                },
                                singleLine = true,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = OpticalAmber,
                                    unfocusedBorderColor = HairlineBorder,
                                    focusedTextColor = TextPrimary,
                                    unfocusedTextColor = TextPrimary
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("ai_question_input")
                            )
                            IconButton(
                                onClick = { onRunAiAnalysis(customQuestion.takeIf { it.isNotBlank() }) },
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(OpticalAmber)
                                    .testTag("ai_send_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Send,
                                    contentDescription = stringResource(R.string.action_analyze_ai),
                                    tint = OpticalVoid
                                )
                            }
                        }

                        when (aiState) {
                            AiAnalysisUiState.Idle -> {
                                Text(
                                    text = "Appuyez sur « Analyser IA » pour corréler automatiquement les propriétés Tucana, les échecs Camera2/CameraX et les traces HAL.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                            AiAnalysisUiState.Loading -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = OpticalAmber)
                                    Text(
                                        text = "Réflexion approfondie HAL en cours...",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = OpticalAmber
                                    )
                                }
                            }
                            is AiAnalysisUiState.Streaming -> {
                                SelectionContainer {
                                    Text(
                                        text = aiState.text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextPrimary
                                    )
                                }
                            }
                            is AiAnalysisUiState.Success -> {
                                Text(
                                    text = "Modèle : ${aiState.modelUsed}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ActiveEmerald
                                )
                                SelectionContainer {
                                    Text(
                                        text = aiState.text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextPrimary
                                    )
                                }
                            }
                            is AiAnalysisUiState.Error -> {
                                Text(
                                    text = "Erreur IA : ${aiState.message}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = AlertRed
                                )
                            }
                        }
                    }
                }
            }

            // 5. Mode Switch: Causal Event Tree vs Raw .txt Preview
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(OpticalSurface)
                        .border(1.dp, HairlineBorder, RoundedCornerShape(12.dp))
                        .padding(4.dp)
                ) {
                    val tabItems = listOf(false to "ARBRE CAUSAL (${events.size})", true to "FICHIER .TXT BRUT")
                    tabItems.forEach { (isRaw, label) ->
                        val active = showRawFile == isRaw
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (active) OpticalSurfaceVariant else OpticalSurface)
                                .clickable { showRawFile = isRaw }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (active) OpticalAmber else TextSecondary
                            )
                        }
                    }
                }
            }

            if (showRawFile) {
                item {
                    Surface(
                        color = OpticalSurface,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, HairlineBorder, RoundedCornerShape(14.dp))
                    ) {
                        SelectionContainer {
                            Text(
                                text = logPreviewText.ifBlank { "(Fichier vide)" },
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFontFamily,
                                color = TextPrimary,
                                modifier = Modifier
                                    .horizontalScroll(rememberScrollState())
                                    .padding(12.dp)
                            )
                        }
                    }
                }
            } else {
                items(events.reversed(), key = { it.id }) { ev ->
                    CausalEventCard(ev)
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun CausalEventCard(ev: DiagnosticEvent) {
    var expanded by remember { mutableStateOf(ev.severity >= DiagnosticSeverity.WARN) }
    val accent = when (ev.severity) {
        DiagnosticSeverity.INFO -> ActiveEmerald
        DiagnosticSeverity.WARN -> WarningGold
        DiagnosticSeverity.ERROR, DiagnosticSeverity.FATAL -> AlertRed
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(OpticalSurface)
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .clickable { expanded = !expanded }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "#${ev.id} • ${ev.severity.name} • ${ev.engine?.shortLabel ?: "SYS"} • ID ${ev.cameraId ?: "-"}",
                style = MaterialTheme.typography.labelSmall,
                color = accent
            )
            Text(
                text = ev.timestamp.substringAfter(" "),
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary
            )
        }

        Text(
            text = ev.title,
            style = MaterialTheme.typography.titleSmall,
            color = TextPrimary
        )

        Text(
            text = "Cause : ${ev.directCause}",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )

        AnimatedVisibility(visible = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = "Symptôme : ${ev.symptom}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextPrimary
                )
                if (ev.nestedCauses.isNotEmpty()) {
                    Text(
                        text = "Sous-causes (problème dans le problème) :",
                        style = MaterialTheme.typography.labelSmall,
                        color = WarningGold
                    )
                    ev.nestedCauses.forEach { sub ->
                        Text(
                            text = "• $sub",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }
                if (ev.remediation.isNotBlank()) {
                    Text(
                        text = "Remédiation : ${ev.remediation}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TelemetryCyan
                    )
                }
                if (ev.technicalDetails.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = ev.technicalDetails,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = TextSecondary
                        )
                    }
                }
            }
        }
    }
}
