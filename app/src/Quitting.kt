package no.rosbach.pass.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.SecretClipboard
import kotlin.time.Duration.Companion.seconds

/**
 * Whether the app can end when the user wants that: not before a draft is saved or discarded, and what the user has
 * said yes to is done. Only used on the UI thread, which [ui] runs on.
 */
class Quitting(private val ui: CoroutineScope, private val app: QuittingApp) {
    private var isQuitting = false

    /** Waits for a change to the store that the user has said yes to, and then quits. */
    private var quittingLater: Job? = null

    /**
     * As the user chooses it outside of the main window: ends the app, but when that would lose a draft, the main
     * window asks first. Returns whether the app goes on for now, also when that is only until a change has been made,
     * see [quit].
     */
    @IgnorableReturnValue
    fun ask(): Boolean {
        val draft = app.main?.editor?.state?.value
        // The fields of an open window may have changes that the draft hasn't got yet.
        val mayLoseDraft = draft != null && (draft.isDirty || app.isMainOpen)
        if (!mayLoseDraft || !app.canAsk) {
            quit()
            return !isQuitting
        }
        app.isQuitWanted = true
        app.openMain()
        return true
    }

    /**
     * Ends the app. A rename, a deletion or a repair that the user has said yes to is waited for first, as a save is.
     * When that fails, the app goes on, and the main window says why.
     */
    fun quit() {
        if (isQuitting || quittingLater?.isActive == true) return
        val main = app.main
        if (main != null && main.isChanging) {
            quittingLater = ui.launch {
                val areMade = main.awaitChanges()
                quittingLater = null
                // There may be another one by now, or a draft.
                if (areMade) {
                    ask()
                } else {
                    app.isQuitWanted = false
                    app.openMain()
                }
            }
            return
        }
        isQuitting = true
        app.onQuit()
    }
}

/** What [Quitting] needs of an app. */
interface QuittingApp {
    /** Null until the state is [AppState.Ready]. */
    val main: MainModel?
    val isMainOpen: Boolean

    /** Whether the main window can ask about a draft. */
    val canAsk: Boolean

    /** Whether it does, or will when it is open. */
    var isQuitWanted: Boolean

    /** Shows the main window, where that is possible. */
    fun openMain()

    /** Called once: the app is to end now. */
    fun onQuit()
}

/** Ends what goes on in this scope. Returns false when something can't be stopped, such as a wait for a touch. */
suspend fun CoroutineScope.cancelAtEnd(): Boolean {
    // Not within the block, which has a scope of its own.
    val job = coroutineContext.job
    return withTimeoutOrNull(JOIN_TIME) { job.cancelAndJoin() } != null
}

/**
 * Closes it when the scope that it works in has ended. Tries again when another program is using the clipboard, since
 * the timer that does so otherwise has ended too. Returns whether it is cleared.
 */
fun SecretClipboard.closeAtEnd(): Boolean {
    repeat(CLEARING_TRIES) {
        close()
        if (clearsAt.value == null) return true
        Thread.sleep(CLEARING_PAUSE_MILLIS)
    }
    return false
}

private val JOIN_TIME = 3.seconds
private const val CLEARING_TRIES = 5
private const val CLEARING_PAUSE_MILLIS = 100L
