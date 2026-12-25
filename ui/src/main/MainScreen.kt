package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.combine
import no.rosbach.pass.app.HotkeyStatus
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.edit.EditorPhase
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
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.ui.StartAtLogin
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinOverlay
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.isShortcut
import no.rosbach.pass.ui.components.now
import no.rosbach.pass.ui.edit.DraftFields
import no.rosbach.pass.ui.edit.EditActions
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
    val browser = model.browser
    val editor = model.editor
    val conflicts = model.conflicts
    val health = model.health
    var panel by remember { mutableStateOf(Panel.ENTRY) }
    var isPuttingBack by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val currentChooseFile by rememberUpdatedState(chooseFile)
    val canChoose = chooseFile != null
    val keys = remember(model, canChoose) {
        KeyActions(model, scope, if (canChoose) suspend { currentChooseFile?.invoke() } else null)
    }
    val draft by editor.state.collectAsState()
    val fields = draft?.let { begun -> remember(begun.draftNumber) { DraftFields(editor, begun) } }
    if (fields != null) DisposableEffect(fields) { onDispose { fields.leave() } }

    /** What to do once the draft is gone. While there is one, the user is asked about it, or it is being saved. */
    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }

    /**
     * Does [then], which puts something else in the place of the form. When that has changes, the user is asked first.
     * When it is being saved, that is waited for. Everything that takes the place of the form goes through here.
     */
    fun leaveForm(then: () -> Unit) {
        fields?.push()
        val state = editor.state.value
        if (state != null && (state.isDirty || state.phase == EditorPhase.Saving)) {
            leaving = then
            return
        }
        leaving = null
        editor.discard()
        then()
    }

    /** As the user does it. It takes the place of quitting, if that was asked about. */
    fun goTo(then: () -> Unit) {
        onStay()
        leaveForm(then)
    }

    fun create() = goTo {
        panel = Panel.ENTRY
        // An entry that isn't shown shouldn't stay open.
        browser.hide()
        val _ = editor.create(browser.state.value.profile)
    }

    /** Does what waited for the draft to be gone. Returns whether there was something. */
    fun goOn(): Boolean {
        val then = leaving ?: return false
        leaving = null
        then()
        return true
    }

    val actions = remember(model, onStay, fields) {
        object : EditActions {
            override fun save() {
                fields?.push()
                val state = editor.state.value ?: return
                editor.save()
                // Without changes, it isn't saved again, and nothing tells that it is done.
                if (!state.isDirty && editor.state.value == null) goOn()
            }

            override fun cancel() = goTo {}

            override fun keepEditing() {
                leaving = null
                onStay()
            }

            override fun discard() {
                editor.discard()
                goOn()
            }
        }
    }

    /** What goes on for the entry, for the versions of one, or for a repair, whichever is shown. */
    fun phase(): QuickPhase = when (panel) {
        Panel.CONFLICTS -> conflicts.state.value.phase
        Panel.HEALTH -> health.state.value.phase
        Panel.ENTRY, Panel.SETTINGS -> browser.state.value.phase
    }

    fun back(): Boolean {
        val editing = draft?.phase
        when {
            keys.asked != null && phase().isResting -> keys.cancel()
            isPuttingBack && phase().isResting -> isPuttingBack = false
            panel == Panel.CONFLICTS && conflicts.back() -> {}
            panel == Panel.HEALTH && health.back() -> {}
            browser.back() -> {}
            // It can't be stopped.
            editing == EditorPhase.Saving -> {}
            draft != null && leaving != null -> actions.keepEditing()
            editing != null && editing != EditorPhase.Editing -> editor.dismiss()
            draft != null -> actions.cancel()
            browser.changing.value != null -> browser.cancelChange()
            else -> return (panel != Panel.ENTRY).also { panel = Panel.ENTRY }
        }
        return true
    }

    fun onKey(event: KeyEvent): Boolean {
        // Not while a PIN is typed, or may be asked for.
        if (!phase().isResting) return false
        when {
            event.isShortcut(Key.N) -> if (model.canChange) create()
            event.isShortcut(Key.S) -> actions.save()
            else -> return false
        }
        return true
    }

    // What was chosen during a save that failed isn't done, so that the user sees why it did, and loses nothing.
    LaunchedEffect(draft?.draftNumber, draft?.failedSaves) {
        if (leaving != null && draft.let { it != null && it.failedSaves > 0 }) actions.keepEditing()
    }
    LaunchedEffect(isQuitWanted) { if (isQuitWanted) leaveForm(onQuit) }
    LaunchedEffect(editor) {
        editor.saved.collect { name ->
            // The files may not have it yet.
            if (!goOn() && name in model.listing.value.names) browser.select(name)
        }
    }

    // Once they are settled, or the other device agrees by now, there is nothing to choose.
    val hasConflicts = conflicts.state.collectAsState().value.conflicts.isNotEmpty()
    LaunchedEffect(hasConflicts) { if (!hasConflicts && panel == Panel.CONFLICTS) panel = Panel.ENTRY }
    val onPutBack = remember { { isAsking: Boolean -> isPuttingBack = isAsking } }

    val phases = remember(browser, conflicts, health) {
        combine(snapshotFlow { panel }, browser.state, conflicts.state, health.state) { shown, entry, versions, repair ->
            when (shown) {
                Panel.CONFLICTS -> versions.phase
                Panel.HEALTH -> repair.phase
                Panel.ENTRY, Panel.SETTINGS -> entry.phase
            }
        }
    }
    Box(Modifier.onPreviewKeyEvent(::onKey)) {
        PinOverlay(phases, ::phase, ::back) { guard ->
            val state by browser.state.collectAsState()
            Row(Modifier.fillMaxSize()) {
                EntryPane(
                    state = state,
                    profiles = model.profiles.collectAsState().value,
                    onSearch = browser::search,
                    onProfile = browser::showProfile,
                    onSelect = { name ->
                        if (draft == null || draft?.editing != name) goTo {
                            panel = Panel.ENTRY
                            browser.select(name)
                        }
                    },
                    guard = guard,
                    modifier = Modifier.width(270.dp).fillMaxHeight(),
                    isSettingsShown = panel == Panel.SETTINGS,
                    onSettings = {
                        goTo {
                            // An entry that isn't shown shouldn't stay open.
                            browser.hide()
                            panel = if (panel == Panel.SETTINGS) Panel.ENTRY else Panel.SETTINGS
                        }
                    },
                    onCreate = ::create.takeIf { model.canChange },
                )
                VerticalDivider()
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    // The question takes the room of the warnings.
                    keys.asked?.let { KeyQuestion(it, keys, guard) } ?: KeyWarnings(model, keys)
                    KeyNote(keys)
                    Column(Modifier.weight(1f).fillMaxWidth()) {
                        val edited = draft
                        when {
                            panel == Panel.SETTINGS -> SettingsPanel(
                                model, guard, hotkey, startAtLogin,
                                onHealth = { goTo { panel = Panel.HEALTH } }, onQuit = onQuit,
                            )
                            panel == Panel.HEALTH -> HealthScreen(model, guard)
                            panel == Panel.CONFLICTS -> ConflictScreen(conflicts, guard)
                            edited != null && fields != null -> key(edited.draftNumber) {
                                EditScreen(model, edited, fields, leaving != null, actions, guard)
                            }
                            else -> EntryDetails(state, model, guard, onEdit = { goTo { model.edit() } })
                        }
                    }
                    FailedChange(browser)
                    FailedRepairs(health)
                    FilesPutBack(model)
                    ChangeNote(model.changeNote.collectAsState().value)
                    ClipboardNote(model.clipboard, waitingCopy)
                    HorizontalDivider()
                    SyncPanel(
                        model = model,
                        guard = guard,
                        isPuttingBack = isPuttingBack,
                        onPutBack = onPutBack,
                        onChoose = {
                            goTo {
                                // An entry that isn't shown shouldn't stay open.
                                browser.hide()
                                panel = Panel.CONFLICTS
                            }
                        }.takeIf { panel != Panel.CONFLICTS },
                    )
                }
            }
        }
    }
}

/** What is on the right, when there is no form. */
private enum class Panel { ENTRY, SETTINGS, CONFLICTS, HEALTH }

/** Whether nothing goes on, although the last thing may have failed. */
private val QuickPhase.isResting: Boolean get() = this == QuickPhase.Searching || this is QuickPhase.Failed

/** Edits the entry that is unlocked, if one is. */
private fun MainModel.edit() {
    val [name, opened] = browser.takeForEditing() ?: return
    val _ = editor.edit(opened, name)
}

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
