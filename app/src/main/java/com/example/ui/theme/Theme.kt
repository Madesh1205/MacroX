package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val GameMacroDarkColorScheme = darkColorScheme(
    primary = ElectricPurple,
    onPrimary = TextPrimary,
    primaryContainer = PurpleSubtle,
    onPrimaryContainer = BrightPurple,
    secondary = BrightPurple,
    onSecondary = ObsidianBg,
    secondaryContainer = SurfaceElevated,
    onSecondaryContainer = TextPrimary,
    tertiary = StatusSuccess,
    onTertiary = ObsidianBg,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = SurfacePrimary,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceSecondary,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = SurfacePrimary,
    surfaceContainer = SurfaceSecondary,
    surfaceContainerHigh = SurfaceElevated,
    surfaceContainerHighest = SurfaceDivider,
    outline = SurfaceDivider,
    outlineVariant = SurfaceDivider,
    error = StatusError,
    onError = TextPrimary
)

val GameMacroShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(22.dp)
)

@Composable
fun GameMacroTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = GameMacroDarkColorScheme,
        typography = GameMacroTypography,
        shapes = GameMacroShapes,
        content = content
    )
}
