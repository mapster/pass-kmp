package no.rosbach.pass.ui.quick

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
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
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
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
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.search.SearchHit
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.ui.components.CardHint
import no.rosbach.pass.ui.components.CardWorking
import no.rosbach.pass.ui.components.Hint
import no.rosbach.pass.ui.components.PinEntry
import no.rosbach.pass.ui.components.PinInput
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Whether ⌘ is used where other systems have Ctrl. */
internal val LocalIsMac = staticCompositionLocalOf { System.getProperty("os.name").orEmpty().startsWith("Mac") }

/** What tells how long ago something was. */
internal val LocalClock = staticCompositionLocalOf<Clock> { Clock.System }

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
 */
@Composable
fun QuickPopup(model: QuickSearch, onClose: () -> Unit, focus: FocusRequester) {
    val state by model.state.collectAsState()
    val query = remember(model) { QueryInput(model) }
    LaunchedEffect(query) {
        launch { model.openings.collect { query.send() } }
        snapshotFlow { query.text.text.toString() }.collect { query.send() }
    }

    val pins = remember(model) { PinInputs(model) }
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
                    QuickPhase.Searching -> if (state.hits.isEmpty()) NothingFound(state) else HitList(state) {
                        query.send()
                        model.choose(it)
                    }
                    is QuickPhase.WaitingForCard -> CardHint(phase.reason)
                    is QuickPhase.Pin -> if (pin != null) {
                        PinEntry(pin, focus, phase.error?.message()) { phase.entry?.let { PinSubject(it) } }
                    }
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

/** The PIN that is being typed, for the prompt that [model] shows. Used on the UI thread. */
private class PinInputs(private val model: QuickSearch) {
    var current by mutableStateOf<PinInput?>(null)
        private set

    /** Starts anew when the prompt is another one, maybe before its field shows, and returns [current]. */
    @IgnorableReturnValue
    fun follow(): PinInput? {
        val prompt = (model.state.value.phase as? QuickPhase.Pin)?.prompt
        if (current?.prompt !== prompt) {
            current?.clear()
            current = prompt?.let(::PinInput)
        }
        return current
    }
}

/** Whether typing is for the search. When the PIN has just been blocked, it may be the PIN once more. */
private fun QuickPhase.takesQuery(): Boolean =
    this == QuickPhase.Searching || this is QuickPhase.Failed && !error.isPinBlocked()

private fun CopyError.isPinBlocked() = this == PinBlocked || this is WrongPin

/**
 * Keeps what is typed from the search field when it isn't for that, and returns whether it did. A letter for [pin] that
 * comes before the field shows is put there.
 */
private fun onTyped(event: KeyEvent, model: QuickSearch, pin: PinInput?): Boolean {
    if (model.state.value.phase.takesQuery() || pin?.isFocused == true) return false
    // On the desktop, a letter comes as an event of its own, which is neither down nor up.
    val char = event.utf16CodePoint.toChar()
    if (event.type == KeyEventType.Unknown && !char.isISOControl() && char != NO_CHAR) pin?.type(char)
    return true
}

/** What AWT gives when a key has no character. */
private const val NO_CHAR = '\uFFFF'

/** Does what [event] is for, and returns whether that is something. [pin] is the PIN field, when that is showing. */
private fun onKey(event: KeyEvent, model: QuickSearch, isMac: Boolean, onClose: () -> Unit, pin: PinInput?): Boolean {
    when (event.key) {
        Key.Escape -> if (!model.back()) onClose()
        Key.Enter, Key.NumPadEnter -> if (pin != null) pin.submit() else event.field(isMac)?.let(model::choose)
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
        error.isPinBlocked() -> "Esc goes back."
        error is FieldMissing -> "Enter copies the password. Esc goes back."
        else -> "Enter tries again. Esc goes back."
    },
    color = MaterialTheme.colorScheme.error,
)

/** The entry that the PIN is for, since the search may be another one by now. */
@Composable
private fun PinSubject(entry: EntryName) = EndOfText(
    text = AnnotatedString(entry.path.forDisplay()),
    style = MaterialTheme.typography.bodyMedium
        .copy(color = MaterialTheme.colorScheme.onSurfaceVariant, textDirection = TextDirection.Ltr),
)

@Composable
private fun HitList(state: QuickState, onClick: (EntryName) -> Unit) {
    val list = rememberLazyListState()
    LaunchedEffect(state.hits, state.selected) { list.showRow(state.selected, state.hits.size) }
    LazyColumn(Modifier.fillMaxSize().selectableGroup(), list) {
        itemsIndexed(state.hits) { i, hit -> HitRow(hit, i == state.selected) { onClick(hit.name) } }
    }
}

/** Scrolls no further than needed to have all of the row at [index] in view. All rows are equally high. */
private suspend fun LazyListState.showRow(index: Int, count: Int) {
    // The list may not have been laid out with these rows yet.
    val info = snapshotFlow { layoutInfo }.first { it.totalItemsCount == count && it.visibleItemsInfo.isNotEmpty() }
    val height = info.viewportEndOffset - info.viewportStartOffset
    val row = info.visibleItemsInfo.find { it.index == index }
    val first = info.visibleItemsInfo.first()
    when {
        index < first.index || row != null && row.offset < info.viewportStartOffset -> scrollToItem(index)
        row == null || row.offset + row.size > info.viewportEndOffset ->
            scrollToItem(index, (first.size - height).coerceAtMost(0))
    }
}

@Composable
private fun HitRow(hit: SearchHit, isSelected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val profile = hit.name.profile
    // The indices of the matches fit this too.
    val name = hit.name.path.forDisplay()
    val rest = profile?.let { it.length + 1 } ?: 0
    val match = SpanStyle(color = colors.primary, fontWeight = FontWeight.Bold)
    // Not reordered by letters that are written from right to left.
    val style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (isSelected) colors.secondaryContainer else colors.surface)
            // The focus stays in the search field.
            .focusProperties { canFocus = false }
            .pointerHoverIcon(PointerIcon.Hand)
            .selectable(isSelected, onClick = onClick)
            .heightIn(min = 36.dp)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (profile != null) {
            Text(
                text = highlighted(name, 0, profile.length, hit.matched, match),
                modifier = Modifier.widthIn(max = 160.dp),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
            )
        }
        EndOfText(
            text = highlighted(name, rest, name.length, hit.matched, match),
            style = style.copy(color = if (isSelected) colors.onSecondaryContainer else colors.onSurface),
            modifier = Modifier.weight(1f),
        )
    }
}

/** The part of [text] from [start] to [end], with those of [matched] that are in it in [style]. */
private fun highlighted(text: String, start: Int, end: Int, matched: List<Int>, style: SpanStyle): AnnotatedString =
    buildAnnotatedString {
        append(text, start, end)
        for (index in matched) if (index in start..<end) addStyle(style, index - start, index - start + 1)
    }

/**
 * One line of text, with its end in view when it is too long, since that is what tells long names apart. Compose has
 * `TextOverflow.StartEllipsis` for this, but not on the desktop.
 */
@Composable
private fun EndOfText(text: AnnotatedString, style: TextStyle, modifier: Modifier = Modifier) {
    Layout(
        content = {
            Text(
                text = text,
                modifier = Modifier.clipToBounds().layout { measurable, constraints ->
                    val whole = measurable.measure(Constraints())
                    val width = whole.width.coerceAtMost(constraints.maxWidth)
                    layout(width, whole.height) { whole.place(width - whole.width, 0) }
                },
                softWrap = false,
                maxLines = 1,
                style = style,
            )
            Text("…", Modifier.clearAndSetSemantics {}, style = style)
        },
        modifier = modifier,
    ) { [text, dots], constraints ->
        val dotsShown = dots.measure(Constraints())
        val isWhole = text.maxIntrinsicWidth(Constraints.Infinity) <= constraints.maxWidth
        val start = if (isWhole) 0 else dotsShown.width
        val shown = text.measure(Constraints(maxWidth = (constraints.maxWidth - start).coerceAtLeast(0)))
        layout((start + shown.width).coerceAtLeast(constraints.minWidth), shown.height) {
            if (!isWhole) dotsShown.place(0, 0)
            shown.place(start, 0)
        }
    }
}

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

/** The time, updated often enough for telling minutes. */
@Composable
private fun now(): Instant {
    val clock = LocalClock.current
    var now by remember(clock) { mutableStateOf(clock.now()) }
    LaunchedEffect(clock) {
        while (true) {
            delay(10.seconds)
            now = clock.now()
        }
    }
    return now
}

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

private fun ago(time: Duration): String = when {
    time < 1.minutes -> "just now"
    time < 1.hours -> "${time.inWholeMinutes} min ago"
    time < 1.days -> "${time.inWholeHours} h ago"
    else -> "${counted(time.inWholeDays.toInt(), "day")} ago"
}

private fun counted(count: Int, what: String) = if (count == 1) "1 $what" else "$count ${what}s"
