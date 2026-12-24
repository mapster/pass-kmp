package no.rosbach.pass

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

@Tag("sway")
@Timeout(30)
class WindowFailureTest {
    @BeforeEach
    fun checkSession() = assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")

    @Test
    fun `a window that fails neither ends the app nor opens a dialog`() {
        prepareWindows()
        val failures = CopyOnWriteArrayList<String?>()
        var isFailing by mutableStateOf(true)
        application(exitProcessOnExit = false) {
            if (isFailing) {
                FailingTo({
                    failures += it.message
                    isFailing = false
                }) { Window(onCloseRequest = {}) { error("test") } }
            } else {
                Window(onCloseRequest = {}) { androidx.compose.runtime.LaunchedEffect(Unit) { exitApplication() } }
            }
        }

        assertEquals("test", failures.first())
        assertEquals(1, failures.size)
        assertEquals(emptyList(), java.awt.Window.getWindows().filter { it is java.awt.Dialog && it.isVisible })
    }
}
