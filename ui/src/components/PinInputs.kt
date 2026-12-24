package no.rosbach.pass.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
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

/** The character that this types, or null. On the desktop that is an event of its own, neither down nor up. */
internal fun KeyEvent.typed(): Char? =
    utf16CodePoint.toChar().takeIf { type == KeyEventType.Unknown && !it.isISOControl() && it != NO_CHAR }

/** What AWT gives when a key has no character. */
private const val NO_CHAR = '\uFFFF'
