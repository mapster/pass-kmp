@file:Suppress("FunctionName") // They are called as in D-Bus.

package no.rosbach.pass.tray

import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

// The D-Bus interfaces that DbusTray uses and exports. dbus-java finds the types and names by reflection, so what is
// here can't be private, and the parameters of a signal are those of its constructor.

@DBusInterfaceName("org.kde.StatusNotifierWatcher")
internal interface WatcherInterface : DBusInterface {
    fun RegisterStatusNotifierItem(service: String)
}

@DBusInterfaceName("org.freedesktop.Notifications")
internal interface NotificationsInterface : DBusInterface {
    fun GetCapabilities(): List<String>
    fun Notify(
        app: String, replaces: UInt32, icon: String, summary: String, body: String, actions: List<String>,
        hints: Map<String, Variant<*>>, timeout: Int,
    ): UInt32
}

@DBusInterfaceName(ITEM_INTERFACE)
internal interface ItemInterface : DBusInterface {
    fun Activate(x: Int, y: Int)
    fun SecondaryActivate(x: Int, y: Int)
    fun ContextMenu(x: Int, y: Int)
    fun Scroll(delta: Int, orientation: String)

    class NewIcon(path: String) : DBusSignal(path)
    class NewAttentionIcon(path: String) : DBusSignal(path)
    class NewToolTip(path: String) : DBusSignal(path)
    class NewStatus(path: String, status: String) : DBusSignal(path, status)
}

@DBusInterfaceName(MENU_INTERFACE)
internal interface MenuInterface : DBusInterface {
    fun GetLayout(parentId: Int, depth: Int, names: List<String>): Two<UInt32, Layout>
    fun GetGroupProperties(ids: List<Int>, names: List<String>): List<ItemProperties>
    fun GetProperty(id: Int, name: String): Variant<*>
    fun Event(id: Int, eventId: String, data: Variant<*>, timestamp: UInt32)

    /** Returns the IDs that weren't found. */
    fun EventGroup(events: List<MenuEvent>): List<Int>
    fun AboutToShow(id: Int): Boolean
    fun AboutToShowGroup(ids: List<Int>): Two<List<Int>, List<Int>>

    class LayoutUpdated(path: String, revision: UInt32, parent: Int) : DBusSignal(path, revision, parent)
}

internal const val ITEM_INTERFACE = "org.kde.StatusNotifierItem"
internal const val MENU_INTERFACE = "com.canonical.dbusmenu"

internal class Pixmap(
    @field:Position(0) val width: Int,
    @field:Position(1) val height: Int,
    @field:Position(2) val data: ByteArray,
) : Struct()

/** [description] is markup. */
internal class ToolTip(
    @field:Position(0) val iconName: String,
    @field:Position(1) val icon: Array<Pixmap>,
    @field:Position(2) val title: String,
    @field:Position(3) val description: String,
) : Struct()

/** A menu item, whose [children] are more of these. */
internal class Layout(
    @field:Position(0) val id: Int,
    @field:Position(1) val properties: Map<String, Variant<*>>,
    @field:Position(2) val children: List<Variant<*>>,
) : Struct()

internal class ItemProperties(
    @field:Position(0) val id: Int,
    @field:Position(1) val properties: Map<String, Variant<*>>,
) : Struct()

internal class MenuEvent(
    @field:Position(0) val id: Int,
    @field:Position(1) val eventId: String,
    @field:Position(2) val data: Variant<*>,
    @field:Position(3) val timestamp: UInt32,
) : Struct()

/** For a call that returns two values. */
internal class Two<A, B>(@field:Position(0) val first: A, @field:Position(1) val second: B) : Tuple()

/** The properties of [interfaceName]. Nobody can change them from outside. */
internal abstract class ReadOnlyProperties(private val interfaceName: String) : Properties {
    /** As they are now. */
    protected abstract fun properties(): Map<String, Variant<*>>

    override fun GetAll(name: String): Map<String, Variant<*>> = if (name == interfaceName) properties() else emptyMap()

    /** Null becomes the error for a property that doesn't exist. */
    @Suppress("UNCHECKED_CAST")
    override fun <A : Any?> Get(name: String, property: String): A = GetAll(name)[property] as A

    override fun <A : Any?> Set(name: String, property: String, value: A) = Unit
}
