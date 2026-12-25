package no.rosbach.pass.hotkey

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.Os
import no.rosbach.pass.app.Hotkey
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the system answered. It must do so soon. */
internal fun Deferred<Boolean>.answer(): Boolean = runBlocking { withTimeout(5.seconds) { await() } }

@Timeout(30)
class GlobalHotkeyTest {
    @Test
    fun `Linux has none`() {
        assertNull(createGlobalHotkey(Os.LINUX) {})
        assertNull(defaultHotkey(Os.LINUX))
    }

    @Test
    fun `the defaults`() {
        assertEquals("ctrl+alt+p", defaultHotkey(Os.WINDOWS).toString())
        assertEquals("alt+meta+p", defaultHotkey(Os.MAC).toString())
    }

    /** On Linux, the libraries of the others aren't there, as if a system no longer had them. */
    @Test
    fun `without what it needs from the system, every hotkey is refused`() {
        assumeTrue(Os.current == Os.LINUX)
        for (os in listOf(Os.WINDOWS, Os.MAC)) {
            assertNotNull(createGlobalHotkey(os) {}).use {
                assertFalse(it.register(Hotkey.parse("ctrl+alt+p")).answer(), "$os")
                assertTrue(it.register(null).answer(), "$os")
            }
        }
    }
}
