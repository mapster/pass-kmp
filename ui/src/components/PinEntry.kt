package no.rosbach.pass.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.placeCursorAtEnd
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.insertTextAtCursor
import androidx.compose.ui.semantics.isEditable
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.requestFocus
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose

/**
 * Asks for the PIN of the card in a field, and answers [prompt] with it on Enter. It takes the focus when it appears,
 * and is emptied when it goes away. Esc is for whoever shows it.
 *
 * ## String exposure
 *
 * What is typed goes to the [Pin] as characters, without a `String` on the way. But Compose keeps the text of a field
 * in `String`s and buffers that can't be wiped: one for every change of the text, and those of the undo history. They
 * are let go of as soon as the PIN is sent or the field goes away, and stay in memory until they are collected. The
 * same goes for the key events, and for what an input method or an accessibility service puts in the field, or tries to
 * put in the search field of the popup before this one has the focus. None of this goes for a [PinPad].
 */
@Composable
fun PinEntry(prompt: PinPrompt) {
    val input = remember(prompt) { PinInput(prompt) }
    val focus = remember { FocusRequester() }
    PinEntry(input) { PinField(input, focus) }
}

/** The PIN that is being typed for [prompt]. */
internal class PinInput(val prompt: PinPrompt) {
    val text = TextFieldState()

    /** What is typed on a pad, which takes the place of the field. */
    val digits = TypedDigits()

    /** Whether the field has the focus, and so gets what is typed. */
    var isFocused by mutableStateOf(false)

    /** Adds [char] at the end, for one that was typed before the field had the focus. */
    fun type(char: Char) = text.edit {
        append(char)
        placeCursorAtEnd()
    }

    /** Answers the prompt with what is typed, which is gone here then. Nothing is no answer, so that does nothing. */
    fun submit() {
        val typed = text.text
        val pin = if (digits.count > 0) digits.take() else Pin(CharArray(typed.length) { typed[it] })
        clear()
        if (pin.chars.isNotEmpty()) prompt.submit(pin)
    }

    /** Also forgets what undoing would bring back. */
    fun clear() {
        digits.clear()
        text.clearText()
        text.undoState.clearHistory()
    }
}

/**
 * Asks for the PIN, which [typing] has the user type. [error] is why the last one didn't do, and shows above it in
 * place of the attempts that are left. [subject] says what the PIN is for.
 */
@Composable
internal fun PinEntry(
    input: PinInput,
    error: String? = null,
    subject: @Composable () -> Unit = {},
    typing: @Composable () -> Unit,
) = key(input) {
    DisposableEffect(input) { onDispose(input::clear) }
    Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (error != null) {
            Text(
                text = error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium,
            )
        }
        Text(
            text = when (input.prompt.request.purpose) {
                PinPurpose.DECRYPT -> "YubiKey PIN"
                PinPurpose.AUTHENTICATE -> "YubiKey PIN to sync"
            },
            style = MaterialTheme.typography.titleMedium,
        )
        subject()
        typing()
        val left = input.prompt.request.lastKnownRetriesLeft
        if (error == null && left != null && left < ALL_ATTEMPTS) {
            Text(
                text = when (left) {
                    // It may have been unblocked since, or be another card.
                    0 -> "The PIN was blocked the last time."
                    1 -> "1 attempt left before the PIN is blocked."
                    else -> "$left attempts left."
                },
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** For a keyboard, also that on the screen of a phone. It takes the [focus]. */
@Composable
internal fun PinField(input: PinInput, focus: FocusRequester) {
    val colors = MaterialTheme.colorScheme
    DisposableEffect(input) {
        focus.requestFocus()
        onDispose { input.isFocused = false }
    }
    BasicSecureTextField(
        state = input.text,
        modifier = Modifier
            .width(260.dp)
            .focusRequester(focus)
            .onFocusChanged { input.isFocused = it.isFocused }
            .onEnter { input.submit() }
            // First of what sets semantics, so that it replaces those of the field, which have the PIN in plain text.
            .clearAndSetSemantics {
                contentDescription = "YubiKey PIN"
                password()
                isEditable = true
                editableText = AnnotatedString(DOT.repeat(input.text.text.length))
                focused = input.isFocused
                requestFocus { focus.requestFocus() }
                setText { input.type(it, replace = true) }
                insertTextAtCursor { input.type(it, replace = false) }
            },
        textStyle = MaterialTheme.typography.titleLarge.copy(color = colors.onSurface, letterSpacing = 4.sp),
        cursorBrush = SolidColor(colors.primary),
        // A keyboard on the screen should neither learn nor correct it.
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        onKeyboardAction = { input.submit() },
        decorator = { field ->
            Box(
                modifier = Modifier
                    .border(2.dp, if (input.isFocused) colors.primary else colors.outline, RoundedCornerShape(8.dp))
                    .height(48.dp)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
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

internal const val DOT = "•"

/** How many attempts a card gives. With all of them left there is nothing to say. */
private const val ALL_ATTEMPTS = 3
