package no.rosbach.pass.ui.fill

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.edit.EditorState
import no.rosbach.pass.app.fill.NewLogin
import no.rosbach.pass.app.fill.NewLoginState
import no.rosbach.pass.app.fill.OldPassword
import no.rosbach.pass.app.fill.SaveProblem
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.OLD_PASSWORD_GONE
import no.rosbach.pass.app.text.OLD_PASSWORD_NOTE
import no.rosbach.pass.app.text.OLD_PASSWORD_REASON
import no.rosbach.pass.app.text.SENDING_CHANGES
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.insecureNote
import no.rosbach.pass.app.text.label
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.newLoginTitle
import no.rosbach.pass.app.text.question
import no.rosbach.pass.app.text.renewHint
import no.rosbach.pass.app.text.rightEntryQuestion
import no.rosbach.pass.app.text.savedForNote
import no.rosbach.pass.app.text.text
import no.rosbach.pass.app.text.updateForNote
import no.rosbach.pass.ui.components.AskedFor
import no.rosbach.pass.ui.components.Buttons
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PinKeyboard
import no.rosbach.pass.ui.components.PinOverlay
import no.rosbach.pass.ui.components.PinSubject
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.fingerHeight
import no.rosbach.pass.ui.components.workingText
import no.rosbach.pass.ui.edit.DraftFields
import no.rosbach.pass.ui.edit.LineField
import no.rosbach.pass.ui.edit.PasswordField
import no.rosbach.pass.ui.edit.showsName

/**
 * One draft of a login for a site or an app, which calls itself [appName], in a small window over that. With
 * [isFilling], the form there gets it once it is saved, and with [hasUsernameField], the user name too. With
 * [hasOldPasswordField], it gets the password that an update replaces. [onDiscard] is when the user doesn't want it,
 * and has said so if the password may be in use. When [NewLogin.state] has come to an end, this shows nothing, and
 * whoever shows this is to go.
 */
@Composable
fun NewLoginScreen(
    model: NewLogin,
    appName: String,
    isFilling: Boolean,
    hasUsernameField: Boolean,
    hasOldPasswordField: Boolean,
    onDiscard: () -> Unit,
) {
    val title = remember(model, appName) { model.target.newLoginTitle(appName, model.isTyped) }
    var isLeaving by remember(model) { mutableStateOf(false) }
    val asked = remember(model) {
        object : AskedFor {
            @Composable
            override fun canStopUse(phase: QuickPhase) =
                model.cardUse.collectAsState().value != null || phase is QuickPhase.Working

            override fun stop() = model.stopAsked()
        }
    }
    val leave = {
        when {
            isLeaving -> isLeaving = false
            model.back() -> {}
            model.mayBeInUse -> isLeaving = true
            else -> onDiscard()
        }
    }
    PinOverlay(
        phases = model.phase,
        phase = model.phase::value,
        asked = asked,
        onBack = { true.also { leave() } },
        canGoBack = true,
        keyboard = PinKeyboard(model.settings.collectAsState().value.pinKeyboard, model::choosePinKeyboard),
        cardSince = model.cardBusySince,
        cardMustStay = model.isCardNeeded,
        purpose = title,
        tapNote = TAKE_AWAY_FIRST,
    ) { guard ->
        val state by model.state.collectAsState()
        val draft by model.editor.state.collectAsState()
        val shown = draft
        when (val state = state) {
            is NewLoginState.Open -> if (shown != null) Window {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Title(title)
                    val sheet = Sheet(
                        model, state, shown, appName, isFilling, hasUsernameField, hasOldPasswordField, guard,
                    )
                    when {
                        isLeaving && !state.isBusy ->
                            Leaving(model.isTyped, onKeep = { isLeaving = false }, onDiscard)
                        else -> sheet.Content(leave)
                    }
                }
            }
            is NewLoginState.Sending -> Window {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Title(title)
                    PinSubject(state.entry.path.forDisplay())
                    PlainText(
                        "It is saved. $SENDING_CHANGES", Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Buttons { Button({ model.stopSending() }) { Text(if (isFilling) "Fill now" else "Close") } }
                }
            }
            is NewLoginState.Saved, NewLoginState.Discarded -> {}
        }
    }
}

/** It takes the place of the draft, so that nothing else can be pressed. */
@Composable
private fun Leaving(isTyped: Boolean, onKeep: () -> Unit, onDiscard: () -> Unit) {
    PlainText(
        if (isTyped) "Discard this login? It isn't saved." else "Discard this password? It isn't saved.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    Buttons {
        Button(onKeep) { Text("Keep it") }
        TextButton(onDiscard) { Text("Discard") }
    }
}

/** What shows of the [draft] in [model], whose state is [state]. */
private class Sheet(
    private val model: NewLogin,
    private val state: NewLoginState.Open,
    private val draft: EditorState,
    private val appName: String,
    private val isFilling: Boolean,
    private val hasUsernameField: Boolean,
    private val hasOldPasswordField: Boolean,
    private val guard: PinGuard,
) {
    @Composable
    fun Content(onCancel: () -> Unit) {
        val fields = remember(model, draft.draftNumber) { DraftFields(model.editor, draft) }
        DisposableEffect(fields) { onDispose { fields.leave() } }
        // Again when a save has ended, for what the draft didn't take meanwhile.
        LaunchedEffect(fields, state.isBusy) { fields.pushChanges() }
        LaunchedEffect(fields, draft.passwordNumber) { fields.follow(draft) }

        val updates = state.updates
        if (updates == null) {
            LineField(fields.name, "Name", fields, guard, isError = draft.showsName)
            if (draft.showsName) draft.nameProblem?.let { ErrorText(it) }
            draft.nameWarning?.let { NoteText(it) }
            LineField(fields.login, "User name", fields, guard)
        } else {
            PinSubject(updates.path.forDisplay())
            PlainText("Only the password of this entry is replaced. Its other lines stay as they are.")
            model.knownUsername(draft)?.let { PlainText(updateForNote(it)) }
        }
        Password(fields)
        if (isFilling) model.target.insecureNote()?.let { ErrorText(it) }
        if (isFilling && hasUsernameField) NoteText("The user name is filled in too, in place of what is there.")
        if (isFilling && hasOldPasswordField && updates != null) {
            val old = state.old
            if (old == null) NoteText(OLD_PASSWORD_NOTE) else OldPasswords(old)
        }
        NoteText(savedForNote(model.target, appName, model.isRemembered))
        Problem()
        Answers(fields, onCancel)
        if (updates == null && model.existing.isNotEmpty()) Existing()
    }

    /** The user has to know which one the site takes. */
    @Composable
    private fun OldPasswords(chosen: OldPassword) = Column(Modifier.selectableGroup()) {
        PlainText("The old password is filled in too:")
        for (old in OldPassword.entries) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .fingerHeight()
                    .selectable(old == chosen, enabled = !state.isBusy, role = Role.RadioButton) {
                        guard.rest()
                        model.chooseOld(old)
                    },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(old == chosen, onClick = null, enabled = !state.isBusy)
                Text(old.label, style = MaterialTheme.typography.bodyMedium)
            }
        }
        NoteText(OLD_PASSWORD_REASON)
    }

    @Composable
    private fun Password(fields: DraftFields) {
        PasswordField(fields, draft.isPasswordShown, guard, draft.passwordProblem)
        Buttons {
            TextButton({ model.showPassword(!draft.isPasswordShown) }) {
                Text(if (draft.isPasswordShown) "Hide" else "Show")
            }
            TextButton({ fields.push(); model.copyPassword() }, enabled = draft.hasPassword) { Text("Copy") }
            // The site has the typed one already, and there would be no way back to it.
            if (!model.isTyped) {
                TextButton({ model.generateAgain() }, enabled = !state.isBusy) { Text("Generate again") }
            }
        }
        model.copyError.collectAsState().value?.let { ErrorText(it.message()) }
    }

    @Composable
    private fun Problem() = when (val problem = state.problem) {
        null -> {}
        is SaveProblem.Expired -> {
            ErrorText(problem.keys.question())
            NoteText(problem.keys.renewHint())
        }
        is SaveProblem.NotSaved -> ErrorText(problem.error.message())
        is SaveProblem.NotOpened -> ErrorText(problem.error.message())
        is SaveProblem.OtherUser -> ErrorText(problem.text())
        is SaveProblem.Unsure -> PlainText(
            model.target.rightEntryQuestion(appName), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        SaveProblem.OldPasswordGone -> ErrorText(OLD_PASSWORD_GONE)
    }

    @Composable
    private fun Answers(fields: DraftFields, onCancel: () -> Unit) {
        val updates = state.updates
        val canUpdate = draft.hasPassword && draft.passwordProblem == null && !state.isBusy
        if (state.isBusy) {
            val working = model.phase.collectAsState().value as? QuickPhase.Working
            PlainText(
                if (working == null) "Saving…" else workingText(working.since),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Buttons {
            when {
                state.problem is SaveProblem.Unsure -> {
                    Button({ guard.rest(); fields.push(); model.confirmGuess() }, enabled = canUpdate) {
                        Text(if (isFilling) "Fill in" else "Update anyway")
                    }
                    SaveAsAnother()
                }
                state.problem is SaveProblem.OtherUser -> {
                    OutlinedButton({ guard.rest(); fields.push(); model.updateAnyway() }, enabled = canUpdate) {
                        Text("Update anyway")
                    }
                    SaveAsAnother()
                }
                state.problem is SaveProblem.Expired ->
                    OutlinedButton({ guard.rest(); fields.push(); model.confirmExpired() }) { Text("Encrypt anyway") }
                updates == null -> Button(
                    onClick = { guard.rest(); fields.push(); model.save() },
                    enabled = draft.canSave && !state.isBusy,
                ) { Text(if (isFilling) "Save and fill" else "Save") }
                else -> {
                    Button(
                        onClick = { guard.rest(); fields.push(); model.update(updates) },
                        enabled = canUpdate,
                    ) { Text(if (isFilling) "Update and fill" else "Update") }
                    SaveAsAnother()
                }
            }
            // What is being saved may be saved already.
            if (!state.isBusy) TextButton(onCancel) { Text("Cancel") }
        }
    }

    @Composable
    private fun SaveAsAnother() =
        TextButton({ guard.rest(); model.choose(null) }, enabled = !state.isBusy) { Text("Save as another") }

    /** Instead of a new entry. The names are there in full, as the user has to know which one it is. */
    @Composable
    private fun Existing() {
        NoteText("Or replace the password of an entry:")
        for (entry in model.existing.take(MOST_ENTRIES)) {
            OutlinedButton(
                onClick = { guard.rest(); model.choose(entry) },
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.isBusy,
            ) { Text(entry.path.forDisplay()) }
        }
    }

    private companion object {
        const val MOST_ENTRIES = 5
    }
}

/** Android tells no app of a key that was there before this window. */
internal const val TAKE_AWAY_FIRST = "If it is there already, take it away first."
