package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.health.HealthState
import no.rosbach.pass.app.health.Repair
import no.rosbach.pass.app.health.RepairPhase
import no.rosbach.pass.app.health.StoreHealth
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.question
import no.rosbach.pass.app.text.renewHint
import no.rosbach.pass.app.text.tapMessage
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.IntegrityScan
import no.rosbach.pass.ui.components.Buttons
import no.rosbach.pass.ui.components.CardHint
import no.rosbach.pass.ui.components.CardWorking
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.ExactlyText
import no.rosbach.pass.ui.components.Hint
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.Question
import no.rosbach.pass.ui.components.RestingPlace
import no.rosbach.pass.ui.components.ScrollArea
import kotlin.time.Duration.Companion.milliseconds

/**
 * What is wrong with the entries in the store, or the one that is being repaired. It scans when it opens. Leaving it
 * stops the scan, and wipes the entry that is shown.
 */
@Composable
internal fun HealthScreen(model: MainModel, guard: PinGuard) {
    val health = model.health
    val state by health.state.collectAsState()
    val place = remember { RestingPlace() }
    DisposableEffect(health) {
        health.scan()
        onDispose(health::stop)
    }
    LaunchedEffect(place) { if (guard.takesTyping) guard.rest(place) }
    // Any of these may ask for the PIN.
    val resting = { action: () -> Unit ->
        guard.rest(place)
        action()
    }
    val repair = state.repair
    Column(Modifier.fillMaxSize()) {
        val phase = repair?.phase
        if (phase is RepairPhase.ConfirmExpired) {
            Question(phase.keys.question(), guard, note = phase.keys.renewHint()) {
                OutlinedButton(onClick = { resting(health::confirmExpired) }) { Text("Encrypt anyway") }
                TextButton(onClick = { resting { val _ = health.back() } }) { Text("Cancel") }
            }
        }
        ScrollArea(Modifier.weight(1f)) {
            Text(
                text = "Store health",
                modifier = place.modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            if (repair != null) RepairedEntry(repair, state, health, resting)
            else Found(state, health, model.canChange, resting)
        }
    }
}

/** What the scan found. [resting] does something that may ask for the PIN. */
@Composable
private fun Found(state: HealthState, health: StoreHealth, canChange: Boolean, resting: (() -> Unit) -> Unit) {
    if (state.isScanning) {
        Status("Looking at the entries…")
        return
    }
    state.scanError?.let { ErrorText(it.message()) }
    state.scan?.let { scan ->
        if (scan.entries == 0 && scan.unreadable.isEmpty()) Status("There are no entries in this store.")
        else if (scan.isProtected && state.damaged.isEmpty()) Status(
            if (scan.entries == 1) "The only entry is protected." else "All ${scan.entries} entries are protected.",
        )
        val unprotected = scan.unprotected
        Kind(
            title = "Not protected",
            text = "These entries have no protection against tampering, so someone may have changed them. Check that " +
                "each looks right before you accept it.",
            names = unprotected.map { it.path },
            onCheck = if (canChange) { i -> resting { health.repair(listOf(unprotected[i])) } } else null,
        ) {
            if (unprotected.size > 1) {
                Button(onClick = { resting { health.repair(unprotected) } }, enabled = canChange) {
                    Text("Check one by one")
                }
            }
        }
        Kind(
            title = "Damaged",
            text = "These entries were damaged or changed after they were encrypted, so they can't be repaired. Get an " +
                "earlier version from the git history.",
            names = state.damaged.map { it.path },
        )
        Kind(
            title = "Not readable",
            text = "These files aren't encrypted entries, or are damaged. Get an earlier version from the git history, " +
                "or delete them.",
            names = scan.malformed.map { it.path },
        )
        Kind(
            title = "For other recipients",
            text = "These entries aren't encrypted to exactly those that .gpg-id has for their folder. Someone may be " +
                "unable to read them, or able to who shouldn't be. When you change an entry and save it, it is " +
                "encrypted to those in .gpg-id.",
            names = scan.otherRecipients.map { it.path },
        )
        Kind(
            title = "Not checked",
            text = "The app couldn't read all of these files and folders, or the .gpg-id for them. Check who may read " +
                "them, and scan again.",
            names = scan.unreadable,
        )
    }
    OutlinedButton(health::scan) { Text(if (state.scan == null && state.scanError == null) "Scan" else "Scan again") }
}

/** Whether every entry has protection, as far as the scan can tell. */
private val IntegrityScan.isProtected: Boolean
    get() = unprotected.isEmpty() && malformed.isEmpty() && unreadable.isEmpty()

/** One kind of trouble, with what it means and what to do. Nothing when there are no [names]. */
@Composable
private fun Kind(
    title: String,
    text: String,
    names: List<String>,
    onCheck: ((index: Int) -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    if (names.isEmpty()) return
    // Not all of very many at once, as that takes long to show.
    var shown by remember { mutableIntStateOf(PAGE) }
    HorizontalDivider()
    Text(
        text = "$title (${names.size})",
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
    )
    PlainText(text)
    actions()
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp)) {
        for ([i, name] in names.take(shown).withIndex()) {
            val path = name.forDisplay()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ExactlyText(path, Modifier.weight(1f))
                if (onCheck != null) TextButton(
                    onClick = { onCheck(i) },
                    modifier = Modifier.semantics { contentDescription = "Check $path" },
                ) { Text("Check") }
            }
        }
    }
    val more = names.size - shown
    if (more > 0) TextButton(onClick = { shown += PAGE }) { Text("Show ${minOf(more, PAGE)} of $more more") }
}

/** The entry that is being repaired. */
@Composable
private fun RepairedEntry(repair: Repair, state: HealthState, health: StoreHealth, resting: (() -> Unit) -> Unit) {
    if (repair.names.size > 1) NoteText("Entry ${repair.index + 1} of ${repair.names.size}")
    Text(
        text = repair.name.path.forDisplay(),
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
    )
    when (val phase = repair.phase) {
        is RepairPhase.Shown -> {
            UnlockedEntry(phase.entry, areLinesShown = true)
            HorizontalDivider()
            PlainText(
                "Is this as it should be? Press Show to check the password too. If you accept it, it is encrypted " +
                    "again with protection, and its content stays the same.",
            )
            Buttons {
                AcceptButton(phase.entry) { resting(health::confirm) }
                OtherButtons(health, resting)
            }
        }
        // The question is above.
        is RepairPhase.ConfirmExpired -> UnlockedEntry(phase.entry, areLinesShown = true)
        RepairPhase.Saving -> Status("Saving…")
        RepairPhase.Closed -> when (val opening = state.phase) {
            is QuickPhase.WaitingForCard -> Opening(health) { CardHint(opening.reason) }
            is QuickPhase.Tap -> Opening(health) { Hint(tapMessage(opening.lastProblem)) }
            is QuickPhase.Working -> Opening(health) { CardWorking(opening.since) }
            is QuickPhase.Pin, is QuickPhase.Failed, QuickPhase.Searching -> {
                if (opening is QuickPhase.Failed) ErrorText(opening.error.message())
                Buttons {
                    if (repair.name !in state.damaged) {
                        OutlinedButton(onClick = { resting(health::openAgain) }) { Text("Open again") }
                    }
                    OtherButtons(health, resting)
                }
            }
        }
    }
}

/** It can't be pressed at first, so that a double click on the one for the last entry doesn't accept this one unseen. */
@Composable
private fun AcceptButton(entry: Entry, onAccept: () -> Unit) {
    var isReady by remember(entry) { mutableStateOf(false) }
    LaunchedEffect(entry) {
        delay(READY_AFTER)
        isReady = true
    }
    Button(onAccept, enabled = isReady) { Text("It looks right") }
}

@Composable
private fun OtherButtons(health: StoreHealth, resting: (() -> Unit) -> Unit) {
    OutlinedButton(onClick = { resting(health::skip) }) { Text("Skip") }
    TextButton(onClick = { resting(health::stop) }) { Text("Stop") }
}

/** The entry is being opened, which can be stopped. */
@Composable
private fun Opening(health: StoreHealth, hint: @Composable () -> Unit) = Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    hint()
    TextButton(onClick = { val _ = health.back() }) { Text("Cancel") }
}

/** Read aloud when it appears. */
@Composable
private fun Status(text: String) = Text(
    text = text,
    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    style = MaterialTheme.typography.bodyMedium,
)

private const val PAGE = 50
private val READY_AFTER = 500.milliseconds
