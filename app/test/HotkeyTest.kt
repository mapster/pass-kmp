package no.rosbach.pass.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class HotkeyTest {
    @Test
    fun `it is read, and printed the same way`() {
        val expected = mapOf(
            "ctrl+alt+p" to Hotkey(ctrl = true, alt = true, shift = false, meta = false, key = "p"),
            "alt+meta+p" to Hotkey(ctrl = false, alt = true, shift = false, meta = true, key = "p"),
            "ctrl+alt+shift+meta+f12" to Hotkey(ctrl = true, alt = true, shift = true, meta = true, key = "f12"),
            "meta+space" to Hotkey(ctrl = false, alt = false, shift = false, meta = true, key = "space"),
            "ctrl+0" to Hotkey(ctrl = true, alt = false, shift = false, meta = false, key = "0"),
        )
        for ([text, hotkey] in expected) {
            assertEquals(hotkey, Hotkey.parse(text), text)
            assertEquals(text, hotkey.toString())
        }
    }

    @Test
    fun `case, spaces and the order of the modifiers don't matter`() {
        assertEquals("ctrl+alt+shift+p", Hotkey.parse(" Shift + ALT+Ctrl + P ").toString())
    }

    @Test
    fun `every key can be used`() {
        val keys = ('a'..'z').map { "$it" } + ('0'..'9').map { "$it" } + (1..12).map { "f$it" } + "space"
        assertEquals(keys.toSet(), Hotkey.KEYS.toSet())
        for (key in keys) assertEquals(key, Hotkey.parse("ctrl+$key")?.key)
    }

    @Test
    fun `anything else isn't one`() {
        for (text in listOf(
            "", "p", "shift+p", "ctrl", "ctrl+", "+p", "ctrl+alt", "ctrl+ctrl+p", "ctrl+p+q", "p+ctrl", "ctrl++p",
            "ctrl+f0", "ctrl+f13", "ctrl+æ", "ctrl+enter", "cmd+p", "ctrl alt p",
        )) assertNull(Hotkey.parse(text), text)
    }

    @Test
    fun `one that can't be used can't be made`() {
        assertFailsWith<IllegalArgumentException> { Hotkey(false, false, true, false, "p") }
        assertFailsWith<IllegalArgumentException> { Hotkey(true, false, false, false, "P") }
    }

    @Test
    fun `the setting is the default, none or its own`() {
        val default = checkNotNull(Hotkey.parse("ctrl+alt+p"))
        assertEquals(default, Settings().hotkey(default))
        assertNull(Settings(popupHotkey = "").hotkey(default))
        assertEquals("meta+space", Settings(popupHotkey = "meta+space").hotkey(default).toString())
    }
}
