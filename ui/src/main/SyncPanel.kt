package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.question
import no.rosbach.pass.core.errors.FilesChangedOutside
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
import no.rosbach.pass.ui.components.Question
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

    /** Shows the conflicts. */
    fun choose()

    /** Asks whether to put the files back that were changed outside the app. */
    fun askToPutBack()
}

/**
 * The sync, and above it the question whether to put files back, while [isPuttingBack]. [onPutBack] is for its answer,
 * and to ask it. [onChoose] shows the conflicts, or is null while they are shown.
 */
@Composable
internal fun SyncPanel(
    model: MainModel,
    guard: PinGuard,
    isPuttingBack: Boolean,
    onPutBack: (isAsking: Boolean) -> Unit,
    onChoose: (() -> Unit)?,
) {
    val place = remember { RestingPlace() }
    // All of these may ask for the PIN a while later.
    val actions = remember(model, guard, onPutBack, onChoose) {
        object : SyncActions {
            override fun syncNow() = guard.rest(place).also { model.syncNow() }
            override fun trustHost(key: UnknownHostKey) = guard.rest(place).also { model.trustHost(key) }
            override fun useConnectedCard() = guard.rest(place).also { model.useConnectedCard() }
            override fun choose() = onChoose?.invoke() ?: Unit
            override fun askToPutBack() = onPutBack(true)
        }
    }
    val isSyncing by model.isSyncing.collectAsState()
    val error by model.syncError.collectAsState()
    val since by model.cardBusySince.collectAsState()
    val changeNote by model.changeNote.collectAsState()
    val sync = model.syncState?.collectAsState()?.value
    // What also keeps the files from getting the last change is told there: that the change is saved.
    val shown = if (sync?.lastError != null && sync.lastError == changeNote) sync.copy(lastError = null) else sync
    // It stays the same while a sync runs. Another when that finds other files, or that they are as they should be.
    val changed = sync?.lastError as? FilesChangedOutside
    LaunchedEffect(changed) { onPutBack(false) }
    val isAsking = isPuttingBack && changed != null
    if (isAsking) {
        Question(changed.question(model.setAsideFolder), guard) {
            OutlinedButton(
                onClick = {
                    guard.rest(place)
                    onPutBack(false)
                    // It syncs afterwards.
                    model.putFilesBack()
                },
                // It would do nothing while the user's own sync goes on. One in the background is waited for.
                enabled = !isSyncing,
            ) { Text("Put the files back") }
            TextButton(onClick = { onPutBack(false) }) { Text("Cancel") }
        }
    }
    SyncPanel(shown, model.syncProblem, error, isSyncing, since, actions, place, onChoose == null, isAsking)
    var wasAsking by remember { mutableStateOf(false) }
    LaunchedEffect(isAsking) {
        if (wasAsking && !isAsking && guard.takesTyping) guard.rest(place)
        wasAsking = isAsking
    }
}

/**
 * How the sync is, and what can be done when it failed. [sync] is null when [problem] says why there is none. [error]
 * is what failed before a sync, and [isSyncing] whether something that the user started goes on. While the user is
 * [choosing][isChoosing] between versions, or [asked][isAsking] whether to put files back, that isn't offered again.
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
    isChoosing: Boolean = false,
    isAsking: Boolean = false,
) = ScrollArea(
    // Where it is narrow, it has the screen for itself.
    if (LocalIsNarrow.current) Modifier else Modifier.heightIn(max = 230.dp),
    PaddingValues(horizontal = 16.dp, vertical = 8.dp),
) {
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
    if (sync.conflicts.isNotEmpty() && !isChoosing) {
        ErrorText("The same entries were changed on two devices.")
        OutlinedButton(actions::choose) { Text("Choose which to keep") }
    }
    if (error != null) ErrorText(error.message())
    when (val failed = sync.lastError) {
        // Cancelling is the user's own choice, which is no error.
        null, PinEntryCancelled -> Unit
        is UnknownHostKey -> HostKeyQuestion(failed, onTrust = { actions.trustHost(failed) })
        // The question names them too, and takes its room.
        is FilesChangedOutside -> if (!isAsking) {
            ErrorText(failed.message())
            OutlinedButton(actions::askToPutBack) { Text("Put the files back") }
        }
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
