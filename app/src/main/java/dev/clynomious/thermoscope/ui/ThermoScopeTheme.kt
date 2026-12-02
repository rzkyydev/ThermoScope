package dev.clynomious.thermoscope.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object ThermoColors {
    val Ink = Color(0xFF0A0B0C)
    val Surface = Color(0xFF141618)
    val SurfaceRaised = Color(0xFF1B1E20)
    val Line = Color(0xFF34383C)
    val Text = Color(0xFFF2EEE8)
    val Muted = Color(0xFFA2A5A2)
    val Coral = Color(0xFFFF5A3C)
    val Orange = Color(0xFFFF8A4C)
    val Lime = Color(0xFFB6F56A)
    val Blue = Color(0xFF8FA3FF)
}

private val ThermoScheme = darkColorScheme(
    primary = ThermoColors.Coral,
    onPrimary = ThermoColors.Ink,
    primaryContainer = ThermoColors.Coral,
    onPrimaryContainer = ThermoColors.Ink,
    secondary = ThermoColors.Lime,
    onSecondary = ThermoColors.Ink,
    background = ThermoColors.Ink,
    onBackground = ThermoColors.Text,
    surface = ThermoColors.Surface,
    onSurface = ThermoColors.Text,
    surfaceVariant = ThermoColors.SurfaceRaised,
    onSurfaceVariant = ThermoColors.Muted,
    outline = ThermoColors.Line,
    error = ThermoColors.Coral
)

@Composable
fun ThermoScopeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ThermoScheme,
        content = content
    )
}
