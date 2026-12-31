package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import no.rosbach.pass.app.HotkeyStatus
import no.rosbach.pass.app.about.About
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.health.StoreHealth
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.text.failure
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.notRepaired
import no.rosbach.pass.app.text.recordedMessage
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.StartAtLogin
import no.rosbach.pass.ui.components.AskedFor
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PinKeyboard
import no.rosbach.pass.ui.components.PinOverlay
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.now
import no.rosbach.pass.ui.edit.EditScreen
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * The entries on the left, and on the right the selected one, the form for the draft, the settings, the entries in
 * conflict, the health of the store, or what the app contains from others, with the sync below it. Esc goes back from
 * what is going on, then from a question, the form and the others.
 *
 * For [waitingCopy], see `AppScreen`. [onQuit] ends the app. While [isQuitWanted], it is called if there is no changed
 * draft, or when the user has discarded that. Otherwise [onStay] is. For [chooseFile], [discardFile], [hotkey] and
 * [startAtLogin], see `AppScreen`. Without [about], the settings have no button for the licences.
 */
@Composable
internal fun MainScreen(
    model: MainModel,
    waitingCopy: Copied? = null,
    isQuitWanted: Boolean = false,
    onStay: () -> Unit = {},
    chooseFile: (suspend () -> Path?)? = null,
    discardFile: (suspend (Path) -> Unit)? = null,
    hotkey: HotkeyStatus? = null,
    startAtLogin: StartAtLogin? = null,
    about: About? = null,
    onQuit: () -> Unit,
) {
    val state = rememberMainState(model, isQuitWanted, onStay, chooseFile, discardFile, onQuit)
    val device = LocalDevice.current
    val asked = remember(state) {
        object : AskedFor {
            @Composable
            override fun canStopUse(phase: QuickPhase) =
                model.cardUse.collectAsState().value != null || phase is QuickPhase.Working

            override fun stop() = state.stopAsked()
        }
    }
    val scope = rememberCoroutineScope()
    val keyboard = PinKeyboard(model.settings.collectAsState().value.pinKeyboard) { isChosen ->
        // When it can't be saved, the settings stay as they were, and so does this.
        scope.launch { val _ = model.save { it.copy(pinKeyboard = isChosen) } }
    }
    Box(Modifier.onPreviewKeyEvent(state::onKey)) {
        PinOverlay(
            state.phases, state::phase, asked, state::back, state.canGoBack, keyboard = keyboard,
            cardSince = model.cardBusySince,
        ) { guard ->
            if (device.isPhone) PhoneMain(state, waitingCopy, guard, about, onQuit)
            else WideMain(state, waitingCopy, guard) {
                MainContent(state, guard, hotkey, startAtLogin, about, onQuit)
            }
        }
    }
}

/** The layout that fits. What is typed and shown stays when the phone is turned. */
@Composable
private fun PhoneMain(state: MainState, waitingCopy: Copied?, guard: PinGuard, about: About?, onQuit: () -> Unit) {
    val currentOnQuit by rememberUpdatedState(onQuit)
    val content = remember(state, guard, about) {
        movableContentOf { MainContent(state, guard, hotkey = null, startAtLogin = null, about) { currentOnQuit() } }
    }
    val list = rememberLazyListState()
    // That of the whole window, so that nothing moves when the keyboard comes.
    val size = LocalWindowInfo.current.containerDpSize
    val isNarrow = size.width < WIDE || size.height < HIGH
    SideEffect { state.isNarrow = isNarrow }
    if (isNarrow) NarrowMain(state, waitingCopy, guard, list, content)
    else WideMain(state, waitingCopy, guard, content)
}

/** From both on, the list and the entry fit beside each other, with the sync below. A turned phone isn't as high. */
private val WIDE = 720.dp
private val HIGH = 480.dp

/** Whether there is only room for one thing beside another when both are small. */
internal val LocalIsNarrow = compositionLocalOf { false }

/** The entry, or what has taken its place. */
@Composable
private fun MainContent(
    state: MainState,
    guard: PinGuard,
    hotkey: HotkeyStatus?,
    startAtLogin: StartAtLogin?,
    about: About?,
    onQuit: () -> Unit,
) {
    val model = state.model
    val draft = state.draft
    val fields = state.fields
    when {
        state.panel == Panel.SETTINGS -> SettingsPanel(
            model, guard, hotkey, startAtLogin, onHealth = state::showHealth,
            onLicences = if (about != null) state::showLicences else null, onQuit = onQuit,
        )
        state.panel == Panel.LICENCES && about != null -> LicencesScreen(about, guard)
        state.panel == Panel.HEALTH -> HealthScreen(model, guard)
        state.panel == Panel.CONFLICTS -> ConflictScreen(model.conflicts, guard)
        draft != null && fields != null -> key(draft.draftNumber) {
            EditScreen(model, draft, fields, state.isLeavingForm, state.actions, guard)
        }
        else -> EntryDetails(state.entries, model, guard, onEdit = state::edit)
    }
}

/**
 * The question about a key, which takes the room of the warnings about them, and what came of the last one. The
 * warnings only show with [hasWarnings].
 */
@Composable
internal fun NotesAbove(state: MainState, guard: PinGuard, hasWarnings: Boolean = true) {
    val keys = state.keys
    keys.asked?.let { KeyQuestion(it, keys, guard) } ?: if (hasWarnings) KeyWarnings(state.model, keys) else Unit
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
            val isNarrow = LocalIsNarrow.current
            BesideButton {
                Text(
                    text = warning.message(),
                    modifier = if (isNarrow) Modifier.fillMaxWidth() else Modifier.weight(1f),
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

/** A text with a button beside it, or below it when it [is narrow][LocalIsNarrow]. */
@Composable
private fun BesideButton(content: @Composable RowScope.() -> Unit) =
    if (LocalIsNarrow.current) FlowRow(Modifier.fillMaxWidth(), Arrangement.End) { content() }
    else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        content()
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
