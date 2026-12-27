package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.HitRow
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.now
import no.rosbach.pass.ui.quick.SyncStatus
import no.rosbach.pass.ui.quick.syncStatus

/**
 * For a phone: the entries with the search above them, or in their place the one thing that the user has opened, which
 * is the [content] or all about the sync. [list] is where the entries are scrolled to, also while they don't show.
 *
 * When there is hardly any height left, as on a turned phone with the keyboard, only the search and the entries show in
 * the list. Anything else is as high as it needs then, and scrolls as a whole beside what scrolls in it.
 */
@Composable
internal fun NarrowMain(
    state: MainState,
    waitingCopy: Copied?,
    guard: PinGuard,
    list: LazyListState,
    content: @Composable () -> Unit,
) = CompositionLocalProvider(LocalIsNarrow provides true) {
    // Also while the list doesn't show, so that it is only the user who moves it otherwise.
    // By what is searched for, as the text is another one also when only the cursor has moved.
    LaunchedEffect(state, list) {
        snapshotFlow { state.query.text.toString() to state.entries.profile }.distinctUntilChanged().drop(1)
            .collect { list.scrollToItem(0) }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val isAsked = state.keys.asked != null
        val hasFailed = state.entries.phase is QuickPhase.Failed
        val isShort = state.isListShown && !isAsked && !hasFailed && maxHeight < SHORT
        val needed = when {
            isShort -> 0.dp
            !state.isListShown -> SCREEN
            else -> {
                val hasWarnings = state.model.keyWarnings.collectAsState().value.isNotEmpty()
                LIST + (if (isAsked) QUESTION else if (hasWarnings) NOTE else 0.dp) + if (hasFailed) NOTE else 0.dp
            }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).height(maxOf(maxHeight, needed))) {
            if (!state.isListShown) {
                TextButton(onClick = { val _ = state.back() }, Modifier.padding(horizontal = 4.dp)) { Text("← Back") }
                HorizontalDivider()
            }
            if (!isShort) NotesAbove(state, guard, hasWarnings = state.isListShown)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.isListShown -> Entries(state, guard, list, isShort)
                    state.panel == Panel.ENTRY && state.draft == null && state.isSyncOpen ->
                        Column { MainSync(state, guard) }
                    else -> content()
                }
            }
            if (!isShort) NotesBelow(state.model, waitingCopy)
            if (state.isListShown && !isShort) {
                HorizontalDivider()
                SyncLine(state, guard)
            }
        }
    }
}

/** With less, nothing but the search has room above two entries. */
private val SHORT = 240.dp

/** What it takes to use the list with all that is around it, and any other screen with a question above it. */
private val LIST = 290.dp
private val SCREEN = 360.dp

/** The most that a question above the list takes, and that a warning there does. */
private val QUESTION = 240.dp
private val NOTE = 130.dp

@Composable
private fun Entries(state: MainState, guard: PinGuard, list: LazyListState, isShort: Boolean) = Column(
    Modifier.fillMaxSize(),
) {
    val model = state.model
    val entries = state.entries
    OutlinedTextField(
        state = state.query,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp)
            .semantics { contentDescription = "Search" },
        placeholder = { Text("Search") },
        inputTransformation = guard.guard,
        lineLimits = TextFieldLineLimits.SingleLine,
    )
    val profiles by model.profiles.collectAsState()
    if (profiles.isNotEmpty() && !isShort) Profiles(profiles, entries.profile, model.browser::showProfile)
    HorizontalDivider()
    (entries.phase as? QuickPhase.Failed)?.let { CopyFailed(it, model.browser) }
    if (entries.hits.isEmpty()) {
        val isEmpty = model.listing.collectAsState().value.names.isEmpty()
        NoteText(
            if (isEmpty) "There are no entries in this store." else "Nothing found.",
            Modifier.weight(1f).padding(16.dp),
        )
    } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), list) {
        items(entries.hits) { hit ->
            HitRow(
                hit,
                isSelected = false,
                profileWidth = 90.dp,
                minHeight = 56.dp,
                after = {
                    TextButton(
                        onClick = {
                            guard.rest()
                            state.copyPassword(hit.name)
                        },
                        modifier = Modifier.semantics {
                            contentDescription = "Copy the password of ${hit.name.path.forDisplay()}"
                        },
                    ) { Text("Copy") }
                },
            ) { state.select(hit.name) }
        }
    }
    if (isShort) return@Column
    HorizontalDivider()
    Row(Modifier.padding(horizontal = 8.dp)) {
        TextButton(state::create, enabled = model.canChange) { Text("New entry") }
        TextButton(state::toggleSettings) { Text("Settings") }
    }
}

/** Why the copy from the list failed, until the user has read it. */
@Composable
private fun CopyFailed(phase: QuickPhase.Failed, browser: Browser) {
    Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        ScrollArea(Modifier.weight(1f).heightIn(max = 120.dp), PaddingValues(vertical = 8.dp)) {
            ErrorText(phase.error.message())
        }
        TextButton(onClick = { val _ = browser.back() }) { Text("Dismiss") }
    }
    HorizontalDivider()
}

/** The one thing that is most worth saying about the sync. All about it is behind **Details**. */
@Composable
private fun SyncLine(state: MainState, guard: PinGuard) {
    val model = state.model
    val sync = model.syncState?.collectAsState()?.value
    val error = model.syncError.collectAsState().value
    val isBusy = model.isSyncing.collectAsState().value || sync?.running == true
    val status = when {
        isBusy -> SyncStatus("Syncing…")
        error != null -> SyncStatus(error.message(), isError = true)
        else -> syncStatus(sync, model.syncProblem, now()) ?: SyncStatus("Not synced yet")
    }
    Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val colors = MaterialTheme.colorScheme
        Text(
            text = status.text,
            modifier = Modifier.weight(1f),
            color = if (status.isError) colors.error else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
        )
        TextButton(state::openSync) { Text("Details") }
        if (sync != null) {
            TextButton(
                onClick = {
                    guard.rest()
                    model.syncNow()
                },
                enabled = !isBusy,
            ) { Text("Sync") }
        }
    }
}
