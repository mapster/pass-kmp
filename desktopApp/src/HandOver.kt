package no.rosbach.pass

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.SecretClipboard
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.milliseconds

/**
 * Sees to it that other programs get what is copied, where they only do so while a window of the app has the focus, and
 * for a moment after, as under Sway. There is one for all windows, since there is one clipboard: a newer copy ends one
 * that waits, wherever that was made. Everything here is for the UI thread, which [scope] must run on.
 *
 * A window gives its copy to [begin], which holds the text, so that it isn't lost when another program has the
 * clipboard. When the window has the focus, it calls [finishSoon], or [offer] if it got the focus after the copy, and
 * when it loses the focus before it hears more, [pause]. The text is cleared in time all the same.
 *
 * Sway sometimes takes the clipboard back a moment after the window got the focus, for what it had before, and no event
 * tells. So when the text is gone at the end of that moment, it is offered again, up to three times.
 */
internal class HandOver(
    private val secrets: SecretClipboard,
    private val clipboard: DesktopClipboard,
    private val scope: CoroutineScope,
) {
    /** What a window hears about its copy: one of these, once, unless it calls [drop] first. */
    interface Window {
        /** Other programs can get what was copied. */
        fun onDelivered()

        /** Another program took the clipboard back every time. There is nothing on it from this copy any more. */
        fun onFailed()

        /** The text was cleared, or something else was copied since. */
        fun onEnded()
    }

    private class Pending(val number: Int, val window: Window)

    private var pending: Pending? = null
    private var finishing: Job? = null

    init {
        // This changes with each copy, too.
        scope.launch { secrets.clearsAt.collect { endIfOver() } }
    }

    /** Holds what was [copied] in [window], until other programs have it. */
    fun begin(copied: Copied, window: Window) {
        val previous = take()
        if (previous != null && previous.window !== window) previous.window.onEnded()
        pending = Pending(copied.number, window)
        clipboard.hold()
        endIfOver()
    }

    /** Offers the text of [window] again, which has got the focus, and finishes soon. */
    fun offer(window: Window) {
        if (!isPendingFor(window)) return
        // When that fails, it is tried again.
        val _ = clipboard.offerAgain()
        finishSoon(window)
    }

    /** Finishes once others have had the time to get the text of [window], which must have the focus until then. */
    fun finishSoon(window: Window) {
        if (isPendingFor(window)) finishSoon(offersLeft = 3)
    }

    /** Stops [finishSoon], as [window] has lost the focus. The text is still held. */
    fun pause(window: Window) {
        if (pending?.window === window) stopFinishing()
    }

    /** Lets go of the text of [window], which hears nothing more. It stays on the clipboard if it is there. */
    fun drop(window: Window) {
        if (pending?.window === window) letGo()
    }

    private fun isPendingFor(window: Window): Boolean {
        endIfOver()
        return pending?.window === window
    }

    private fun endIfOver() {
        val current = pending ?: return
        if (secrets.isCurrent(current.number)) return
        letGo()
        current.window.onEnded()
    }

    private fun finishSoon(offersLeft: Int) {
        stopFinishing()
        // When this is cancelled, it doesn't go on after the delay, even if that was over.
        finishing = scope.launch {
            delay(TIME)
            finishing = null
            finish(offersLeft)
        }
    }

    private fun finish(offersLeft: Int) {
        endIfOver()
        val current = pending ?: return
        when {
            clipboard.hasText -> {
                // A newer copy may have come just now.
                if (!secrets.handedOver(current.number)) return endIfOver()
                letGo()
                current.window.onDelivered()
            }
            offersLeft > 0 -> {
                LOG.info("The clipboard was taken back, so the text is offered again")
                val _ = clipboard.offerAgain()
                finishSoon(offersLeft - 1)
            }
            else -> {
                LOG.warn("The clipboard was taken back every time, so the copy failed")
                letGo()
                // There is nothing to clear any more.
                secrets.clear(current.number)
                current.window.onFailed()
            }
        }
    }

    private fun letGo() {
        if (take() != null) clipboard.release()
    }

    private fun take(): Pending? {
        stopFinishing()
        return pending.also { pending = null }
    }

    private fun stopFinishing() {
        finishing?.cancel()
        finishing = null
    }

    private companion object {
        val LOG = LoggerFactory.getLogger(HandOver::class.java)

        /**
         * Sway asks for the types of what was copied before it passes it on, and drops it if the focus is gone by then.
         * That has always been quick enough, so this is only to be sure when the computer is busy.
         */
        val TIME = 100.milliseconds
    }
}
