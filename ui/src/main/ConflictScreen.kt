package no.rosbach.pass.ui.main

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.conflict.Conflict
import no.rosbach.pass.app.conflict.ConflictResolver
import no.rosbach.pass.app.conflict.ConflictState
import no.rosbach.pass.app.conflict.ConflictText
import no.rosbach.pass.app.conflict.ConflictTexts
import no.rosbach.pass.app.conflict.ShownVersion
import no.rosbach.pass.app.conflict.isGpgId
import no.rosbach.pass.app.conflict.version
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.notShownMessage
import no.rosbach.pass.app.text.renamedNote
import no.rosbach.pass.app.text.renamedWarning
import no.rosbach.pass.app.text.title
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.ui.components.CardHint
import no.rosbach.pass.ui.components.CardWorking
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.ExactlyText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.RestingPlace
import no.rosbach.pass.ui.components.RowOrLines
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.ago
import no.rosbach.pass.ui.components.now
import kotlin.time.Instant

/**
 * The entries that were changed on two devices, to choose a version of each. Nothing is chosen from the start. Leaving
 * this hides the version that is shown, and keeps the choices.
 */
@Composable
internal fun ConflictScreen(resolver: ConflictResolver, guard: PinGuard) {
    val state by resolver.state.collectAsState()
    val place = remember { RestingPlace() }
    DisposableEffect(resolver) { onDispose(resolver::hide) }
    LaunchedEffect(place) { if (guard.takesTyping) guard.rest(place) }
    val now = now()
    ScrollArea {
        Text(
            text = "Choose which to keep",
            modifier = place.modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
        )
        for (conflict in state.conflicts) key(conflict.files.first().path) {
            ConflictChoice(conflict, state, now, resolver, onShow = { side ->
                guard.rest(place)
                resolver.show(conflict, side)
            })
            HorizontalDivider()
        }
        RowOrLines(Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    guard.rest(place)
                    resolver.resolve()
                },
                enabled = state.canResolve,
            ) { Text("Keep the chosen versions") }
            NoteText("The others stay in the git history.")
        }
    }
}

@Composable
private fun ConflictChoice(
    conflict: Conflict,
    state: ConflictState,
    now: Instant,
    resolver: ConflictResolver,
    onShow: (ConflictSide) -> Unit,
) = Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
    val title = conflict.title()
    Text(title, style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr))
    if (conflict.files.any { it.isGpgId }) Text(
        text = "This file decides who can read new entries.",
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
    if (conflict.files.size > 1) NoteText("One device has a folder with the name of this file, so they are one choice.")
    if (conflict in state.changed) ErrorText("This was changed again. Choose once more.")
    BesideOrBelow(ConflictSide.entries, Modifier.selectableGroup()) { side, modifier ->
        Column(modifier, Arrangement.spacedBy(4.dp)) {
            Side(conflict, side, now, state.choices[conflict] == side, !state.isResolving) {
                resolver.choose(conflict, side)
            }
            if (conflict.files.size > 1) for (file in conflict.files) {
                if (!file.version(side).deleted) ExactlyText(file.path.forDisplay(), Modifier.padding(start = 12.dp))
            }
            if (conflict.encryptedIn(side).isNotEmpty()) TextButton(
                onClick = { onShow(side) },
                // Which one, for who can't see where it is.
                modifier = Modifier.semantics { contentDescription = "Show ${side.label} of $title" },
                enabled = !state.isResolving,
            ) { Text("Show") }
            for (file in conflict.files) state.texts[file]?.let { FileText(it, side) }
        }
    }
    state.choices[conflict]?.let { chosen ->
        val other = ConflictSide.entries.single { it != chosen }
        conflict.renamedWarning(chosen, other.label)?.let { ErrorText(it) }
    }
    val shown = state.shown
    when {
        shown != null && shown.conflict == conflict -> Version(shown, resolver)
        state.working == conflict -> when (val phase = state.phase) {
            is QuickPhase.WaitingForCard -> Going(resolver) { CardHint(phase.reason) }
            is QuickPhase.Working -> Going(resolver) { CardWorking(phase.since) }
            is QuickPhase.Failed -> ErrorText(phase.error.message())
            is QuickPhase.Pin, is QuickPhase.Tap, QuickPhase.Searching -> {}
        }
    }
}

/** One side of a conflict, which can be chosen as a whole. */
@Composable
private fun Side(
    conflict: Conflict,
    side: ConflictSide,
    now: Instant,
    isChosen: Boolean,
    isEnabled: Boolean,
    onChoose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, if (isChosen) colors.primary else colors.outlineVariant, shape)
            .selectable(isChosen, enabled = isEnabled, role = Role.RadioButton, onClick = onChoose)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(isChosen, onClick = null, enabled = isEnabled)
        Column {
            Text(side.label, style = MaterialTheme.typography.bodyLarge)
            val ago = ago(now - conflict.changedAt(side))
            val what = if (conflict.isDeleted(side)) "Deleted" else "Changed"
            NoteText(conflict.renamedNote(side, ago) ?: "$what $ago")
        }
    }
}

/** What a file that isn't encrypted has. Nothing when it was deleted, as that is told already. */
@Composable
private fun FileText(texts: ConflictTexts, side: ConflictSide) {
    val text: Outcome<ConflictText?, StoreIoFailure> = when (side) {
        ConflictSide.LOCAL -> texts.local
        ConflictSide.REMOTE -> texts.remote
    }
    when (text) {
        is Outcome.Err -> ErrorText(text.error.message())
        is Outcome.Ok -> text.value?.let { content ->
            val [lines, hasHidden] = remember(content) {
                val shown = content.text.removeSuffix("\n").lines().joinToString("\n") { it.forDisplay() }
                // Also for what isn't text at all.
                shown to ('\uFFFD' in shown)
            }
            content.notShownMessage()?.let { ErrorText(it) }
            if (hasHidden) NoteText("\uFFFD stands for a character that can't be seen.")
            ScrollArea(Modifier.heightIn(max = 160.dp), PADDING) { ExactlyText(lines) }
        }
    }
}

/** The entries of the version that is shown, which can only be looked at. */
@Composable
private fun Version(shown: ShownVersion, resolver: ConflictResolver) = Column(
    modifier = Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    RowOrLines(Arrangement.SpaceBetween) {
        NoteText("From ${if (shown.side == ConflictSide.LOCAL) "this device" else "the other device"}:")
        OutlinedButton(resolver::hide) { Text("Hide this version") }
    }
    for (version in shown.failed) ErrorText(version.message())
    for (version in shown.opened) key(version.entry) {
        if (shown.conflict.files.size > 1) NoteText(version.file.path.forDisplay())
        UnlockedEntry(version.entry)
    }
}

/** Something is going on, which can be stopped. */
@Composable
private fun Going(resolver: ConflictResolver, hint: @Composable () -> Unit) = Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    hint()
    TextButton(onClick = { val _ = resolver.back() }) { Text("Cancel") }
}

private val ConflictSide.label: String
    get() = when (this) {
        ConflictSide.LOCAL -> "This device"
        ConflictSide.REMOTE -> "Other device"
    }

private val PADDING = PaddingValues(horizontal = 12.dp, vertical = 4.dp)

/** Side by side as wide as each other, or below each other when it [is narrow][LocalIsNarrow]. */
@Composable
private fun <T> BesideOrBelow(items: List<T>, modifier: Modifier, content: @Composable (T, Modifier) -> Unit) =
    if (LocalIsNarrow.current) Column(modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        for (item in items) content(item, Modifier.fillMaxWidth())
    } else Row(modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        for (item in items) content(item, Modifier.weight(1f))
    }
