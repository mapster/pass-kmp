package no.rosbach.pass

import androidx.compose.material3.Text
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import no.rosbach.pass.ui.AppTheme

fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "pass") {
        AppTheme { Text("pass") }
    }
}
