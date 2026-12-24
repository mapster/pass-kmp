package no.rosbach.pass

import no.rosbach.pass.app.copy.SystemClipboard
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.SystemFlavorMap
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.IOException

/** A [SystemClipboard] for a system that may only pass on what is copied while the app has the focus. */
interface DesktopClipboard : SystemClipboard {
    /** Whether what [put] put there last is still on the clipboard. */
    val hasText: Boolean

    /**
     * Keeps what [put] put there last for [offerAgain], until [release], or until it is cleared or replaced, also when
     * another program takes the clipboard before that. Does nothing when one has already.
     */
    fun hold()

    /**
     * Puts what [put] put there last on the clipboard again, as if it was copied now. After [hold], this also replaces
     * what another program has copied since. Returns false when the text is gone, or the clipboard is busy.
     */
    fun offerAgain(): Boolean

    /** Ends [hold]. The text is wiped now if another program has the clipboard, and otherwise when one takes it. */
    fun release()
}

/**
 * The clipboard of the desktop, through AWT. It knows whether the clipboard still has its text by AWT telling it when
 * another program takes over, so it never reads what others copy.
 *
 * A secret has a hint that asks clipboard managers not to keep it:
 * - Linux: `x-kde-passwordManagerHint`. Sway drops it for Wayland programs, so there only X11 programs see it.
 * - macOS and Windows: `org.nspasteboard.ConcealedType` and `ExcludeClipboardContentFromMonitorProcessing`. The whole
 *   class is untested on both.
 *
 * On Linux, the text is gone from the clipboard when the app ends. Under Sway, Wayland programs only get what is copied
 * while a window of the app has the focus, and still has it a moment later. So copy before hiding it. Without the
 * focus, [hold] the text, and [offerAgain] when a window gets it: Sway then first puts back what Wayland had.
 * Clearing needs no window.
 *
 * ## String exposure
 *
 * AWT wants text as a `String`, which can't be wiped. This keeps a `CharArray`, wiped when the text is cleared or
 * replaced (or later, see [hold]), but makes a `String` of it each time that a program asks for the text, and on macOS
 * and Windows already when it is copied. Besides, the system and every program that has read the clipboard have their
 * own copies.
 */
class AwtClipboard(
    private val clipboard: Clipboard = Toolkit.getDefaultToolkit().systemClipboard,
) : DesktopClipboard {
    /** The one that AWT tells about changes, if any. What it had may have been replaced since. */
    private var last: SecretText? = null

    @Synchronized
    override fun put(text: CharArray, secret: Boolean): Outcome<Unit, ClipboardBusy> =
        replaceWith(SecretText(text.copyOf(), secret))

    @Synchronized
    override fun clearOwn(): Outcome<Unit, ClipboardBusy> {
        // On macOS, AWT finds out about other programs only when it is asked for the contents, or the app is activated.
        if (IS_MAC) clipboard.getContents(null)
        val own = last ?: return Unit.ok()
        if (!own.isOnClipboard) {
            own.wipe()
            last = null
            return Unit.ok()
        }
        // Not an offer of no types at all, which makes wl-paste hang or crash under Sway.
        replaceWith(SecretText(CharArray(0), secret = false)).ifError { return it.err() }
        last = null
        return Unit.ok()
    }

    override val hasText: Boolean
        @Synchronized get() = last?.isOnClipboard == true

    @Synchronized
    override fun hold() {
        last?.hold()
    }

    @Synchronized
    override fun offerAgain(): Boolean {
        // As a new one, since AWT may be about to tell this one that it was replaced.
        val again = last?.copy() ?: return false
        return replaceWith(again) is Outcome.Ok
    }

    @Synchronized
    override fun release() {
        last?.release()
    }

    private fun replaceWith(next: SecretText): Outcome<Unit, ClipboardBusy> {
        val previous = last
        // Asked first, since AWT tells the previous one that it was replaced, also when that fails.
        val hadOwnText = previous?.isOnClipboard == true
        try {
            clipboard.setContents(next, next)
        } catch (_: IllegalStateException) {
            // On Windows, when another program has the clipboard open. It still has the previous text, but AWT has made
            // the next one the owner, and tells only that one when another program takes over.
            next.wipe()
            if (hadOwnText) last = next
            return ClipboardBusy.err()
        }
        previous?.wipe()
        last = next
        return Unit.ok()
    }

    /** Owns [text], and wipes it when AWT says that the clipboard has something else, unless it [isHeld]. */
    private class SecretText(private val text: CharArray, private val secret: Boolean) : Transferable, ClipboardOwner {
        @Volatile
        var isOnClipboard: Boolean = true
            private set

        /** Whether it is kept when it is no longer on the clipboard. */
        private var isHeld = false

        private var wiped = false

        @Synchronized
        fun hold() {
            isHeld = true
        }

        @Synchronized
        fun release() {
            isHeld = false
            if (!isOnClipboard) wipe()
        }

        /** The same text, held if this is, or null when that is wiped. */
        @Synchronized
        fun copy(): SecretText? =
            if (wiped) null else SecretText(text.copyOf(), secret).also { it.isHeld = isHeld }

        @Synchronized
        fun wipe() {
            text.fill('\u0000')
            wiped = true
        }

        @Synchronized
        override fun lostOwnership(clipboard: Clipboard, contents: Transferable) {
            isOnClipboard = false
            if (!isHeld) wipe()
        }

        override fun getTransferDataFlavors(): Array<DataFlavor> =
            if (secret) arrayOf(DataFlavor.stringFlavor, HINT) else arrayOf(DataFlavor.stringFlavor)

        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor in transferDataFlavors

        @Synchronized
        override fun getTransferData(flavor: DataFlavor): Any = when {
            !isDataFlavorSupported(flavor) -> throw UnsupportedFlavorException(flavor)
            wiped -> throw IOException("The text is no longer on the clipboard")
            flavor == HINT -> HINT_CONTENT.inputStream()
            else -> text.concatToString()
        }
    }

    private companion object {
        private val OS = System.getProperty("os.name")
        val IS_MAC = OS.startsWith("Mac")
        val IS_WINDOWS = OS.startsWith("Windows")

        /** Stands for the hint. Its name on the system's clipboard is the native one. */
        val HINT = DataFlavor("application/x-passkmp-secret; class=java.io.InputStream")
        val HINT_CONTENT = (if (IS_MAC || IS_WINDOWS) "" else "secret").encodeToByteArray()

        init {
            val native = when {
                IS_MAC -> "org.nspasteboard.ConcealedType"
                IS_WINDOWS -> "ExcludeClipboardContentFromMonitorProcessing"
                else -> "x-kde-passwordManagerHint"
            }
            (SystemFlavorMap.getDefaultFlavorMap() as SystemFlavorMap).setNativesForFlavor(HINT, arrayOf(native))
        }
    }
}
