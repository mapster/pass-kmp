package no.rosbach.pass.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import no.rosbach.pass.app.card.PinPrompt

/** The PIN that is being typed, for the prompt that [prompt] gives now, if any. Used on the UI thread. */
internal class PinInputs(private val prompt: () -> PinPrompt?) {
    var current by mutableStateOf<PinInput?>(null)
        private set

    /** Starts anew when the prompt is another one, maybe before its field shows, and returns [current]. */
    @IgnorableReturnValue
    fun follow(): PinInput? {
        val prompt = prompt()
        if (current?.prompt !== prompt) {
            current?.clear()
            current = prompt?.let(::PinInput)
        }
        return current
    }
}

/** Enter, on either part of the keyboard, does [action] and nothing else. */
internal fun Modifier.onEnter(action: () -> Unit): Modifier = onPreviewKeyEvent { event ->
    val isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter
    if (isEnter && event.type == KeyEventType.KeyDown) action()
    isEnter
}

/** The character that this types, or null. On the desktop that is an event of its own, neither down nor up. */
internal fun KeyEvent.typed(): Char? =
    utf16CodePoint.toChar().takeIf { type == KeyEventType.Unknown && !it.isISOControl() && it != NO_CHAR }

/** Whether this key types something, also when that is only a space. */
internal fun KeyEvent.hasCharacter(): Boolean =
    utf16CodePoint != 0 && utf16CodePoint.toChar().let { !it.isISOControl() && it != NO_CHAR }

/** The digit that is on this key, or null. Unlike [typed], it goes by the key going down, on every system. */
internal fun KeyEvent.digit(): Char? = utf16CodePoint.toChar().takeIf { it in '0'..'9' }

/** What AWT gives when a key has no character. */
private const val NO_CHAR = '\uFFFF'
