package no.rosbach.pass.ui.edit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.then
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.requestFocus
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.edit.EditorPhase
import no.rosbach.pass.app.edit.EditorState
import no.rosbach.pass.app.edit.EntryEditor
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.notSavedMessage
import no.rosbach.pass.app.text.question
import no.rosbach.pass.app.text.renewHint
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.components.Buttons
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.OnOneLine
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.Question
import no.rosbach.pass.ui.components.RestingPlace
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.exactStyle
import no.rosbach.pass.ui.components.forgetsUndo

/** What the user can do with the form, besides typing. */
internal interface EditActions {
    fun save()

    /** Leaves the form, after a question if that would lose something. */
    fun cancel()

    /** The answers to that question. */
    fun keepEditing()
    fun discard()
}

/**
 * The form for the draft in the editor of [model], whose state is [state]. It takes the place of the entry. [fields]
 * are made for that draft. While [isLeaving], it asks whether to discard the changes.
 *
 * What it asks or tells about the draft as a whole is above the fields, and the buttons are below them, so that both
 * can always be seen.
 */
@Composable
internal fun EditScreen(
    model: MainModel,
    state: EditorState,
    fields: DraftFields,
    isLeaving: Boolean,
    actions: EditActions,
    guard: PinGuard,
) = Column(Modifier.fillMaxSize()) {
    val editor = model.editor
    val isSaving = state.phase == EditorPhase.Saving
    val place = remember { RestingPlace() }
    val nameFocus = remember { FocusRequester() }
    val otherLinesFocus = remember { FocusRequester() }
    var areLinesWanted by remember { mutableStateOf(false) }

    // Again when a save has ended, for what the draft didn't take meanwhile.
    LaunchedEffect(fields, isSaving) { fields.pushChanges() }
    LaunchedEffect(fields, state.passwordNumber) { fields.follow(state) }
    val isAsking = isLeaving && !isSaving || state.asks
    LaunchedEffect(isAsking) {
        // Not from the PIN field.
        if (isAsking || !guard.takesTyping) return@LaunchedEffect
        guard.rest(place)
        if (state.editing == null && !state.isDirty) nameFocus.requestFocus()
    }

    LaunchedEffect(areLinesWanted, state.areOtherLinesShown) {
        if (!areLinesWanted || !state.areOtherLinesShown) return@LaunchedEffect
        areLinesWanted = false
        // The button that was pressed is gone.
        if (guard.takesTyping) otherLinesFocus.requestFocus()
    }

    if (isLeaving && !isSaving) LeaveQuestion(state, actions, guard) else PhaseQuestion(state, editor, actions, guard)
    ScrollArea(Modifier.weight(1f)) {
        Text(
            text = state.editing?.let { "Edit ${it.path.forDisplay()}" } ?: "New entry",
            modifier = place.modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge.copy(textDirection = TextDirection.Ltr),
        )
        if (state.editing == null) {
            LineField(fields.name, "Name", fields, guard, Modifier.focusRequester(nameFocus), isError = state.showsName)
            if (state.showsName) state.nameProblem?.let { ErrorText(it) }
            state.nameWarning?.let { NoteText(it) }
        }
        Password(model, state, fields, guard)
        LineField(fields.login, "Login", fields, guard)
        LineField(fields.url, "URL", fields, guard)
        if (state.areOtherLinesShown) {
            OtherLines(fields, guard, otherLinesFocus)
        } else {
            HiddenLines {
                editor.showOtherLines()
                areLinesWanted = true
            }
        }
        if (state.losesBytes) {
            ErrorText(
                "A line that you changed has bytes that aren't text, shown as \uFFFD. If you save it with that, those " +
                    "bytes are replaced.",
            )
        }
    }
    HorizontalDivider()
    Row(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(actions::save, enabled = state.canSave && !isSaving) { Text("Save") }
        OutlinedButton(actions::cancel, enabled = !isSaving) { Text("Cancel") }
        val note = if (isSaving) "Saving…" else state.missing
        if (note != null) NoteText(note, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

/** Whether [PhaseQuestion] has something that waits for an answer. */
private val EditorState.asks: Boolean
    get() = when (val phase = phase) {
        is EditorPhase.ConfirmExpired -> true
        is EditorPhase.Failed -> phase.error is EntryChanged || phase.error is EntryNotFound
        EditorPhase.Editing, EditorPhase.Saving -> false
    }

/** Whether there is a name to say something about. The start of one, such as `personal/`, isn't wrong yet. */
internal val EditorState.showsName: Boolean
    get() = nameProblem != null && draft.name.isNotBlank() && !draft.name.endsWith('/')

/** What must be there before it can be saved, when nothing else says so. */
private val EditorState.missing: String?
    get() = when {
        canSave || showsName || passwordProblem != null -> null
        nameProblem == null -> "Enter a password."
        hasPassword -> "Enter a name."
        else -> "Enter a name and a password."
    }

/** It takes the place of [PhaseQuestion], so it also tells that the last save failed. */
@Composable
private fun LeaveQuestion(state: EditorState, actions: EditActions, guard: PinGuard) = Question(
    text = "Discard your changes?",
    guard = guard,
    error = state.notSavedMessage(),
) {
    OutlinedButton(actions::keepEditing) { Text("Keep editing") }
    TextButton(actions::discard) { Text("Discard") }
}

/** What came of saving, when it isn't saved. */
@Composable
private fun PhaseQuestion(state: EditorState, editor: EntryEditor, actions: EditActions, guard: PinGuard) {
    when (val phase = state.phase) {
        EditorPhase.Editing, EditorPhase.Saving -> Unit
        is EditorPhase.ConfirmExpired -> Question(phase.keys.question(), guard, note = phase.keys.renewHint()) {
            OutlinedButton(editor::confirmExpired) { Text("Encrypt anyway") }
            TextButton(editor::dismiss) { Text("Cancel") }
        }
        is EditorPhase.Failed -> when (val error = phase.error) {
            is EntryChanged ->
                Question(error.message(), guard, note = "The other version stays in the git history.") {
                    OutlinedButton(editor::replaceNewer) { Text("Replace it with mine") }
                    TextButton(actions::discard) { Text("Discard mine") }
                }
            is EntryNotFound -> Question(error.message(), guard) {
                OutlinedButton(editor::saveAsNew) { Text("Save as a new entry") }
                TextButton(actions::discard) { Text("Discard mine") }
            }
            else -> {
                ScrollArea(Modifier.heightIn(max = 160.dp), PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                    ErrorText(error.message())
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun Password(model: MainModel, state: EditorState, fields: DraftFields, guard: PinGuard) {
    var isGenerating by remember { mutableStateOf(false) }
    val isSaving = state.phase == EditorPhase.Saving
    PasswordField(fields, state.isPasswordShown, guard, state.passwordProblem)
    if (!state.isPasswordExact) {
        NoteText(
            "The password has bytes that aren't text, so it can't be shown as it is. It is kept unless you type a new " +
                "one.",
        )
    }
    Buttons {
        TextButton(onClick = { model.editor.showPassword(!state.isPasswordShown) }) {
            Text(if (state.isPasswordShown) "Hide" else "Show")
        }
        TextButton(
            onClick = {
                fields.push()
                model.copyDraftPassword()
            },
            enabled = state.hasPassword && state.isPasswordExact,
        ) { Text("Copy") }
        TextButton(onClick = { isGenerating = !isGenerating }) {
            Text(if (isGenerating) "Close generator" else "Generate")
        }
    }
    model.draftCopyError.collectAsState().value?.let { ErrorText(it.message()) }
    if (isGenerating) {
        GeneratorPanel(model.settings.value.generator.toOptions(), isSaving, guard, model.editor::generate)
    }
}

/** Nothing in the form is prose, so a keyboard that corrects words would only change what was meant. */
private val EXACT = KeyboardOptions(autoCorrectEnabled = false)

@Composable
internal fun LineField(
    text: TextFieldState,
    label: String,
    fields: DraftFields,
    guard: PinGuard,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
) = OutlinedTextField(
    state = text,
    modifier = modifier.fillMaxWidth().forgetsUndo(text),
    readOnly = fields.isSaving,
    label = { Text(label) },
    isError = isError,
    keyboardOptions = EXACT,
    inputTransformation = remember(fields, guard) { guard.guard.then(fields.whileEditing).then(OnOneLine) },
    lineLimits = TextFieldLineLimits.SingleLine,
)

/** For a field that can have secrets, such as recovery codes. See [Device.unlearned][no.rosbach.pass.ui.Device]. */
@Composable
private fun Unlearned(content: @Composable () -> Unit) {
    val asking = LocalDevice.current.unlearned ?: return content()
    InterceptPlatformTextInput(asking, content)
}

/** Takes the place of [OtherLines] while those are hidden. */
@Composable
private fun HiddenLines(onShow: () -> Unit) = Buttons {
    NoteText("The other lines are hidden.")
    TextButton(onShow) { Text("Show other lines") }
}

/** Tab goes on from here too, as from the other fields. */
@Composable
private fun OtherLines(fields: DraftFields, guard: PinGuard, requester: FocusRequester) {
    val focus = LocalFocusManager.current
    Unlearned {
        OutlinedTextField(
            state = fields.otherLines,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(requester)
                .forgetsUndo(fields.otherLines)
                .onPreviewKeyEvent { event ->
                    if (event.key != Key.Tab) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) {
                        focus.moveFocus(if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
                    }
                    true
                },
            readOnly = fields.isSaving,
            textStyle = exactStyle(),
            label = { Text("Other lines") },
            keyboardOptions = EXACT,
            inputTransformation = remember(fields, guard) { guard.guard.then(fields.whileEditing) },
            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 4, maxHeightInLines = 12),
        )
    }
}
