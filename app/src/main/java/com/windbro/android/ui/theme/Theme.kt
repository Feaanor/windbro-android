package com.windbro.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFFF4F5F7),
    onPrimary = Color(0xFF111214),
    background = Color(0xFF0F1013),
    onBackground = Color(0xFFF4F5F7),
    surface = Color(0xFF1A1C21),
    onSurface = Color(0xFFF4F5F7),
    surfaceVariant = Color(0xFF24272F),
    onSurfaceVariant = Color(0xFFB0B6C2),
    secondary = Color(0xFF4ADE80),
    error = Color(0xFFF87171)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF111214),
    onPrimary = Color(0xFFFFFFFF),
    background = Color(0xFFF6F7F9),
    onBackground = Color(0xFF111214),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF111214),
    surfaceVariant = Color(0xFFEEF0F4),
    onSurfaceVariant = Color(0xFF5F6570),
    secondary = Color(0xFF15803D),
    error = Color(0xFFB91C1C)
)

@Composable
fun WindBroTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
