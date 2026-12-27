package no.rosbach.pass.app.notices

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
import no.rosbach.pass.core.errors.LocalNetworkBlocked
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

/** What a notification is about. A new one takes the place of the last one of its kind. */
enum class NoticeKind { COPIED, KEY, SYNC }

/** What a phone does with its notifications: shows [new] ones, and takes away those that aren't true any more. */
data class PhoneNews(val new: List<Notice>, val gone: Set<NoticeKind>)

/** A notification, in plain text that can be shown as it is. One that [isBrief] goes away by itself. */
data class Notice(val kind: NoticeKind, val title: String, val body: String, val isBrief: Boolean = false)

/** Whether nothing gets better until the user does something in the app or on the server. */
val SyncError.needsUser: Boolean
    get() = when (this) {
        is UnknownHostKey, is HostKeyChanged, is NoMatchingKey, is AuthenticationRejected, RemoteHistoryRewritten,
        is FilesChangedOutside,
        -> true
        // What passes, or what the user was told when it happened.
        is RemoteUnreachable, is AuthenticationTimedOut, is RemoteRejected, is GitIoFailure, is UnrepresentableNames,
        LocalNetworkBlocked,
        is CardIoError, is WrongPin, PinBlocked, PinTooLong, PinKdfUnsupported, PinEntryCancelled,
        -> false
    }

/**
 * For any field of [entry], or without one, for the password of a new entry that isn't saved yet. One that [mayBeOld]
 * says so, as the window that was copied in may be gone, or show something else by now.
 */
fun copiedNotice(entry: EntryName?, secondsLeft: Long, mayBeOld: Boolean = false): Notice {
    val seconds = if (secondsLeft == 1L) "1 second" else "$secondsLeft seconds"
    val what = entry?.path?.forDisplay() ?: "the new password"
    val warning = if (mayBeOld) entry?.mayBeOldMessage() else null
    val body = listOfNotNull(warning, "Clears in $seconds").joinToString(" ")
    return Notice(NoticeKind.COPIED, "Copied $what", body, isBrief = warning == null)
}

/**
 * Decides when there is something new to tell. For one run of the app, which the user knows as [appName], and one
 * thread at a time.
 */
class Notices(private val appName: String = "passkmp") {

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

    /**
     * For a phone, which tells by itself only of keys that expire or have expired, and of a conflict, each as the
     * functions above do. The app says the rest when it is open. Unless it [canShow] them, there is nothing new, and it
     * is told later. What is gone can be told about again when it comes back, as nobody sees the first one any more.
     */
    fun forPhone(sync: SyncState?, warnings: List<KeyWarning>, canShow: Boolean): PhoneNews {
        val expiring = warnings.filter { it is KeyWarning.Expired || it is KeyWarning.ExpiresSoon }
        val conflict = sync?.takeIf { it.conflicts.isNotEmpty() }?.copy(lastError = null)
        if (expiring.isEmpty()) hasToldOfKeys = false
        if (conflict == null) toldOfSync.clear()
        return PhoneNews(
            new = if (canShow) listOfNotNull(forKeys(expiring), conflict?.let(::forSync)) else emptyList(),
            gone = setOfNotNull(
                NoticeKind.KEY.takeIf { expiring.isEmpty() },
                NoticeKind.SYNC.takeIf { conflict == null },
            ),
        )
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
        Notice(NoticeKind.SYNC, "Sync needs you", "$problem\nOpen $appName to see more.")

    private companion object {
        val CONFLICT = SyncResult.Conflicted::class
    }
}

/** For a sync that the user asked for in the tray. */
fun notSynced(why: String) = Notice(NoticeKind.SYNC, "Not synced", why)

private fun SyncResult.Synced.summary(): String {
    fun Int.commits() = if (this == 1) "1 commit" else "$this commits"
    return when {
        pulled == 0 && pushed == 0 -> "Nothing had changed"
        pushed == 0 -> "Pulled ${pulled.commits()}"
        pulled == 0 -> "Pushed ${pushed.commits()}"
        else -> "Pulled ${pulled.commits()} and pushed $pushed"
    }
}
