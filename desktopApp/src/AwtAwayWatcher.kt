package no.rosbach.pass

import org.slf4j.LoggerFactory
import java.awt.Desktop
import java.awt.desktop.ScreenSleepEvent
import java.awt.desktop.ScreenSleepListener
import java.awt.desktop.SystemEventListener
import java.awt.desktop.SystemSleepEvent
import java.awt.desktop.SystemSleepListener
import java.awt.desktop.UserSessionEvent
import java.awt.desktop.UserSessionListener
import kotlin.concurrent.thread

/** The part of [Desktop] that [watchAway] needs. */
internal interface AppEvents {
    fun isSupported(action: Desktop.Action): Boolean
    fun add(listener: SystemEventListener)

    companion object {
        /** Those of this computer, or null when Java has none here. */
        fun ofSystem(): AppEvents? {
            if (!Desktop.isDesktopSupported()) return null
            val desktop = Desktop.getDesktop()
            return object : AppEvents {
                override fun isSupported(action: Desktop.Action) = desktop.isSupported(action)
                override fun add(listener: SystemEventListener) = desktop.addAppEventListener(listener)
            }
        }
    }
}

/**
 * Calls [onAway] when the computer or its display is about to sleep, or when the user leaves the session, on macOS and
 * Windows and until the process ends. It is what [DbusSleepWatcher] is on Linux. **It has never run on either.**
 *
 * - On Windows, locking the session counts as leaving it.
 * - **On macOS, locking the screen doesn't**, as far as Java's source tells: only switching to another user does. So
 *   the sleep of the display counts too, which often comes with the lock or soon after. Java 25 tells of it only on
 *   macOS.
 * - AWT tells on the UI thread, some time after the system told it. The computer doesn't wait for that. [onAway] gets a
 *   thread of its own, as on Linux, so that the clipboard or the card never holds up the windows.
 */
internal fun watchAway(events: AppEvents, onAway: () -> Unit) {
    // Nothing in the events is needed. They can be null for the tests, as one can't be made without a display.
    fun leave() {
        val _ = thread(name = "away", isDaemon = true) { onAway() }
    }
    if (events.isSupported(Desktop.Action.APP_EVENT_SYSTEM_SLEEP)) {
        events.add(object : SystemSleepListener {
            override fun systemAboutToSleep(e: SystemSleepEvent?) = leave()
            override fun systemAwoke(e: SystemSleepEvent?) = Unit
        })
    } else LOG.info("Java doesn't tell when the computer sleeps")
    if (events.isSupported(Desktop.Action.APP_EVENT_SCREEN_SLEEP)) {
        events.add(object : ScreenSleepListener {
            override fun screenAboutToSleep(e: ScreenSleepEvent?) = leave()
            override fun screenAwoke(e: ScreenSleepEvent?) = Unit
        })
    } else LOG.info("Java doesn't tell when the display sleeps")
    if (events.isSupported(Desktop.Action.APP_EVENT_USER_SESSION)) {
        events.add(object : UserSessionListener {
            override fun userSessionDeactivated(e: UserSessionEvent?) = leave()
            override fun userSessionActivated(e: UserSessionEvent?) = Unit
        })
    } else LOG.info("Java doesn't tell when the user leaves the session")
}

private val LOG = LoggerFactory.getLogger("no.rosbach.pass.AwtAwayWatcher")
