package no.rosbach.pass.hotkey

import no.rosbach.pass.app.Hotkey
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemoryLayout.PathElement.groupElement
import kotlin.test.Test
import kotlin.test.assertEquals

/** Against the values in the systems' own headers, as neither system is here to ask. */
class HotkeyCodesTest {
    private fun hotkey(text: String) = checkNotNull(Hotkey.parse(text))

    @Test
    fun `the codes for Windows and macOS`() {
        // From "Virtual-Key Codes" on Microsoft Learn, and from HIToolbox/Events.h of the macOS 11.3 SDK.
        val codes = mapOf(
            "a" to (0x41 to 0x00), "b" to (0x42 to 0x0B), "c" to (0x43 to 0x08), "d" to (0x44 to 0x02),
            "e" to (0x45 to 0x0E), "f" to (0x46 to 0x03), "g" to (0x47 to 0x05), "h" to (0x48 to 0x04),
            "i" to (0x49 to 0x22), "j" to (0x4A to 0x26), "k" to (0x4B to 0x28), "l" to (0x4C to 0x25),
            "m" to (0x4D to 0x2E), "n" to (0x4E to 0x2D), "o" to (0x4F to 0x1F), "p" to (0x50 to 0x23),
            "q" to (0x51 to 0x0C), "r" to (0x52 to 0x0F), "s" to (0x53 to 0x01), "t" to (0x54 to 0x11),
            "u" to (0x55 to 0x20), "v" to (0x56 to 0x09), "w" to (0x57 to 0x0D), "x" to (0x58 to 0x07),
            "y" to (0x59 to 0x10), "z" to (0x5A to 0x06),
            "0" to (0x30 to 0x1D), "1" to (0x31 to 0x12), "2" to (0x32 to 0x13), "3" to (0x33 to 0x14),
            "4" to (0x34 to 0x15), "5" to (0x35 to 0x17), "6" to (0x36 to 0x16), "7" to (0x37 to 0x1A),
            "8" to (0x38 to 0x1C), "9" to (0x39 to 0x19),
            "f1" to (0x70 to 0x7A), "f2" to (0x71 to 0x78), "f3" to (0x72 to 0x63), "f4" to (0x73 to 0x76),
            "f5" to (0x74 to 0x60), "f6" to (0x75 to 0x61), "f7" to (0x76 to 0x62), "f8" to (0x77 to 0x64),
            "f9" to (0x78 to 0x65), "f10" to (0x79 to 0x6D), "f11" to (0x7A to 0x67), "f12" to (0x7B to 0x6F),
            "space" to (0x20 to 0x31),
        )
        assertEquals(Hotkey.KEYS.toSet(), codes.keys)
        for ([key, expected] in codes) {
            val hotkey = hotkey("ctrl+$key")
            assertEquals(expected, windowsKeyCode(hotkey) to macKeyCode(hotkey), key)
        }
        // With MOD_NOREPEAT on Windows.
        val modifiers = mapOf(
            "ctrl+p" to (0x4002 to 0x1000),
            "alt+p" to (0x4001 to 0x0800),
            "meta+p" to (0x4008 to 0x0100),
            "ctrl+shift+p" to (0x4006 to 0x1200),
            "ctrl+alt+shift+meta+p" to (0x400F to 0x1B00),
        )
        for ([text, expected] in modifiers) {
            assertEquals(expected, windowsModifiers(hotkey(text)) to macModifiers(hotkey(text)), text)
        }
    }

    @Test
    fun `the layout of MSG and EventHotKeyID`() {
        // On 64-bit systems. An HWND, WPARAM and LPARAM have 8 bytes, and the others 4.
        assertLayout(
            User32.MSG, 48,
            "hwnd" to 0, "message" to 8, "wParam" to 16, "lParam" to 24, "time" to 32, "pt" to 36, "lPrivate" to 44,
        )
        assertLayout(Carbon.EVENT_HOT_KEY_ID, 8, "signature" to 0, "id" to 4)
        assertLayout(Carbon.EVENT_TYPE_SPEC, 8, "eventClass" to 0, "eventKind" to 4)
    }

    private fun assertLayout(layout: MemoryLayout, size: Long, vararg offsets: Pair<String, Long>) {
        assertEquals(size, layout.byteSize())
        for ([name, offset] in offsets) assertEquals(offset, layout.byteOffset(groupElement(name)), name)
    }

    @Test
    fun `Java can make calls with every signature`() {
        // Without an address, so nothing is looked up or called.
        for (signature in User32.SIGNATURES + Carbon.SIGNATURES) {
            val _ = Linker.nativeLinker().downcallHandle(signature)
        }
    }

    @Test
    fun `constants of four letters`() {
        assertEquals(0x6B657962, fourCharCode("keyb"))
        assertEquals(0x2D2D2D2D, fourCharCode("----"))
    }
}
