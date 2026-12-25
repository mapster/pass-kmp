package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.text.conflictMessage
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UseCardError
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.HostKeyQuestion
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.RestingPlace
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.ago
import no.rosbach.pass.ui.components.counted
import no.rosbach.pass.ui.components.now
import no.rosbach.pass.ui.components.workingText
import kotlin.time.Instant

/** What the user can do about the sync. */
internal interface SyncActions {
    fun syncNow()
    fun trustHost(key: UnknownHostKey)
    fun useConnectedCard()
}

@Composable
internal fun SyncPanel(model: MainModel, guard: PinGuard) {
    val place = remember { RestingPlace() }
    // All of these may ask for the PIN a while later.
    val actions = remember(model, guard) {
        object : SyncActions {
            override fun syncNow() = guard.rest(place).also { model.syncNow() }
            override fun trustHost(key: UnknownHostKey) = guard.rest(place).also { model.trustHost(key) }
            override fun useConnectedCard() = guard.rest(place).also { model.useConnectedCard() }
        }
    }
    val isSyncing by model.isSyncing.collectAsState()
    val error by model.syncError.collectAsState()
    val since by model.cardBusySince.collectAsState()
    val changeNote by model.changeNote.collectAsState()
    val sync = model.syncState?.collectAsState()?.value
    // What also keeps the files from getting the last change is told there: that the change is saved.
    val shown = if (sync?.lastError != null && sync.lastError == changeNote) sync.copy(lastError = null) else sync
    SyncPanel(shown, model.syncProblem, error, isSyncing, since, actions, place)
}

/**
 * How the sync is, and what can be done when it failed. [sync] is null when [problem] says why there is none. [error]
 * is what failed before a sync, and [isSyncing] whether something that the user started goes on.
 */
@Composable
internal fun SyncPanel(
    sync: SyncState?,
    problem: OpenError?,
    error: UseCardError?,
    isSyncing: Boolean,
    cardSince: Instant?,
    actions: SyncActions,
    place: RestingPlace = remember { RestingPlace() },
) = ScrollArea(Modifier.heightIn(max = 230.dp), PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
    if (problem != null) {
        ErrorText(problem.message(), place.modifier)
        PlainText("Passwords can still be read, but entries can't be changed.")
    }
    if (sync == null) return@ScrollArea
    val isBusy = isSyncing || sync.running
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(place.modifier.weight(1f)) {
            PlainText(if (isBusy) workingText(cardSince, "Syncing…") else sync.summary(now()))
            if (sync.unpushed > 0) NoteText("${counted(sync.unpushed, "commit")} not pushed yet")
        }
        OutlinedButton(actions::syncNow, enabled = !isBusy) { Text("Sync now") }
    }
    if (isBusy) return@ScrollArea
    if (sync.conflicts.isNotEmpty()) ErrorText(conflictMessage(sync.conflicts))
    if (error != null) ErrorText(error.message())
    when (val failed = sync.lastError) {
        // Cancelling is the user's own choice, which is no error.
        null, PinEntryCancelled -> Unit
        is UnknownHostKey -> HostKeyQuestion(failed, onTrust = { actions.trustHost(failed) })
        else -> {
            ErrorText(failed.message())
            if (failed is NoMatchingKey) OutlinedButton(actions::useConnectedCard) { Text("Use this YubiKey") }
        }
    }
}

private fun SyncState.summary(now: Instant): String {
    val last = lastSynced
    return when {
        conflicts.isNotEmpty() -> "Sync stopped: ${counted(conflicts.size, "conflict")}"
        last != null -> "Synced ${ago(now - last)}"
        else -> "Not synced since the app started"
    }
}
