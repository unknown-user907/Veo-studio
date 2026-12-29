package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val CinemaDarkColorScheme = darkColorScheme(
    primary = CinemaGold,
    onPrimary = OnCinemaGold,
    primaryContainer = CinemaGoldContainer,
    onPrimaryContainer = CinemaGoldLight,
    secondary = ElectricTeal,
    onSecondary = OnElectricTeal,
    secondaryContainer = ElectricTealContainer,
    onSecondaryContainer = ElectricTeal,
    tertiary = CinemaGoldLight,
    background = ObsidianBg,
    onBackground = CrispWhite,
    surface = GraphiteSurface,
    onSurface = CrispWhite,
    surfaceVariant = GraphiteSurfaceHigh,
    onSurfaceVariant = MutedSteel,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = GraphiteSurface,
    surfaceContainer = GraphiteSurfaceHigh,
    surfaceContainerHigh = GraphiteSurfaceHighest,
    surfaceContainerHighest = RimBorder,
    outline = RimBorder,
    outlineVariant = RimBorderSubtle,
    error = StatusError,
    errorContainer = StatusErrorContainer,
    onErrorContainer = StatusError,
)

private val CinemaShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun VeoStudioTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CinemaDarkColorScheme,
        typography = Typography,
        shapes = CinemaShapes,
        content = content,
    )
}
