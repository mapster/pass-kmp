package no.rosbach.pass.ui.edit

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.then
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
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
import kotlinx.coroutines.flow.map
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.exactStyle
import no.rosbach.pass.ui.components.forgetsUndo
import no.rosbach.pass.ui.components.hasLineBreak

/**
 * The password of the draft, which only shows, and is only in the semantics tree, while [isShown]. Text with a line
 * break isn't taken, as a password can't have one: it says so, and nothing is changed. For what stays in memory, see
 * [DraftFields].
 */
@Composable
internal fun PasswordField(fields: DraftFields, isShown: Boolean, guard: PinGuard, problem: String?) = Column(
    verticalArrangement = Arrangement.spacedBy(4.dp),
) {
    val text = fields.password
    val focus = remember { FocusRequester() }
    var isFocused by remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val transformation = remember(fields, guard) {
        guard.guard.then(fields.whileEditing).then(
            InputTransformation {
                val ranges = (0..<changes.changeCount).map { changes.getRange(it) }
                fields.isPasswordRefused = ranges.any { hasLineBreak(asCharSequence().subSequence(it.min, it.max)) }
                if (fields.isPasswordRefused) revertAllChanges()
            },
        )
    }

    /** For accessibility services. */
    fun type(typed: AnnotatedString, replace: Boolean): Boolean {
        if (!guard.takesTyping || fields.isSaving) return false
        fields.isPasswordRefused = hasLineBreak(typed)
        if (fields.isPasswordRefused) return false
        text.edit { if (replace) replace(0, length, typed) else replace(selection.min, selection.max, typed) }
        return true
    }

    BasicSecureTextField(
        state = text,
        modifier = Modifier
            .fillMaxWidth()
            // Room for the label, as in the other fields.
            .padding(top = 8.dp)
            .focusRequester(focus)
            .onFocusChanged { isFocused = it.isFocused }
            .forgetsUndo(text)
            // First of what sets semantics, so that it replaces those of the field, which have it in plain text.
            .clearAndSetSemantics {
                contentDescription = "Password"
                if (!isShown) password()
                isEditable = true
                val typed = text.text
                editableText = AnnotatedString(if (isShown) typed.toString() else "•".repeat(typed.length))
                focused = isFocused
                requestFocus { focus.requestFocus() }
                setText { type(it, replace = true) }
                insertTextAtCursor { type(it, replace = false) }
            },
        readOnly = fields.isSaving,
        inputTransformation = transformation,
        textStyle = exactStyle().copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        interactionSource = interactions,
        textObfuscationMode = if (isShown) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        decorator = OutlinedTextFieldDefaults.decorator(
            state = text,
            enabled = true,
            lineLimits = TextFieldLineLimits.SingleLine,
            outputTransformation = null,
            interactionSource = interactions,
            label = { Text("Password") },
            isError = problem != null || fields.isPasswordRefused,
        ),
    )
    if (fields.isPasswordRefused) {
        ErrorText("That text has a line break, which a password can't have. Nothing was changed.")
    }
    if (problem != null) ErrorText(problem)
}
