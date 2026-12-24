package no.rosbach.pass.tray

import no.rosbach.pass.DesktopFixture.Companion.run
import no.rosbach.pass.DesktopFixture.Companion.until
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/**
 * waybar and mako with configs of their own in [directory], and `busctl` to click with, all on the bus of a session of
 * `scripts/ui-session.sh`. Never use it outside one.
 */
internal class TraySession(private val directory: Path) : AutoCloseable {
    private val processes = mutableListOf<Process>()

    init {
        check(System.getenv("PASSKMP_UI_SESSION") == "1") { "Only in a private session" }
    }

    val address: String = checkNotNull(System.getenv("DBUS_SESSION_BUS_ADDRESS"))

    private fun start(vararg command: String): Process {
        val builder = ProcessBuilder(*command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        // Nothing of the user who runs the test.
        builder.environment()["XDG_CONFIG_HOME"] = directory.createDirectories().toString()
        return builder.start().also { processes += it }
    }

    fun startWaybar(css: String = "window { background: #222; }"): Process {
        val config = directory.createDirectories().resolve("waybar.json")
        config.writeText("""{"position": "top", "height": 30, "modules-right": ["tray"], "tray": {"icon-size": 22}}""")
        val style = directory.resolve("waybar.css").apply { writeText(css) }
        val process = start("waybar", "-c", "$config", "-s", "$style")
        until("waybar is there") { hasOwner(WATCHER) }
        return process
    }

    fun startMako(): Process {
        val config = directory.createDirectories().resolve("mako").apply { writeText("default-timeout=0\n") }
        val process = start("mako", "-c", "$config")
        until("mako is there") { hasOwner(NOTIFICATIONS) }
        return process
    }

    fun stop(process: Process) {
        process.destroy()
        val _ = process.waitFor()
    }

    /** What mako shows, as `ID: title`. */
    val notifications: List<String>
        get() = Regex("^Notification (.*)$", RegexOption.MULTILINE).findAll(run("makoctl", "list"))
            .map { it.groupValues[1] }.toList()

    fun hasOwner(name: String): Boolean =
        "true" in busctl("call", BUS, "/org/freedesktop/DBus", BUS, "NameHasOwner", "s", name)

    /** The unique names of the connections that waybar has an icon for. */
    val items: List<String>
        get() = Regex("\"(:[^\"/]+)").findAll(
            busctl("get-property", WATCHER, "/StatusNotifierWatcher", WATCHER, "RegisteredStatusNotifierItems"),
        ).map { it.groupValues[1] }.toList()

    val item: String
        get() {
            until("the icon is registered") { items.isNotEmpty() }
            return items.single()
        }

    fun activate() = assertEquals("", busctl("call", item, "/StatusNotifierItem", ITEM, "Activate", "ii", "0", "0"))

    fun property(name: String): String = busctl("get-property", item, "/StatusNotifierItem", ITEM, name)

    /** The labels in the menu, with their IDs. */
    val menu: Map<String, Int>
        get() {
            val layout = busctl("call", "--", item, "/MenuBar", MENU, "GetLayout", "iias", "0", "-1", "0")
            return Regex("""\(ia\{sv\}av\) (\d+) \d+ "label" s "([^"]*)"""").findAll(layout)
                .associate { it.groupValues[2] to it.groupValues[1].toInt() }
        }

    fun event(id: Int, event: String = "clicked"): String =
        busctl("call", "--", item, "/MenuBar", MENU, "Event", "isvu", "$id", event, "s", "", "0")

    fun choose(label: String) = assertEquals("", event(menu.getValue(label)))

    override fun close() = processes.forEach { it.destroyForcibly().waitFor() }

    companion object {
        const val WATCHER = "org.kde.StatusNotifierWatcher"
        const val ITEM = "org.kde.StatusNotifierItem"
        const val MENU = "com.canonical.dbusmenu"
        const val NOTIFICATIONS = "org.freedesktop.Notifications"
        private const val BUS = "org.freedesktop.DBus"

        fun busctl(vararg arguments: String): String = run("busctl", "--user", "--timeout=3", *arguments).trim()
    }
}
