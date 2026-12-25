package no.rosbach.pass.tray

import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.mayBeOldMessage
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.AuthenticationTimedOut
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.HostKeyChanged
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinKdfUnsupported
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.RemoteHistoryRewritten
import no.rosbach.pass.core.errors.RemoteRejected
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.errors.UseCardError
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.sync.SyncState
import kotlin.reflect.KClass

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

/** Whether nothing gets better until the user does something in the app or on the server. */
private val SyncError.needsUser: Boolean
    get() = when (this) {
        is UnknownHostKey, is HostKeyChanged, is NoMatchingKey, is AuthenticationRejected, RemoteHistoryRewritten,
        is FilesChangedOutside,
        -> true
        // What passes, or what the user was told when it happened.
        is RemoteUnreachable, is AuthenticationTimedOut, is RemoteRejected, is GitIoFailure, is UnrepresentableNames,
        is CardIoError, is WrongPin, PinBlocked, PinTooLong, PinKdfUnsupported, PinEntryCancelled,
        -> false
    }

/**
 * For any field of [entry], or without one, for the password of a new entry that isn't saved yet. One that [mayBeOld]
 * says so, as the window that was copied in may be gone, or show something else by now.
 */
internal fun copiedNotice(entry: EntryName?, secondsLeft: Long, mayBeOld: Boolean = false): Notice {
    val seconds = if (secondsLeft == 1L) "1 second" else "$secondsLeft seconds"
    val what = entry?.path?.forDisplay() ?: "the new password"
    val warning = if (mayBeOld) entry?.mayBeOldMessage() else null
    val body = listOfNotNull(warning, "Clears in $seconds").joinToString(" ")
    return Notice(NoticeKind.COPIED, "Copied $what", body, isBrief = warning == null)
}

/** Decides when there is something new to tell. For one run of the app, and one thread at a time. */
internal class Notices {
    private var hasToldOfKeys = false

    /** The kinds of problems with the sync that the user knows of, until a sync works. */
    private val toldOfSync = mutableSetOf<KClass<*>>()

    /** The first of [warnings], which is the most urgent, the first time that there is one. */
    fun forKeys(warnings: List<KeyWarning>): Notice? {
        val first = warnings.firstOrNull()?.takeUnless { hasToldOfKeys } ?: return null
        hasToldOfKeys = true
        return Notice(NoticeKind.KEY, "Check the keys of the store", first.message())
    }

    /** For any sync. Tells of each kind of problem that needs the user once, until a sync has worked. */
    fun forSync(sync: SyncState): Notice? {
        // An error stays until a sync has worked, or stopped at a conflict.
        if (sync.lastError == null && sync.conflicts.isEmpty()) toldOfSync.clear()
        // What the last attempt failed with is newer than a conflict, which stays.
        val error = sync.lastError?.takeIf { it.needsUser }
        return when {
            error != null -> if (error::class in toldOfSync) null else needsUser(error)
            sync.conflicts.isNotEmpty() -> if (CONFLICT in toldOfSync) null else hasConflict()
            else -> null
        }
    }

    /** For a sync that the user asked for in the tray. There is always something to tell. */
    fun forOutcome(outcome: Outcome<SyncResult, UseCardError>): Notice = when (outcome) {
        is Outcome.Ok -> when (val result = outcome.value) {
            is SyncResult.Synced -> Notice(NoticeKind.SYNC, "Synced", result.summary(), isBrief = true)
            is SyncResult.Conflicted -> hasConflict()
        }
        is Outcome.Err -> {
            val error = outcome.error
            if (error is SyncError && error.needsUser) needsUser(error) else notSynced(error.message())
        }
    }

    private fun needsUser(error: SyncError): Notice {
        toldOfSync += error::class
        return needsUser(error.message())
    }

    private fun hasConflict(): Notice {
        toldOfSync += CONFLICT
        return needsUser("The same entries were changed on two devices. Nothing is lost.")
    }

    private fun needsUser(problem: String) =
        Notice(NoticeKind.SYNC, "Sync needs you", "$problem\nOpen passkmp to see more.")

    private companion object {
        val CONFLICT = SyncResult.Conflicted::class
    }
}

/** For a sync that the user asked for in the tray. */
internal fun notSynced(why: String) = Notice(NoticeKind.SYNC, "Not synced", why)

private fun SyncResult.Synced.summary(): String {
    fun Int.commits() = if (this == 1) "1 commit" else "$this commits"
    return when {
        pulled == 0 && pushed == 0 -> "Nothing had changed"
        pushed == 0 -> "Pulled ${pulled.commits()}"
        pulled == 0 -> "Pushed ${pushed.commits()}"
        else -> "Pulled ${pulled.commits()} and pushed $pushed"
    }
}
