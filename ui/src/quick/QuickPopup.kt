package no.rosbach.pass.ui.quick

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.quick.QuickSearch
import no.rosbach.pass.app.quick.QuickState
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.mayBeOldMessage
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.tapMessage
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.ui.components.CardHint
import no.rosbach.pass.ui.components.CardWorking
import no.rosbach.pass.ui.components.Hint
import no.rosbach.pass.ui.components.HitList
import no.rosbach.pass.ui.components.PinEntry
import no.rosbach.pass.ui.components.PinField
import no.rosbach.pass.ui.components.PinInput
import no.rosbach.pass.ui.components.PinInputs
import no.rosbach.pass.ui.components.PinSubject
import no.rosbach.pass.ui.components.ago
import no.rosbach.pass.ui.components.counted
import no.rosbach.pass.ui.components.now
import no.rosbach.pass.ui.components.typed
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** Whether ⌘ is used where other systems have Ctrl. */
internal val LocalIsMac = staticCompositionLocalOf { System.getProperty("os.name").orEmpty().startsWith("Mac") }

/**
 * Finds an entry and copies from it, with only the keyboard. It fills its window.
 *
 * Enter copies the password, Shift+Enter the login, and Ctrl+Enter (⌘ on macOS) the URL. Up and Down move, and so do
 * Ctrl with P and N, or K and J. Tab goes to the next profile. Esc goes back, and calls [onClose] when there is nothing
 * to go back from. A click on a row copies its password.
 *
 * From the Enter that copies until the search is back, nothing that is typed gets into the search field. It goes to the
 * PIN field when a PIN is needed, from the first letter on, and nowhere otherwise.
 *
 * [focus] is on the field that is showing, for the search or the PIN. Those take the focus themselves when they appear,
 * but the window has to ask for it whenever it gets the focus itself.
 *
 * After a copy that may be of an old version, that is said in place of the list. Enter closes it too then.
 */
@Composable
fun QuickPopup(model: QuickSearch, onClose: () -> Unit, focus: FocusRequester) {
    val state by model.state.collectAsState()
    val query = remember(model) { QueryInput(model) }
    LaunchedEffect(query) {
        launch { model.openings.collect { query.send() } }
        snapshotFlow { query.text.text.toString() }.collect { query.send() }
    }

    val pins = remember(model) { PinInputs { (model.state.value.phase as? QuickPhase.Pin)?.prompt } }
    LaunchedEffect(pins) { model.state.collect { pins.follow() } }
    val pin = pins.current?.takeIf { it.prompt === (state.phase as? QuickPhase.Pin)?.prompt }
    // Before the next key, so that none is lost between the fields. The PIN field does the same.
    DisposableEffect(pin == null) {
        if (pin == null) focus.requestFocus()
        onDispose {}
    }

    val isMac = LocalIsMac.current
    Surface(
        modifier = Modifier.fillMaxSize().onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyUp) return@onPreviewKeyEvent false
            val isDown = event.type == KeyEventType.KeyDown
            if (isDown) query.send()
            isDown && onKey(event, model, isMac, onClose, pins.follow()) || onTyped(event, model, pins.follow())
        },
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
            SearchField(query, state.profile, isEnabled = pin == null, isReadOnly = !state.phase.takesQuery(), focus)
            HorizontalDivider()
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when (val phase = state.phase) {
                    QuickPhase.Searching -> {
                        val outdated = state.outdated
                        when {
                            outdated != null -> Hint(
                                text = outdated.mayBeOldMessage(),
                                detail = "The main window says why. Esc closes this.",
                                color = MaterialTheme.colorScheme.error,
                            )
                            state.hits.isEmpty() -> NothingFound(state)
                            else -> HitList(state.hits, state.selected) {
                                query.send()
                                model.choose(it)
                            }
                        }
                    }
                    is QuickPhase.WaitingForCard -> CardHint(phase.reason)
                    is QuickPhase.Pin -> if (pin != null) {
                        PinEntry(
                            input = pin,
                            error = phase.error?.message(),
                            subject = { phase.entry?.let { PinSubject(it.path.forDisplay()) } },
                        ) { PinField(pin, focus) }
                    }
                    is QuickPhase.Tap -> Hint(tapMessage(phase.lastProblem))
                    is QuickPhase.Working -> CardWorking(phase.since)
                    is QuickPhase.Failed -> CopyFailed(phase.error)
                }
            }
            HorizontalDivider()
            val sync = model.syncState?.collectAsState()?.value
            val isPinCached by model.pinCached.collectAsState()
            Footer(sync, model.syncProblem, isPinCached, model::forgetPin, state.warnings.firstOrNull())
        }
    }
}

/** What is typed in the search field of [model]. Used on the UI thread. */
private class QueryInput(private val model: QuickSearch) {
    val text = TextFieldState()
    private var opening = model.openings.value

    /**
     * Gives [model] what the field holds, after emptying it if the popup was opened since. That is done before each key
     * too, so that a key never meets an old search, and what is typed first after opening isn't emptied away.
     */
    fun send() {
        val latest = model.openings.value
        if (opening != latest) {
            opening = latest
            text.clearText()
            text.undoState.clearHistory()
        }
        model.search(text.text.toString())
    }

    /**
     * Undoes every change that the user makes while no query is wanted, however it is made. Keys are kept away before
     * this, but what an input method sends is not. It goes by the model, since the screen can be a frame behind.
     */
    val guard = InputTransformation { if (!model.state.value.phase.takesQuery()) revertAllChanges() }
}

/** Whether typing is for the search. After an error it may be the rest of a PIN, or that once more. */
private fun QuickPhase.takesQuery(): Boolean = this == QuickPhase.Searching

/**
 * Keeps what is typed from the search field when it isn't for that, and returns whether it did. A letter for [pin] that
 * comes before the field shows is put there.
 */
private fun onTyped(event: KeyEvent, model: QuickSearch, pin: PinInput?): Boolean {
    if (model.state.value.phase.takesQuery() || pin?.isFocused == true) return false
    event.typed()?.let { pin?.type(it) }
    return true
}

/** Does what [event] is for, and returns whether that is something. [pin] is the PIN field, when that is showing. */
private fun onKey(event: KeyEvent, model: QuickSearch, isMac: Boolean, onClose: () -> Unit, pin: PinInput?): Boolean {
    when (event.key) {
        Key.Escape -> if (!model.back()) onClose()
        Key.Enter, Key.NumPadEnter -> when {
            pin != null -> pin.submit()
            // The user has read it. Copying the same again would give the same.
            model.state.value.outdated != null -> onClose()
            else -> event.field(isMac)?.let(model::choose)
        }
        // Never moves the focus.
        Key.Tab -> if (pin == null && event.isOnly()) model.nextProfile()
        else -> {
            if (pin != null) return false
            model.move(event.step() ?: return false)
        }
    }
    return true
}

private fun KeyEvent.field(isMac: Boolean): EntryField? = when {
    isOnly() -> EntryField.PASSWORD
    isOnly(shift = true) -> EntryField.LOGIN
    if (isMac) isOnly(meta = true) else isOnly(ctrl = true) -> EntryField.URL
    else -> null
}

private fun KeyEvent.step(): Int? = when (key) {
    Key.DirectionUp -> -1
    Key.DirectionDown -> 1
    Key.P, Key.K -> if (isOnly(ctrl = true)) -1 else null
    Key.N, Key.J -> if (isOnly(ctrl = true)) 1 else null
    else -> null
}

/** Whether these modifiers are pressed, and no others. */
private fun KeyEvent.isOnly(shift: Boolean = false, ctrl: Boolean = false, meta: Boolean = false): Boolean =
    isShiftPressed == shift && isCtrlPressed == ctrl && isMetaPressed == meta && !isAltPressed

@Composable
private fun SearchField(
    query: QueryInput,
    profile: String?,
    isEnabled: Boolean,
    isReadOnly: Boolean,
    focus: FocusRequester,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.titleLarge
    Row(
        // A fixed height, so that nothing moves when the first letter takes the place of the hint.
        modifier = Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            state = query.text,
            modifier = Modifier
                .weight(1f)
                .then(if (isEnabled) Modifier.focusRequester(focus) else Modifier)
                .semantics { contentDescription = "Search" },
            // So that nobody can type the PIN here. Only reading leaves it the focus, without which no key gets here.
            enabled = isEnabled,
            readOnly = isReadOnly,
            inputTransformation = query.guard,
            textStyle = style.copy(color = if (isEnabled && !isReadOnly) colors.onSurface else colors.onSurfaceVariant),
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = SolidColor(colors.primary),
            decorator = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (query.text.text.isEmpty()) Text("Search", color = colors.onSurfaceVariant, style = style)
                    field()
                }
            },
        )
        Text(
            text = profile?.forDisplay() ?: "All profiles",
            modifier = Modifier.widthIn(max = 180.dp),
            color = if (profile == null) colors.onSurfaceVariant else colors.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/** After a moment, since there are no hits either until the first search after opening is done. */
@Composable
private fun NothingFound(state: QuickState) {
    val isShown by produceState(false) {
        delay(200.milliseconds)
        value = true
    }
    if (isShown) Hint("Nothing found.", state.profile?.let { "This is only ${it.forDisplay()}. Tab goes on." })
}

@Composable
private fun CopyFailed(error: CopyError) = Hint(
    text = error.message(),
    detail = when {
        // The PIN is blocked.
        error == PinBlocked || error == WrongPin(0) -> "Esc goes back."
        error is FieldMissing -> "Enter copies the password. Esc goes back."
        else -> "Enter tries again. Esc goes back."
    },
    color = MaterialTheme.colorScheme.error,
)

/** How the sync is going, whether the PIN is remembered, and [warning], which is the most urgent one. */
@Composable
internal fun Footer(
    sync: SyncState?,
    problem: OpenError?,
    isPinCached: Boolean,
    onForget: () -> Unit,
    warning: KeyWarning?,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall
    val status = syncStatus(sync, problem, now())
    if (status == null && !isPinCached && warning == null) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        if (warning != null) {
            FooterText(warning.message(), if (warning is KeyWarning.ExpiresSoon) colors.onSurface else colors.error)
        }
        Row(
            // As high as with the button.
            modifier = Modifier.heightIn(min = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                val color = if (status?.isError == true) colors.error else colors.onSurfaceVariant
                if (status != null) FooterText(status.text, color)
            }
            if (isPinCached) {
                Text("PIN remembered", color = colors.onSurfaceVariant, style = style)
                Text(
                    text = "Forget",
                    // Without the focus, which belongs to the field.
                    modifier = Modifier
                        .focusProperties { canFocus = false }
                        .clickable(role = Role.Button, onClick = onForget)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    color = colors.primary,
                    fontWeight = FontWeight.Bold,
                    style = style,
                )
            }
        }
    }
}

@Composable
private fun FooterText(text: String, color: Color) = Text(
    text = text,
    color = color,
    maxLines = 2,
    overflow = TextOverflow.Ellipsis,
    style = MaterialTheme.typography.bodySmall,
)

internal class SyncStatus(val text: String, val isError: Boolean = false)

/** The one thing that is most worth saying about the sync, or null when there is nothing to say yet. */
internal fun syncStatus(sync: SyncState?, problem: OpenError?, now: Instant): SyncStatus? {
    if (problem != null) return SyncStatus(problem.message(), isError = true)
    if (sync == null) return null
    val conflicts = sync.conflicts.size
    // The user's own choice, which is no error.
    val error = sync.lastError?.takeUnless { it == PinEntryCancelled }
    val lastSynced = sync.lastSynced
    return when {
        conflicts > 0 -> SyncStatus("Sync stopped: ${counted(conflicts, "conflict")}", isError = true)
        sync.running -> SyncStatus("Syncing…")
        error != null -> SyncStatus(error.message(), isError = true)
        sync.unpushed > 0 -> SyncStatus("${sync.unpushed} unpushed")
        lastSynced != null -> SyncStatus("Synced ${ago(now - lastSynced)}")
        else -> null
    }
}
