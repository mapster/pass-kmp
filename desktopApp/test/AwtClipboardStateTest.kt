package no.rosbach.pass

import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.ok
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the clipboard of a session doesn't show, with one that behaves as AWT's do. No display is needed. */
class AwtClipboardStateTest {
    private class FakeAwtClipboard : Clipboard("test") {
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

    private val system = FakeAwtClipboard()
    private val clipboard = AwtClipboard(system)

    private fun put(text: String) = clipboard.put(text.toCharArray(), secret = true)

    @Test
    fun `a busy clipboard is an error, and can still be cleared later`() {
        assertEquals(Unit.ok(), put("one"))
        val one = system.native
        system.busy = true
        assertEquals(ClipboardBusy.err(), put("two"))
        assertEquals(ClipboardBusy.err(), clipboard.clearOwn())
        assertEquals(one, system.native)

        system.busy = false
        assertEquals(Unit.ok(), clipboard.clearOwn())

        assertEquals("", system.text())
    }

    @Test
    fun `a failed copy doesn't make another program's text ours`() {
        assertEquals(Unit.ok(), put("one"))
        system.takenByAnother()
        system.busy = true
        assertEquals(ClipboardBusy.err(), put("two"))
        system.busy = false

        assertEquals(Unit.ok(), clipboard.clearOwn())

        assertEquals(null, system.native)
    }

    @Test
    fun `the text is wiped when it is cleared, and the caller's array is not kept`() {
        val text = "password".toCharArray()
        assertEquals(Unit.ok(), clipboard.put(text, secret = true))
        text.fill('x')
        val own = checkNotNull(system.native)
        assertEquals("password", own.getTransferData(DataFlavor.stringFlavor))

        assertEquals(Unit.ok(), clipboard.clearOwn())

        assertFails { own.getTransferData(DataFlavor.stringFlavor) }
        assertContentEquals("xxxxxxxx".toCharArray(), text)
    }

    @Test
    fun `what is held can be offered again after another program took the clipboard`() {
        assertEquals(Unit.ok(), put("one"))
        clipboard.hold()
        system.takenByAnother()

        assertTrue(clipboard.offerAgain())

        assertEquals("one", system.text())
        // It isn't held any more.
        system.takenByAnother()
        assertFalse(clipboard.offerAgain())
        assertEquals(null, system.native)
    }

    @Test
    fun `what isn't held is gone when another program took the clipboard`() {
        assertFalse(clipboard.offerAgain())
        assertEquals(Unit.ok(), put("one"))
        assertTrue(clipboard.offerAgain())
        system.takenByAnother()
        clipboard.hold()

        assertFalse(clipboard.offerAgain())

        assertEquals(null, system.native)
    }

    @Test
    fun `clearing also wipes what is held, and leaves what another program copied`() {
        assertEquals(Unit.ok(), put("one"))
        val own = checkNotNull(system.native)
        clipboard.hold()
        system.takenByAnother()
        assertEquals("one", own.getTransferData(DataFlavor.stringFlavor))

        assertEquals(Unit.ok(), clipboard.clearOwn())

        assertFails { own.getTransferData(DataFlavor.stringFlavor) }
        assertFalse(clipboard.offerAgain())
        assertEquals(null, system.native)
    }
}
