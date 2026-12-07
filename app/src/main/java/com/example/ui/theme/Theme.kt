package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val PulseDarkColorScheme =
    darkColorScheme(
        primary = PulseCoral,
        onPrimary = TextPrimary,
        primaryContainer = PulseCoralMuted,
        onPrimaryContainer = PulseCoral,
        secondary = WarmAmber,
        onSecondary = ObsidianBg,
        tertiary = MintSignal,
        background = ObsidianBg,
        onBackground = TextPrimary,
        surface = ObsidianSurface,
        onSurface = TextPrimary,
        surfaceVariant = ObsidianSurfaceElevated,
        onSurfaceVariant = TextSecondary,
        surfaceContainerHigh = ObsidianSurfaceElevated,
        surfaceContainerHighest = ObsidianSurfaceHighest,
        outline = ObsidianOutline,
    )

@Composable
fun MyApplicationTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = PulseDarkColorScheme,
        typography = Typography,
        content = content,
    )
}
