package no.rosbach.pass.tray

import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.notices.needsUser
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.core.sync.SyncState

/** For an app that isn't ready. Like the other one, it says nothing that is from the store. */
internal fun trayStatus(state: AppState, pinCached: Boolean): TrayStatus {
    val tooltip = when (state) {
        AppState.Starting -> "Starting"
        is AppState.SettingUp -> "The store isn't set up yet"
        is AppState.Broken -> "The app can't start. Open it to see why."
        is AppState.Ready -> pinLine(pinCached)
    }
    return TrayStatus(tooltip, pinCached, attention = false)
}

/** [sync] is null for a store that can't be synced. */
internal fun trayStatus(sync: SyncState?, warnings: List<KeyWarning>, pinCached: Boolean): TrayStatus {
    val problems = listOfNotNull(
        "A key was revoked".takeIf { warnings.any { it is KeyWarning.Revoked } },
        "A key has expired".takeIf { warnings.any { it is KeyWarning.Expired } },
        "Sync has stopped, and needs you".takeIf { sync?.needsUser == true },
    )
    val unpushed = sync?.unpushed ?: 0
    val notes = listOfNotNull(
        "$unpushed commit${if (unpushed == 1) "" else "s"} not pushed yet".takeIf { unpushed > 0 },
        pinLine(pinCached),
    )
    return TrayStatus((problems + notes).joinToString("\n"), pinCached, attention = problems.isNotEmpty())
}

private fun pinLine(pinCached: Boolean) = if (pinCached) "The PIN is remembered" else "The PIN isn't remembered"

private val SyncState.needsUser: Boolean get() = conflicts.isNotEmpty() || lastError?.needsUser == true
