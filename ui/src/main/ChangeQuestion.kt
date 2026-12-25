package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.then
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.requestFocus
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.ChangeState
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.portabilityWarning
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.fromInput
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.OnOneLine
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.Question
import no.rosbach.pass.ui.components.forgetsUndo
import no.rosbach.pass.ui.components.onEnter

/** Asks for the new name of the entry, or whether to delete it. */
@Composable
internal fun ChangeQuestion(change: ChangeState, browser: Browser, guard: PinGuard) = when (change) {
    is ChangeState.Renaming -> key(change.name) { RenameQuestion(change, browser, guard) }
    is ChangeState.Deleting -> Question(
        text = "Delete ${change.name.path.forDisplay()}? It stays in the git history.",
        guard = guard,
        error = change.error?.message(),
    ) {
        // It would fail in the same way, as this is about the version that was there when it was asked.
        if (change.error == null) {
            OutlinedButton(browser::confirmDelete, enabled = !change.isBusy) { Text("Delete") }
        }
        TextButton(browser::cancelChange, enabled = !change.isBusy) { Text("Cancel") }
    }
}

@Composable
private fun RenameQuestion(change: ChangeState.Renaming, browser: Browser, guard: PinGuard) {
    val present = change.name.path
    val text = remember { TextFieldState(present) }
    val focus = remember { FocusRequester() }
    val rename = { browser.confirmRename(text.text.toString()) }
    Question("Rename ${present.forDisplay()}", guard, error = change.error?.message(), content = {
        OutlinedTextField(
            state = text,
            modifier = Modifier.fillMaxWidth().focusRequester(focus).forgetsUndo(text).onEnter(rename),
            readOnly = change.isBusy,
            label = { Text("New name") },
            isError = change.error != null,
            inputTransformation = remember(guard) { guard.guard.then(OnOneLine) },
            lineLimits = TextFieldLineLimits.SingleLine,
        )
        val typed = text.text.toString()
        val name = if (typed == present) null else EntryName.fromInput(typed, emptyList()) as? Outcome.Ok
        name?.value?.portabilityWarning()?.let { NoteText(it) }
    }) {
        OutlinedButton(rename, enabled = !change.isBusy) { Text("Rename") }
        TextButton(browser::cancelChange, enabled = !change.isBusy) { Text("Cancel") }
    }
    // After the question has taken it.
    LaunchedEffect(focus) { if (guard.takesTyping) focus.requestFocus() }
}
