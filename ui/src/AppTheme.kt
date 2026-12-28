package no.rosbach.pass.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Material 3 for everything the apps show, light or dark as the system. With [isOverOthers], what is behind the window
 * shows wherever [content] has nothing.
 */
@Composable
fun AppTheme(isOverOthers: Boolean = false, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        // Gives text the theme's color, which would otherwise be black in the dark theme too.
        val colors = MaterialTheme.colorScheme
        Surface(
            color = if (isOverOthers) Color.Transparent else colors.background,
            contentColor = colors.onBackground,
            content = content,
        )
    }
}
