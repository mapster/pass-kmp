package no.rosbach.pass.tray

import no.rosbach.pass.DesktopFixture.Companion.until
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** The tray on its own, against waybar and mako on the bus of a private session. */
@Tag("sway")
@Timeout(40)
class DbusTrayTest {
    @TempDir
    lateinit var directory: Path

    private val session by lazy { TraySession(directory) }
    private val chosen = CopyOnWriteArrayList<TrayAction>()
    private val open = mutableListOf<AutoCloseable>()

    @BeforeEach
    fun checkSession() = assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")

    @AfterEach
    fun stop() {
        if (System.getenv("PASSKMP_UI_SESSION") != "1") return
        open.reversed().forEach { it.close() }
        session.close()
    }

    private fun startTray() = DbusTray(session.address) { chosen += it }.also { open += it }

    private fun status(pin: Boolean = false, attention: Boolean = false) = TrayStatus("a <b> & c", pin, attention)

    @Test
    fun `the icon is registered, and gone when the tray is closed`() {
        session.startWaybar()
        val tray = startTray()

        assertEquals("s \"passkmp\"", session.property("Id"))
        assertContains(session.property("IconPixmap"), "a(iiay) 2 22 22 1936 ")

        tray.close()
        until("the icon is gone") { session.items.isEmpty() }
    }

    @Test
    fun `it registers when waybar comes later, and again when that is restarted`() {
        startTray()
        Thread.sleep(500)
        val waybar = session.startWaybar()
        val item = session.item

        session.stop(waybar)
        until("waybar is gone") { !session.hasOwner(TraySession.WATCHER) }
        session.startWaybar()

        assertEquals(item, session.item)
    }

    @Test
    fun `a click and each menu item do their action`() {
        session.startWaybar()
        startTray().show(status(pin = true))
        session.activate()
        until("it was clicked") { chosen == listOf(TrayAction.QUICK) }
        chosen.clear()

        val labels = listOf("Open popup", "Open passkmp", "Sync now", "Forget PIN", "Quit")
        until("the PIN can be forgotten") { session.menu.keys.toList() == labels }
        for (label in labels) session.choose(label)

        until("all are done") { chosen.toSet() == TrayAction.entries.toSet() && chosen.size == 5 }
    }

    @Test
    fun `what isn't in the menu is ignored`() {
        session.startWaybar()
        val tray = startTray()
        tray.show(status(pin = true))
        until("the PIN can be forgotten") { "Forget PIN" in session.menu }
        val forget = session.menu.getValue("Forget PIN")
        tray.show(status(pin = false))
        until("it can't any more") { "Forget PIN" !in session.menu }

        for (id in listOf(forget, 0, -1, 99)) assertEquals("", session.event(id))
        assertEquals("", session.event(session.menu.getValue("Quit"), "hovered"))

        Thread.sleep(200)
        assertEquals(emptyList(), chosen)
    }

    @Test
    fun `the icon changes with attention`() {
        session.startWaybar()
        val tray = startTray()
        val before = session.property("IconPixmap")
        assertEquals("s \"Active\"", session.property("Status"))

        tray.show(status(attention = true))

        until("it needs attention") { session.property("Status") == "s \"NeedsAttention\"" }
        assertNotEquals(before, session.property("IconPixmap"))
        assertContains(session.property("ToolTip"), "a &lt;b&gt; &amp; c")
    }

    @Test
    fun `a notification takes the place of the last one of its kind`() {
        session.startMako()
        val tray = startTray()

        tray.notify(NoticeKind.KEY, "Key", "")
        tray.notify(NoticeKind.COPIED, "Copied personal/one", "Clears in 45 seconds")
        tray.notify(NoticeKind.COPIED, "Copied personal/a<b>&c", "Clears in 45 seconds")

        until("both are there") {
            session.notifications.toSet() == setOf("1: Key", "2: Copied personal/a<b>&c")
        }
    }

    @Test
    fun `after mako was restarted, its numbers are for others`() {
        val mako = session.startMako()
        val tray = startTray()
        tray.notify(NoticeKind.KEY, "Key", "")
        until("it is there") { session.notifications == listOf("1: Key") }
        session.stop(mako)
        until("mako is gone") { !session.hasOwner(TraySession.NOTIFICATIONS) }
        session.startMako()
        val _ = TraySession.busctl(
            "call", "--", TraySession.NOTIFICATIONS, "/org/freedesktop/Notifications", TraySession.NOTIFICATIONS,
            "Notify", "susssasa{sv}i", "other", "0", "", "Other", "", "0", "0", "-1",
        )

        tray.notify(NoticeKind.KEY, "Key again", "")

        until("both are there") { session.notifications.toSet() == setOf("1: Other", "2: Key again") }
    }

    /** A notification daemon that keeps the bodies it gets, and waits for [answer]. */
    private class FakeDaemon(private val capabilities: List<String>, private val answer: CountDownLatch) :
        NotificationsInterface {
        val bodies = CopyOnWriteArrayList<String>()
        override fun getObjectPath() = "/org/freedesktop/Notifications"
        override fun GetCapabilities(): List<String> = answer.await().let { capabilities }
        override fun Notify(
            app: String, replaces: UInt32, icon: String, summary: String, body: String, actions: List<String>,
            hints: Map<String, Variant<*>>, timeout: Int,
        ): UInt32 {
            answer.await()
            bodies += body
            return UInt32(1)
        }
    }

    private fun startDaemon(vararg capabilities: String, answer: CountDownLatch = CountDownLatch(0)): FakeDaemon {
        val bus: DBusConnection = DBusConnectionBuilder.forAddress(session.address).withShared(false).build()
        val daemon = FakeDaemon(capabilities.toList(), answer)
        bus.exportObject(daemon)
        bus.requestBusName(TraySession.NOTIFICATIONS)
        open += AutoCloseable { answer.countDown(); bus.close() }
        return daemon
    }

    @Test
    fun `what looks like markup in a name is shown as it is`() {
        val daemon = startDaemon("body", "body-markup")
        startTray().notify(NoticeKind.KEY, "Key", "a<b>&c")
        until("it is there") { daemon.bodies == listOf("a&lt;b&gt;&amp;c") }
    }

    @Test
    fun `a daemon without markup gets plain text`() {
        val daemon = startDaemon("body")
        startTray().notify(NoticeKind.KEY, "Key", "a<b>&c")
        until("it is there") { daemon.bodies == listOf("a<b>&c") }
    }

    @Test
    fun `a daemon that doesn't answer keeps nobody waiting for long`() {
        val _ = startDaemon("body", answer = CountDownLatch(1))
        session.startWaybar()
        val tray = startTray()
        val _ = session.item

        val asking = measureTime { repeat(3) { tray.notify(NoticeKind.KEY, "Key", "") } }
        Thread.sleep(100)
        session.activate()
        val closing = measureTime { tray.close() }

        assertTrue(asking < 0.1.seconds, "$asking")
        assertEquals(listOf(TrayAction.QUICK), chosen)
        assertTrue(closing < 1.5.seconds, "$closing")
        until("the icon is gone") { session.items.isEmpty() }
    }
}
