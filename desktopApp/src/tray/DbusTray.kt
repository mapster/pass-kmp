@file:Suppress("FunctionName") // They are called as in D-Bus.

package no.rosbach.pass.tray

import no.rosbach.pass.BusConnection
import no.rosbach.pass.SESSION_BUS
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.matchrules.DBusMatchRuleBuilder
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * The tray of Linux desktops, on the session bus at [address]: a StatusNotifierItem with a menu, which waybar and KDE
 * show, and the notifications of freedesktop.org. When a bar comes later or is restarted, the icon goes there.
 *
 * Every program of the user can call what is exported here. All that one gets is the [TrayStatus] and the menu, and all
 * that it can do is a [TrayAction].
 */
internal class DbusTray(address: String, private val onAction: (TrayAction) -> Unit) : AppTray {
    @Volatile
    private var status = TrayStatus("", pinCached = false, attention = false)

    /** Changes with the menu, see [Menu.GetLayout]. */
    @Volatile
    private var revision = 1

    private val icons = ConcurrentHashMap<TrayStatus, Array<Pixmap>>()

    // Only used on the thread of the connection.

    /** The one that has registered the icon. */
    private var watcher: String? = null

    /** The daemon that showed [shown], where a number stands for a notification. Another counts from 1 again. */
    private var daemon: String? = null
    private val shown = mutableMapOf<NoticeKind, UInt32>()

    /** The last one here, since it starts at once. */
    private val bus = BusConnection(SESSION_BUS, address, ::start)

    private fun start(bus: DBusConnection) {
        bus.exportObject(Item())
        bus.exportObject(Menu())
        val rule = DBusMatchRuleBuilder.create().withType(DBus.NameOwnerChanged::class.java).withSender(BUS)
            .withArg0123(0, WATCHER).build()
        val _ = bus.addSigHandler<DBus.NameOwnerChanged>(rule) { this.bus.use(::register) }
        register(bus)
    }

    private fun register(bus: DBusConnection) {
        val found = bus.ownerOf(WATCHER)
        if (found == watcher) return
        watcher = found
        if (found == null) return
        bus.getRemoteObject(found, "/StatusNotifierWatcher", WatcherInterface::class.java)
            .RegisterStatusNotifierItem(bus.uniqueName)
    }

    /** Null when nobody has the [name]. Starts no program that could. */
    private fun DBusConnection.ownerOf(name: String): String? {
        val dbus = getRemoteObject(BUS, "/org/freedesktop/DBus", DBus::class.java)
        return if (dbus.NameHasOwner(name)) dbus.GetNameOwner(name) else null
    }

    override fun show(status: TrayStatus) = bus.use { bus ->
        val before = this.status
        if (status == before) return@use
        this.status = status
        if (status.icon != before.icon) {
            bus.sendMessage(ItemInterface.NewIcon(ITEM_PATH))
            bus.sendMessage(ItemInterface.NewAttentionIcon(ITEM_PATH))
        }
        if (status.attention != before.attention) bus.sendMessage(ItemInterface.NewStatus(ITEM_PATH, status.name))
        if (status.tooltip != before.tooltip) bus.sendMessage(ItemInterface.NewToolTip(ITEM_PATH))
        if (status.actions != before.actions) {
            revision++
            bus.sendMessage(MenuInterface.LayoutUpdated(MENU_PATH, UInt32(revision.toLong()), ROOT))
        }
    }

    /** The first one may start a daemon. */
    override fun notify(kind: NoticeKind, title: String, body: String) = bus.use { bus ->
        val notifications =
            bus.getRemoteObject(NOTIFICATIONS, "/org/freedesktop/Notifications", NotificationsInterface::class.java)
        val takesMarkup = "body-markup" in notifications.GetCapabilities()
        val now = bus.ownerOf(NOTIFICATIONS)
        if (now != daemon) shown.clear()
        daemon = now
        shown[kind] = notifications.Notify(
            "passkmp", shown[kind] ?: UInt32(0), "", title, if (takesMarkup) body.escaped() else body,
            emptyList(), emptyMap(), if (kind == NoticeKind.COPIED) COPIED_MILLIS else AS_THE_DAEMON_LIKES,
        )
    }

    override fun close() = bus.close()

    private val TrayStatus.name: String get() = if (attention) "NeedsAttention" else "Active"

    /** Only what the icon depends on. */
    private val TrayStatus.icon: TrayStatus get() = copy(tooltip = "")

    private val TrayStatus.pixmaps: Array<Pixmap>
        get() = icons.computeIfAbsent(icon) { key ->
            arrayOf(TrayIcons.draw(22, key).toPixmap(), TrayIcons.draw(44, key).toPixmap())
        }

    private inner class Item : ItemInterface, ReadOnlyProperties(ITEM_INTERFACE) {
        override fun getObjectPath() = ITEM_PATH
        override fun Activate(x: Int, y: Int) = onAction(TrayAction.QUICK)
        override fun SecondaryActivate(x: Int, y: Int) = Unit
        override fun ContextMenu(x: Int, y: Int) = Unit
        override fun Scroll(delta: Int, orientation: String) = Unit

        override fun properties(): Map<String, Variant<*>> {
            val status = status
            val icon = Variant(status.pixmaps, "a(iiay)")
            return mapOf(
                "Category" to Variant("ApplicationStatus"),
                "Id" to Variant("passkmp"),
                "Title" to Variant(TITLE),
                "Status" to Variant(status.name),
                "WindowId" to Variant(0),
                "IconName" to Variant(""),
                "IconPixmap" to icon,
                "AttentionIconName" to Variant(""),
                "AttentionIconPixmap" to icon,
                "OverlayIconName" to Variant(""),
                // The last part is markup.
                "ToolTip" to Variant(ToolTip("", emptyArray(), TITLE, status.tooltip.escaped()), "(sa(iiay)ss)"),
                "ItemIsMenu" to Variant(false),
                "Menu" to Variant(DBusPath(MENU_PATH)),
            )
        }
    }

    private inner class Menu : MenuInterface, ReadOnlyProperties(MENU_INTERFACE) {
        override fun getObjectPath() = MENU_PATH

        private fun properties(id: Int): Map<String, Variant<*>>? =
            if (id == ROOT) mapOf("children-display" to Variant("submenu"))
            else action(id)?.let { mapOf("label" to Variant(it.label)) }

        private fun properties(id: Int, names: List<String>): Map<String, Variant<*>>? =
            properties(id)?.filterKeys { names.isEmpty() || it in names }

        /** Null for one that isn't in the menu now. */
        private fun action(id: Int): TrayAction? = status.actions.find { it.id == id }

        override fun GetLayout(parentId: Int, depth: Int, names: List<String>): Two<UInt32, Layout> {
            val now = UInt32(revision.toLong())
            val properties = properties(parentId, names) ?: throw DBusExecutionException("There is no such item")
            val children = if (parentId != ROOT || depth == 0) emptyList() else status.actions.map {
                Variant(Layout(it.id, properties(it.id, names).orEmpty(), emptyList()), "(ia{sv}av)")
            }
            return Two(now, Layout(parentId, properties, children))
        }

        override fun GetGroupProperties(ids: List<Int>, names: List<String>): List<ItemProperties> =
            ids.ifEmpty { listOf(ROOT) + status.actions.map { it.id } }
                .mapNotNull { id -> properties(id, names)?.let { ItemProperties(id, it) } }

        override fun GetProperty(id: Int, name: String): Variant<*> =
            properties(id)?.get(name) ?: throw DBusExecutionException("There is no such property")

        override fun Event(id: Int, eventId: String, data: Variant<*>, timestamp: UInt32) {
            if (eventId == "clicked") action(id)?.let(onAction)
        }

        override fun EventGroup(events: List<MenuEvent>): List<Int> {
            val [known, unknown] = events.partition { it.id == ROOT || action(it.id) != null }
            for (event in known) Event(event.id, event.eventId, event.data, event.timestamp)
            return unknown.map { it.id }
        }

        override fun AboutToShow(id: Int) = false
        override fun AboutToShowGroup(ids: List<Int>): Two<List<Int>, List<Int>> =
            Two(emptyList(), emptyList())

        override fun properties(): Map<String, Variant<*>> = mapOf(
            "Version" to Variant(UInt32(3)),
            "TextDirection" to Variant("ltr"),
            "Status" to Variant("normal"),
            "IconThemePath" to Variant(emptyArray<String>()),
        )
    }

    private companion object {
        const val BUS = "org.freedesktop.DBus"
        const val WATCHER = "org.kde.StatusNotifierWatcher"
        const val NOTIFICATIONS = "org.freedesktop.Notifications"
        const val ITEM_PATH = "/StatusNotifierItem"
        const val MENU_PATH = "/MenuBar"
        const val TITLE = "pass"

        /** The menu itself, whose items are the actions. */
        const val ROOT = 0
        val TrayAction.id: Int get() = ordinal + 1

        /** mako would keep it until it is clicked. */
        const val COPIED_MILLIS = 5000
        const val AS_THE_DAEMON_LIKES = -1

        fun String.escaped(): String = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}

/** The pixels as D-Bus wants them: ARGB, big-endian. */
internal fun BufferedImage.toPixmap(): Pixmap {
    val bytes = ByteBuffer.allocate(width * height * Int.SIZE_BYTES)
    for (pixel in getRGB(0, 0, width, height, null, 0, width)) bytes.putInt(pixel)
    return Pixmap(width, height, bytes.array())
}
