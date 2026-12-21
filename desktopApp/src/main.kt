package no.rosbach.pass

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application

fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "pass-kmp2") {
        App()
    }
}
