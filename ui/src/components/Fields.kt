package no.rosbach.pass.ui.components

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/**
 * For a field with one line. Pasted text can have more: a line break at its end goes, and others become spaces. Not for
 * passwords, which must never be changed like that.
 */
internal val OnOneLine = InputTransformation {
    // From the last, so that the earlier ranges still fit.
    for (i in changes.changeCount - 1 downTo 0) {
        val range = changes.getRange(i)
        val text = asCharSequence().substring(range.min, range.max)
        if (hasLineBreak(text)) replace(range.min, range.max, text.trimEnd('\r', '\n').replace(LINE_BREAKS, " "))
    }
}

internal fun hasLineBreak(text: CharSequence): Boolean = text.any { it == '\r' || it == '\n' }

/** Forgets what undoing in [text] would bring back once its field is left. */
internal fun Modifier.forgetsUndo(text: TextFieldState): Modifier =
    onFocusChanged { if (!it.hasFocus) text.undoState.clearHistory() }

private val LINE_BREAKS = Regex("[\r\n]+")
private val isMac = System.getProperty("os.name").orEmpty().startsWith("Mac")

/** Whether this is [key] going down with Ctrl, or ⌘ [onMac], and with nothing else. */
fun KeyEvent.isShortcut(key: Key, onMac: Boolean = isMac): Boolean =
    type == KeyEventType.KeyDown && this.key == key &&
        isCtrlPressed != onMac && isMetaPressed == onMac && !isShiftPressed && !isAltPressed
