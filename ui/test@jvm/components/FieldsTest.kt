package no.rosbach.pass.ui.components

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(InternalComposeUiApi::class)
class FieldsTest {
    private fun event(
        key: Key = Key.S,
        type: KeyEventType = KeyEventType.KeyDown,
        ctrl: Boolean = false,
        cmd: Boolean = false,
        shift: Boolean = false,
        alt: Boolean = false,
    ) = KeyEvent(
        key, type, isCtrlPressed = ctrl, isMetaPressed = cmd, isShiftPressed = shift, isAltPressed = alt,
    )

    @Test
    fun `a shortcut is with ⌘ on macOS and with Ctrl elsewhere, and with nothing else`() {
        for (onMac in listOf(true, false)) {
            fun isShortcut(event: KeyEvent) = event.isShortcut(Key.S, onMac)
            assertEquals(onMac, isShortcut(event(cmd = true)))
            assertEquals(!onMac, isShortcut(event(ctrl = true)))
            val others = listOf(
                event(),
                event(ctrl = true, cmd = true),
                event(ctrl = !onMac, cmd = onMac, shift = true),
                event(ctrl = !onMac, cmd = onMac, alt = true),
                event(Key.N, ctrl = !onMac, cmd = onMac),
                event(type = KeyEventType.KeyUp, ctrl = !onMac, cmd = onMac),
            )
            assertEquals(emptyList(), others.filter(::isShortcut), "on macOS: $onMac")
        }
    }
}
