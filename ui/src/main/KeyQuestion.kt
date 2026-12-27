package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.store.UntrustedKey
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.note
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.ImportKeyError
import no.rosbach.pass.core.errors.KeyChanged
import no.rosbach.pass.core.errors.TrustKeyError
import no.rosbach.pass.core.ifError
import no.rosbach.pass.ui.components.ExactlyText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.Question
import no.rosbach.pass.ui.components.onEnter
import java.nio.file.Path
import kotlin.io.path.name

/**
 * What the user does about a key that a warning is about. Importing one leads to the question whether to trust it, and
 * only the answer to that trusts it. [chooseFile] is null where there is no way to choose one. With [discardFile], it
 * gives a copy, which goes there afterwards. It is all used on the UI thread, as is [scope].
 */
internal class KeyActions(
    private val model: MainModel,
    private val scope: CoroutineScope,
    private val chooseFile: (suspend () -> Path?)?,
    private val discardFile: (suspend (Path) -> Unit)? = null,
) {
    /** The key as it was when the user was asked, whatever a sync finds since. It is checked at the yes. */
    var asked: UntrustedKey? by mutableStateOf(null)
        private set

    /** Why the key in [asked] wasn't trusted. */
    var trustError: TrustKeyError? by mutableStateOf(null)
        private set

    /** Why the last import failed, until the user has read it. */
    var importError: ImportKeyError? by mutableStateOf(null)
        private set

    /** What to know about the last key that was imported or trusted, until the user has read it. */
    var note: String? by mutableStateOf(null)
        private set

    /** While a file is chosen or read, or a key is being trusted. */
    var isBusy: Boolean by mutableStateOf(false)
        private set

    val canImport: Boolean get() = chooseFile != null

    /** Asks whether to trust the key that there is for [recipient] now, if it isn't trusted. */
    fun ask(recipient: String) {
        trustError = null
        asked = model.untrustedKeys.value.find { recipient in it.recipients }
    }

    fun import(recipient: String) = whileBusy {
        dismiss()
        val file = chooseFile?.invoke() ?: return@whileBusy
        val outcome = try {
            model.importKey(file, recipient)
        } finally {
            // Also when the screen has gone meanwhile.
            if (discardFile != null) withContext(NonCancellable) { discardFile(file) }
        }
        val imported = outcome.ifError {
            // Where a copy was tells the user nothing.
            val isCopy = discardFile != null && it is AppFileUnusable && it.file == file.toString()
            importError = if (isCopy) it.copy(file = file.name) else it
            return@whileBusy
        }
        note = imported.note(recipient)
        // What is known otherwise is from before the import.
        if (imported.unread == null) ask(recipient)
    }

    fun trust() = whileBusy {
        trustError = null
        val trusted = model.trustKey(asked ?: return@whileBusy).ifError {
            trustError = it
            return@whileBusy
        }
        note = trusted.note()
        asked = null
    }

    /** Leaves the question, unless the answer is being carried out. */
    fun cancel() {
        if (!isBusy) asked = null
    }

    /** The user has read [importError] or [note], of which there is only one. */
    fun dismiss() {
        importError = null
        note = null
    }

    private fun whileBusy(block: suspend () -> Unit) {
        if (isBusy) return
        isBusy = true
        val _ = scope.launch {
            try {
                block()
            } finally {
                isBusy = false
            }
        }
    }
}

/**
 * Asks whether to trust [key], which is all that decides who can read new passwords. Enter chooses nothing, not even on
 * a button, as in `HostKeyQuestion`.
 */
@Composable
internal fun KeyQuestion(key: UntrustedKey, actions: KeyActions, guard: PinGuard) = Box(Modifier.onEnter {}) {
    val error = actions.trustError
    // It would fail in the same way again, as this is about the key as it was when it was asked.
    val canTrust = error != KeyChanged
    Question(
        text = "Trust this key for ${key.recipients.joinToString(", ") { it.forDisplay() }}?",
        guard = guard,
        error = error?.message(),
        content = {
            PlainText(key.userId?.forDisplay() ?: "The key has no valid user ID.")
            ExactlyText(key.fingerprint.forDisplay())
            if (canTrust) {
                PlainText("New passwords will be readable by whoever has this key.")
                NoteText("Trust it only if its owner tells you that this is the fingerprint.")
            }
        },
    ) {
        if (canTrust) OutlinedButton(actions::trust, enabled = !actions.isBusy) { Text("Trust this key") }
        TextButton(actions::cancel, enabled = !actions.isBusy) { Text("Cancel") }
    }
}
