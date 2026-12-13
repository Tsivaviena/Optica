package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.diagnostics.CameraLensProfile
import com.example.diagnostics.LensTestBadge
import com.example.ui.theme.ActiveEmerald
import com.example.ui.theme.AlertRed
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.OpticalAmber
import com.example.ui.theme.OpticalSurface
import com.example.ui.theme.OpticalSurfaceVariant
import com.example.ui.theme.TelemetryCyan
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningGold

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LensMatrixSheet(
    lenses: List<CameraLensProfile>,
    selectedLensId: String,
    lensBadges: Map<String, LensTestBadge>,
    onSelectLens: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = OpticalSurface,
        contentColor = TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "MATRICE COMPLÈTE DES CAPTEURS (${lenses.size} DÉTECTÉS)",
                style = MaterialTheme.typography.titleMedium,
                color = OpticalAmber
            )
            Text(
                text = "Capteurs physiques (0..5) et périphériques logiques / SAT / AlgoUp (6..14) exposés par le HAL.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(lenses, key = { it.id }) { lens ->
                    val selected = lens.id == selectedLensId
                    val badge = lensBadges[lens.id] ?: LensTestBadge.UNTESTED
                    val badgeColor = when (badge) {
                        LensTestBadge.WORKING -> ActiveEmerald
                        LensTestBadge.FALLBACK_ACTIVE -> WarningGold
                        LensTestBadge.FAILED -> AlertRed
                        LensTestBadge.PROBING -> TelemetryCyan
                        LensTestBadge.UNTESTED -> TextSecondary
                    }
                    val maxRes = lens.jpegSizes.firstOrNull()?.let { "${it.width}×${it.height}" } ?: "-"

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) OpticalAmber.copy(alpha = 0.14f) else OpticalSurfaceVariant)
                            .border(
                                width = 1.dp,
                                color = if (selected) OpticalAmber else HairlineBorder,
                                shape = RoundedCornerShape(14.dp)
                            )
                            .clickable {
                                onSelectLens(lens.id)
                                onDismiss()
                            }
                            .padding(12.dp)
                            .testTag("matrix_lens_card_${lens.id}"),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(badgeColor)
                                )
                                Text(
                                    text = "ID ${lens.id} • ${lens.displayName}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (selected) OpticalAmber else TextPrimary
                                )
                            }
                            Text(
                                text = "Coût ${lens.resourceCost}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (lens.resourceCost >= 98) WarningGold else ActiveEmerald
                            )
                        }

                        Text(
                            text = "${lens.sensorName} | ${lens.facingLabel} | ${lens.focalLengthMm ?: "-"}mm f/${lens.aperture ?: "-"} | Max $maxRes | ${lens.hardwareLevelLabel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ChipTag(
                                text = if (lens.hasRawCapability) "RAW OK" else if (lens.hasGhostRawTrap) "PIÈGE RAW" else "NO RAW",
                                color = if (lens.hasRawCapability) ActiveEmerald else if (lens.hasGhostRawTrap) WarningGold else TextSecondary
                            )
                            if (lens.supportsOis) {
                                ChipTag(text = if (lens.teleOisSupported) "TELE OIS" else "OIS", color = TelemetryCyan)
                            }
                            lens.roleId?.let { role ->
                                ChipTag(text = "Role $role", color = TextSecondary)
                            }
                            if (!lens.isPhysical) {
                                ChipTag(text = "Logique", color = TelemetryCyan)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChipTag(text: String, color: androidx.compose.ui.graphics.Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.14f))
            .border(0.8.dp, color.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
    }
}
