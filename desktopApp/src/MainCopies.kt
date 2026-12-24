package no.rosbach.pass

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.core.EntryName

/**
 * What is copied in the main window, which shows [browser]. With [handOver], other programs get it only when the window
 * has the focus, so when that is elsewhere at the end of a copy, the window shows [waiting] until it is back. Without
 * one, they have it at once. [onDelivered] is called when they do. Everything here is for the UI thread.
 */
internal class MainCopies(
    private val browser: Browser,
    private val handOver: HandOver?,
    private val onDelivered: (Copied) -> Unit,
) : HandOver.Window {
    /** The entry that something was copied from, which other programs only get when the window has the focus again. */
    var waiting: EntryName? by mutableStateOf(null)
        private set

    /** What was copied, until other programs have it. */
    private var copied: Copied? = null
    private var isOpen = false
    private var hasFocus = false

    fun onCopied(copy: Copied) {
        if (handOver == null) return onDelivered(copy)
        copied = copy
        waiting = null
        handOver.begin(copy, this)
        when {
            copied == null -> {}
            // Closed just now, so nobody can click it.
            !isOpen -> forget()
            hasFocus -> handOver.finishSoon(this)
            else -> waiting = copy.entry
        }
    }

    /** The window is there, with or without the focus. */
    fun onOpened(hasFocus: Boolean) {
        isOpen = true
        this.hasFocus = hasFocus
    }

    /** The window is gone. What was copied stays on the clipboard until its time is up, but isn't offered again. */
    fun onClosed() {
        isOpen = false
        hasFocus = false
        forget()
    }

    fun onFocusGained() {
        hasFocus = true
        waiting = null
        handOver?.offer(this)
    }

    fun onFocusLost() {
        hasFocus = false
        handOver?.pause(this)
        waiting = copied?.entry
    }

    override fun onDelivered() {
        val copy = checkNotNull(copied)
        forget()
        onDelivered(copy)
    }

    override fun onFailed() {
        val copy = checkNotNull(copied)
        forget()
        browser.notDelivered(copy)
    }

    override fun onEnded() = forget()

    private fun forget() {
        copied = null
        waiting = null
        handOver?.drop(this)
    }
}
