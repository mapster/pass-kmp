package no.rosbach.pass.phone

import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.store.CopiedKeys
import java.io.InputStream
import java.nio.file.Path

/**
 * Has the user choose a file with a key, with the picker of Android, and copies it, as other apps may give what is in
 * it only once. To be made with the [activity], and used on the main thread.
 */
internal class KeyFilePicker(private val activity: ComponentActivity, private val copies: suspend () -> CopiedKeys) {
    private var waiting: CompletableDeferred<Uri?>? = null
    private val launcher = activity.registerForActivityResult(OpenDocument()) {
        // Nobody waits any more when Android has made the activity anew meanwhile. The user can choose again then.
        val _ = waiting?.complete(it)
    }

    /** The copy, or null when the user chooses none. Give it to [discard] afterwards. */
    suspend fun choose(): Path? {
        val chosen = CompletableDeferred<Uri?>()
        waiting = chosen
        try {
            launcher.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            return null
        }
        val uri = chosen.await() ?: return null
        var copy: Path? = null
        try {
            withContext(Dispatchers.IO) { copy = copies().copy(nameOf(uri)) { open(uri) } }
        } catch (e: CancellationException) {
            copy?.let { withContext(NonCancellable) { discard(it) } }
            throw e
        }
        return copy
    }

    suspend fun discard(copy: Path) = withContext(Dispatchers.IO) { copies().delete(copy) }

    private fun open(uri: Uri): InputStream? = fromAnotherApp { activity.contentResolver.openInputStream(uri) }

    private fun nameOf(uri: Uri): String? = fromAnotherApp {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }

    /** Whatever the other app throws comes here, and says no more than that it doesn't work. */
    private inline fun <T> fromAnotherApp(block: () -> T): T? = try {
        block()
    } catch (_: RuntimeException) {
        null
    }
}
