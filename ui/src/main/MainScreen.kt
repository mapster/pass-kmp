package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.HotkeyStatus
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.health.StoreHealth
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.text.failure
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.notRepaired
import no.rosbach.pass.app.text.recordedMessage
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.ui.StartAtLogin
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PinOverlay
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.now
import no.rosbach.pass.ui.edit.EditScreen
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * The entries on the left, and on the right the selected one, the form for the draft, the settings, the entries in
 * conflict, or the health of the store, with the sync below it. Esc goes back from what is going on, then from a
 * question, the form and the others.
 *
 * For [waitingCopy], see `AppScreen`. [onQuit] ends the app. While [isQuitWanted], it is called if there is no changed
 * draft, or when the user has discarded that. Otherwise [onStay] is. For [chooseFile], [hotkey] and
 * [startAtLogin], see `AppScreen`.
 */
@Composable
internal fun MainScreen(
    model: MainModel,
    waitingCopy: Copied? = null,
    isQuitWanted: Boolean = false,
    onStay: () -> Unit = {},
    chooseFile: (suspend () -> Path?)? = null,
    hotkey: HotkeyStatus? = null,
    startAtLogin: StartAtLogin? = null,
    onQuit: () -> Unit,
) {
    val state = rememberMainState(model, isQuitWanted, onStay, chooseFile, onQuit)
    Box(Modifier.onPreviewKeyEvent(state::onKey)) {
        PinOverlay(state.phases, state::phase, state::back) { guard ->
            WideMain(state, waitingCopy, guard) { MainContent(state, guard, hotkey, startAtLogin, onQuit) }
        }
    }
}

/** The entry, or what has taken its place. */
@Composable
private fun MainContent(
    state: MainState,
    guard: PinGuard,
    hotkey: HotkeyStatus?,
    startAtLogin: StartAtLogin?,
    onQuit: () -> Unit,
) {
    val model = state.model
    val draft = state.draft
    val fields = state.fields
    when {
        state.panel == Panel.SETTINGS ->
            SettingsPanel(model, guard, hotkey, startAtLogin, onHealth = state::showHealth, onQuit = onQuit)
        state.panel == Panel.HEALTH -> HealthScreen(model, guard)
        state.panel == Panel.CONFLICTS -> ConflictScreen(model.conflicts, guard)
        draft != null && fields != null -> key(draft.draftNumber) {
            EditScreen(model, draft, fields, state.isLeavingForm, state.actions, guard)
        }
        else -> EntryDetails(model.browser.state.collectAsState().value, model, guard, onEdit = state::edit)
    }
}

/** The question about a key, which takes the room of the warnings about them, and what came of the last one. */
@Composable
internal fun NotesAbove(state: MainState, guard: PinGuard) {
    val keys = state.keys
    keys.asked?.let { KeyQuestion(it, keys, guard) } ?: KeyWarnings(state.model, keys)
    KeyNote(keys)
}

/** What the user should know, whatever is shown. */
@Composable
internal fun NotesBelow(model: MainModel, waitingCopy: Copied?) {
    FailedChange(model.browser)
    FailedRepairs(model.health)
    FilesPutBack(model)
    ChangeNote(model.changeNote.collectAsState().value)
    ClipboardNote(model.clipboard, waitingCopy)
}

@Composable
internal fun MainSync(state: MainState, guard: PinGuard) = SyncPanel(
    model = state.model,
    guard = guard,
    isPuttingBack = state.isPuttingBack,
    onPutBack = state.onPutBack,
    onChoose = state::showConflicts.takeIf { state.panel != Panel.CONFLICTS },
)

/** Tells that a rename or deletion failed after its question was left, until the user has read it. */
@Composable
private fun FailedChange(browser: Browser) {
    val failure = browser.failedChange.collectAsState().value?.failure() ?: return
    HorizontalDivider()
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        ScrollArea(Modifier.weight(1f).heightIn(max = 96.dp), PaddingValues(vertical = 8.dp)) { ErrorText(failure) }
        TextButton(browser::dismissFailure) { Text("Dismiss") }
    }
}

/** Tells which entries weren't repaired although the user wanted that, until the user has read it. */
@Composable
private fun FailedRepairs(health: StoreHealth) {
    val failed = health.state.collectAsState().value.failed
    if (failed.isEmpty()) return
    HorizontalDivider()
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        ScrollArea(Modifier.weight(1f).heightIn(max = 96.dp), PaddingValues(vertical = 8.dp)) {
            for ([name, error] in failed) ErrorText(error.notRepaired(name))
        }
        TextButton(health::dismissFailures) { Text("Dismiss") }
    }
}

/** Tells where the files are that were taken out of the store, or why some couldn't be, until the user has read it. */
@Composable
private fun FilesPutBack(model: MainModel) {
    val outcomes = model.setAside.collectAsState().value
    if (outcomes.isEmpty()) return
    HorizontalDivider()
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        ScrollArea(Modifier.weight(1f).heightIn(max = 96.dp), PaddingValues(vertical = 8.dp)) {
            for (outcome in outcomes) when (outcome) {
                is Outcome.Ok -> PlainText(outcome.value.message())
                is Outcome.Err -> ErrorText(outcome.error.message())
            }
        }
        TextButton(onClick = { model.dismissSetAside(outcomes) }) { Text("Dismiss") }
    }
}

/** Tells that the last change is saved, although the files don't have it yet. That is no error, nor shown as one. */
@Composable
private fun ChangeNote(failure: GitIoFailure?) {
    if (failure == null) return
    HorizontalDivider()
    ScrollArea(Modifier.heightIn(max = 96.dp), PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            text = failure.recordedMessage(),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** All that is wrong with the keys, in the order of the warnings, and what can be done about it. */
@Composable
private fun KeyWarnings(model: MainModel, keys: KeyActions) {
    val warnings by model.keyWarnings.collectAsState()
    val untrusted by model.untrustedKeys.collectAsState()
    val broken by model.brokenKeys.collectAsState()
    if (warnings.isEmpty() && broken.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    ScrollArea(Modifier.heightIn(max = 120.dp), PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        for (warning in warnings) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = warning.message(),
                    modifier = Modifier.weight(1f),
                    color = if (warning is KeyWarning.ExpiresSoon) colors.onSurface else colors.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                when (warning) {
                    is KeyWarning.NotFound -> ImportButton("Import key…", warning.recipient, keys)
                    is KeyWarning.Untrusted -> Column(horizontalAlignment = Alignment.End) {
                        TextButton(onClick = { keys.ask(warning.recipient) }, enabled = !keys.isBusy) { Text("Trust…") }
                        // Or a wrong file would leave no way but to trust what was in it.
                        if (untrusted.any { it.isLocal && it.fingerprint == warning.fingerprint }) {
                            ImportButton("Import another key…", warning.recipient, keys)
                        }
                    }
                    is KeyWarning.Revoked, is KeyWarning.Expired, is KeyWarning.ExpiresSoon -> Unit
                }
            }
        }
        for (error in broken) Text(error.message(), color = colors.error, style = MaterialTheme.typography.bodySmall)
    }
    HorizontalDivider()
}

@Composable
private fun ImportButton(label: String, recipient: String, keys: KeyActions) {
    if (keys.canImport) TextButton(onClick = { keys.import(recipient) }, enabled = !keys.isBusy) { Text(label) }
}

/** Tells why no key was imported, or what to know about one that was, or is trusted, until the user has read it. */
@Composable
private fun KeyNote(keys: KeyActions) {
    val error = keys.importError
    val note = keys.note
    if (error == null && note == null) return
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        ScrollArea(Modifier.weight(1f).heightIn(max = 96.dp), PaddingValues(vertical = 8.dp)) {
            if (error != null) ErrorText(error.message())
            if (note != null) NoteText(note, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        TextButton(keys::dismiss) { Text("Dismiss") }
    }
    HorizontalDivider()
}

/** Tells that something was copied, until that is gone, or what it still takes for other programs to get it. */
@Composable
private fun ClipboardNote(clipboard: SecretClipboard, waiting: Copied?) {
    val clearsAt = clipboard.clearsAt.collectAsState().value ?: return
    val isHandedOver by clipboard.isHandedOver.collectAsState()
    val text = when {
        isHandedOver -> {
            val left = (clearsAt - now(1.seconds)).inWholeSeconds.coerceAtLeast(0)
            "Copied. Cleared from the clipboard in $left s."
        }
        waiting != null -> {
            val from = waiting.entry?.let { "from ${it.path.forDisplay()}" } ?: "the new password"
            "Ready to copy $from. Click this window to finish."
        }
        else -> return
    }
    NoteText(text, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
}
