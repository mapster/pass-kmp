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
 * while a window of the app has the focus, so copy before hiding it. Clearing needs no window.
 *
 * ## String exposure
 *
 * AWT wants text as a `String`, which can't be wiped. This keeps a `CharArray`, wiped when the text is cleared or
 * replaced, but makes a `String` of it each time that a program asks for the text, and on macOS and Windows already
 * when it is copied. Besides, the system and every program that has read the clipboard have their own copies.
 */
class AwtClipboard(
    private val clipboard: Clipboard = Toolkit.getDefaultToolkit().systemClipboard,
) : SystemClipboard {
    /** The one that AWT tells about changes, if any. What it had may have been replaced since. */
    private var last: SecretText? = null

    @Synchronized
    override fun put(text: CharArray, secret: Boolean): Outcome<Unit, ClipboardBusy> =
        replaceWith(SecretText(text.copyOf(), secret))

    @Synchronized
    override fun clearOwn(): Outcome<Unit, ClipboardBusy> {
        // On macOS, AWT finds out about other programs only when it is asked for the contents, or the app is activated.
        if (IS_MAC) clipboard.getContents(null)
        if (last?.isOnClipboard != true) return Unit.ok()
        // Not an offer of no types at all, which makes wl-paste hang or crash under Sway.
        replaceWith(SecretText(CharArray(0), secret = false)).ifError { return it.err() }
        last = null
        return Unit.ok()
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

    /** Owns [text], and wipes it when AWT says that the clipboard has something else. */
    private class SecretText(private val text: CharArray, private val secret: Boolean) : Transferable, ClipboardOwner {
        @Volatile
        var isOnClipboard: Boolean = true
            private set

        private var wiped = false

        @Synchronized
        fun wipe() {
            text.fill('\u0000')
            wiped = true
        }

        override fun lostOwnership(clipboard: Clipboard, contents: Transferable) {
            isOnClipboard = false
            wipe()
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
