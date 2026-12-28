package com.apdt.remote.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// APDT "Remote" palette: the Flipper app's orange swapped for a light-blue / turquoise
// accent, on a near-black glass backdrop, per Mikhail's request.
val ApdtAccent = Color(0xFF4FD8EB)
val ApdtAccentDim = Color(0xFF2E97A6)
val ApdtBackground = Color(0xFF0A1418)
val ApdtGlassSurface = Color(0x33FFFFFF) // translucent white over dark bg = "glass" panels
val ApdtGlassBorder = Color(0x554FD8EB)
val ApdtDanger = Color(0xFFFF6B6B)

private val ApdtColorScheme = darkColorScheme(
    primary = ApdtAccent,
    onPrimary = Color(0xFF00242A),
    secondary = ApdtAccentDim,
    background = ApdtBackground,
    onBackground = Color(0xFFE6FBFF),
    surface = ApdtGlassSurface,
    onSurface = Color(0xFFE6FBFF),
    error = ApdtDanger,
)

@Composable
fun ApdtRemoteTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ApdtColorScheme,
        content = content
    )
}
