package no.rosbach.pass

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Path

/** Has the user choose the file with a public key, in the system's own dialog over [window]. Null when they don't. */
internal suspend fun chooseKeyFile(window: Frame): Path? = withContext(Dispatchers.Main) {
    val dialog = FileDialog(window, "Import a public key", FileDialog.LOAD)
    try {
        // Returns when the dialog is closed. The windows are still drawn until then.
        dialog.isVisible = true
        dialog.files.firstOrNull()?.toPath()
    } finally {
        dialog.dispose()
    }
}
