package no.rosbach.pass

import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable

/** Behaves as AWT's own do. No display is needed. */
internal class FakeAwtClipboard : Clipboard("test") {
    var busy = false
    var native: Transferable? = null

    override fun setContents(contents: Transferable, owner: ClipboardOwner?) {
        val oldOwner = this.owner
        // As sun.awt.datatransfer.SunClipboard does, also when it then fails.
        this.owner = owner
        if (!busy) native = contents
        if (oldOwner != null && oldOwner !== owner) oldOwner.lostOwnership(this, contents)
        if (busy) throw IllegalStateException("cannot open system clipboard")
    }

    fun takenByAnother() {
        val replaced = native
        native = null
        owner?.lostOwnership(this, checkNotNull(replaced))
        owner = null
    }

    fun text(): Any? = native?.getTransferData(DataFlavor.stringFlavor)
}
