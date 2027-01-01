package no.rosbach.pass.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import java.awt.Component
import java.awt.event.KeyEvent as AwtKeyEvent

private val IS_MAC = System.getProperty("os.name").startsWith("Mac")

/** What shortcuts are pressed with on the system that this runs on. */
internal val COMMAND = if (IS_MAC) Key.MetaLeft else Key.CtrlLeft

private val source = object : Component() {}

/**
 * Types [text] as a window does, where a line break is Enter. `pressKey` sends the key, but not the character, so a
 * field gets nothing from it. All of it comes at once: the UI does nothing in between. Ctrl and [thenCtrl] come last,
 * or Cmd on macOS.
 */
@OptIn(ExperimentalTestApi::class, InternalComposeUiApi::class)
internal fun ComposeUiTest.typeText(text: String, thenCtrl: Key? = null) {
    val root = onRoot().fetchSemanticsNode().root as RootForTest
    runOnUiThread {
        for (char in text) {
            val key = AwtKeyEvent.getExtendedKeyCodeForChar(char.code)
            val events = listOf(
                Triple(AwtKeyEvent.KEY_PRESSED, KeyEventType.KeyDown, key),
                Triple(AwtKeyEvent.KEY_TYPED, KeyEventType.Unknown, AwtKeyEvent.VK_UNDEFINED),
                Triple(AwtKeyEvent.KEY_RELEASED, KeyEventType.KeyUp, key),
            )
            for ([id, type, code] in events) {
                val native = AwtKeyEvent(source, id, 0, 0, code, char)
                val _ = root.sendKeyEvent(KeyEvent(Key(code), type, char.code, nativeEvent = native))
            }
        }
        if (thenCtrl != null) {
            val _ = root.sendKeyEvent(KeyEvent(thenCtrl, KeyEventType.KeyDown, isCtrlPressed = !IS_MAC, isMetaPressed = IS_MAC))
        }
    }
}
