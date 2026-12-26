package no.rosbach.pass.phone

import android.os.Handler
import android.os.Looper
import android.util.Log
import no.rosbach.pass.app.withoutMessage

/** For the log of the phone. */
internal const val TAG = "pass"

/**
 * Has Android log an exception that nobody caught without its message, which may quote what the code was working on.
 * The app still ends.
 *
 * Before it asks any handler, Android itself logs what gets out of a thread, with the message. So on the main thread
 * it is caught before that. On other threads it can't be, but coroutines, which is all that we start, give theirs
 * straight to the handler. Only what a thread of a library throws is still logged whole.
 *
 * Called on the main thread, before anything else runs there.
 */
internal fun logFailuresWithoutMessages() {
    val androids = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, e -> androids?.uncaughtException(thread, e.stripped()) }
    val _ = Handler(Looper.getMainLooper()).postAtFrontOfQueue {
        // It takes the place of Android's loop, and never returns.
        try {
            Looper.loop()
        } catch (e: Throwable) {
            throw e.stripped()
        }
    }
}

/** Says what kind of failure it was, and where. */
private class UnexpectedFailure(message: String) : RuntimeException(message)

private fun Throwable.stripped(): Throwable =
    this as? UnexpectedFailure ?: UnexpectedFailure(withoutMessage()).also { it.stackTrace = stackTrace }

internal fun logFailure(what: String, e: Throwable) {
    val _ = Log.e(TAG, "$what: ${e.withoutMessage()}")
}
