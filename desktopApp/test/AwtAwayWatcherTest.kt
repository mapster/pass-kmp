package no.rosbach.pass

import org.junit.jupiter.api.Timeout
import java.awt.Desktop
import java.awt.desktop.ScreenSleepListener
import java.awt.desktop.SystemEventListener
import java.awt.desktop.SystemSleepListener
import java.awt.desktop.UserSessionListener
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The events are called here as AWT would. Whether macOS and Windows send them has never been tried. */
@Timeout(30)
class AwtAwayWatcherTest {
    /** The threads that it was called on. */
    private val calls = LinkedBlockingQueue<Thread>()

    private class FakeDesktop(vararg val supported: Desktop.Action) : AppEvents {
        val listeners = mutableListOf<SystemEventListener>()
        override fun isSupported(action: Desktop.Action) = action in supported
        override fun add(listener: SystemEventListener) {
            listeners += listener
        }

        val sleep get() = listeners.filterIsInstance<SystemSleepListener>()
        val screen get() = listeners.filterIsInstance<ScreenSleepListener>()
        val session get() = listeners.filterIsInstance<UserSessionListener>()
    }

    private fun watch(vararg supported: Desktop.Action) =
        FakeDesktop(*supported).also { watchAway(it) { calls.add(Thread.currentThread()) } }

    private fun assertCalledOnce() {
        val thread = assertNotNull(calls.poll(5, TimeUnit.SECONDS))
        assertNotEquals(Thread.currentThread(), thread, "AWT's thread has to wait for it")
        assertNoCall()
    }

    private fun assertNoCall() = assertNull(calls.poll(50, TimeUnit.MILLISECONDS))

    @Test
    fun `it is called when the computer is about to sleep, and not when it wakes up`() {
        val desktop = watch(Desktop.Action.APP_EVENT_SYSTEM_SLEEP, Desktop.Action.APP_EVENT_USER_SESSION)

        desktop.sleep.single().systemAboutToSleep(null)
        assertCalledOnce()
        desktop.sleep.single().systemAwoke(null)
        assertNoCall()
    }

    @Test
    fun `it is called when the user leaves the session, and not when they are back`() {
        val desktop = watch(Desktop.Action.APP_EVENT_SYSTEM_SLEEP, Desktop.Action.APP_EVENT_USER_SESSION)

        desktop.session.single().userSessionDeactivated(null)
        assertCalledOnce()
        desktop.session.single().userSessionActivated(null)
        assertNoCall()
    }

    @Test
    fun `it is called when the display goes to sleep, and not when it wakes up`() {
        val desktop = watch(Desktop.Action.APP_EVENT_SCREEN_SLEEP)

        desktop.screen.single().screenAboutToSleep(null)
        assertCalledOnce()
        desktop.screen.single().screenAwoke(null)
        assertNoCall()
        assertEquals(1, desktop.listeners.size)
    }

    @Test
    fun `it only listens to what is supported`() {
        assertEquals(0, watch().listeners.size)
        val sleep = watch(Desktop.Action.APP_EVENT_SYSTEM_SLEEP)
        assertEquals(1 to 0, sleep.sleep.size to sleep.session.size)
        val session = watch(Desktop.Action.APP_EVENT_USER_SESSION)
        assertEquals(0 to 1, session.sleep.size to session.session.size)
    }
}
