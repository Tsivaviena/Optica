package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val OpticaDarkColorScheme = darkColorScheme(
    primary = OpticalAmber,
    onPrimary = OpticalVoid,
    primaryContainer = OpticalAmberContainer,
    onPrimaryContainer = OpticalAmber,
    secondary = TelemetryCyan,
    onSecondary = OpticalVoid,
    secondaryContainer = TelemetryCyanContainer,
    onSecondaryContainer = TelemetryCyan,
    tertiary = ActiveEmerald,
    onTertiary = OpticalVoid,
    tertiaryContainer = ActiveEmeraldContainer,
    onTertiaryContainer = ActiveEmerald,
    background = OpticalVoid,
    onBackground = TextPrimary,
    surface = OpticalSurface,
    onSurface = TextPrimary,
    surfaceVariant = OpticalSurfaceVariant,
    onSurfaceVariant = TextSecondary,
    outline = HairlineBorder,
    error = AlertRed,
    onError = TextPrimary,
    errorContainer = AlertRedContainer,
    onErrorContainer = AlertRed
)

private val OpticaShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun OpticaTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = OpticaDarkColorScheme,
        typography = OpticaTypography,
        shapes = OpticaShapes,
        content = content
    )
}
