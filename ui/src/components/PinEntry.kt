package no.rosbach.pass.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.insertTextAtCursor
import androidx.compose.ui.semantics.isEditable
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.requestFocus
import androidx.compose.ui.semantics.setText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose

/**
 * Asks for the PIN of the card, and answers [prompt] with it on Enter. It takes the focus when it appears, and is
 * emptied when it goes away. Esc is for whoever shows it.
 *
 * ## String exposure
 *
 * What is typed goes to the [Pin] as characters, without a `String` on the way. But Compose keeps the text of a field
 * in `String`s and buffers that can't be wiped: one for every change of the text, and those of the undo history. They are
 * let go of as soon as the PIN is sent or the field goes away, and stay in memory until they are collected. The same
 * goes for the key events, and for what an input method or an accessibility service puts in the field.
 */
@Composable
fun PinEntry(prompt: PinPrompt) {
    PinEntry(remember(prompt) { PinInput(prompt) }, remember { FocusRequester() })
}

/** The PIN that is being typed for [prompt]. */
internal class PinInput(val prompt: PinPrompt) {
    val text = TextFieldState()

    /** Answers the prompt and empties the field. An empty field is no answer, so that does nothing. */
    fun submit() {
        val typed = text.text
        val pin = Pin(CharArray(typed.length) { typed[it] })
        clear()
        if (pin.chars.isNotEmpty()) prompt.submit(pin)
    }

    /** Also forgets what undoing would bring back. */
    fun clear() {
        text.clearText()
        text.undoState.clearHistory()
    }
}

/** As the other one, with [focus] on the field. */
@Composable
internal fun PinEntry(input: PinInput, focus: FocusRequester) = key(input) {
    DisposableEffect(input) {
        focus.requestFocus()
        onDispose { input.clear() }
    }
    Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = when (input.prompt.request.purpose) {
                PinPurpose.DECRYPT -> "YubiKey PIN"
                PinPurpose.AUTHENTICATE -> "YubiKey PIN to sync"
            },
            style = MaterialTheme.typography.titleMedium,
        )
        PinField(input, focus)
        val left = input.prompt.request.lastKnownRetriesLeft
        if (left != null && left < ALL_ATTEMPTS) {
            Text(
                text = if (left == 1) "1 attempt left before the PIN is blocked." else "$left attempts left.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun PinField(input: PinInput, focus: FocusRequester) {
    val colors = MaterialTheme.colorScheme
    var isFocused by remember { mutableStateOf(false) }
    BasicSecureTextField(
        state = input.text,
        modifier = Modifier
            .width(260.dp)
            .focusRequester(focus)
            .onFocusChanged { isFocused = it.isFocused }
            .onPreviewKeyEvent { event ->
                val isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter
                if (isEnter && event.type == KeyEventType.KeyDown) input.submit()
                isEnter
            }
            // First of what sets semantics, so that it replaces those of the field, which have the PIN in plain text.
            .clearAndSetSemantics {
                contentDescription = "YubiKey PIN"
                password()
                isEditable = true
                editableText = AnnotatedString(DOT.repeat(input.text.text.length))
                focused = isFocused
                requestFocus { focus.requestFocus() }
                setText { input.type(it, replace = true) }
                insertTextAtCursor { input.type(it, replace = false) }
            },
        textStyle = MaterialTheme.typography.titleLarge.copy(color = colors.onSurface, letterSpacing = 4.sp),
        cursorBrush = SolidColor(colors.primary),
        onKeyboardAction = { input.submit() },
        decorator = { field ->
            Column(
                Modifier
                    .border(2.dp, if (isFocused) colors.primary else colors.outline, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) { field() }
        },
    )
}

/** For accessibility services. */
private fun PinInput.type(typed: AnnotatedString, replace: Boolean): Boolean {
    text.edit {
        if (replace) replace(0, length, typed) else replace(selection.min, selection.max, typed)
    }
    return true
}

private const val DOT = "•"

/** How many attempts a card gives. With all of them left there is nothing to say. */
private const val ALL_ATTEMPTS = 3
