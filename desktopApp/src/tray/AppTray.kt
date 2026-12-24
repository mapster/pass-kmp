package no.rosbach.pass.tray

import no.rosbach.pass.Os
import no.rosbach.pass.SESSION_BUS
import no.rosbach.pass.sessionBusAddress
import org.slf4j.LoggerFactory

/** What the tray shows. [attention] is for an expired key, a conflict or a sync that needs the user. */
data class TrayStatus(val tooltip: String, val pinCached: Boolean, val attention: Boolean)

/** What the user can do in the tray, in the order of the menu. */
enum class TrayAction(val label: String) {
    /** Also for a click on the icon. */
    QUICK("Open popup"),
    OPEN("Open passkmp"),
    SYNC("Sync now"),

    /** Only in the menu while the PIN is remembered. */
    FORGET_PIN("Forget PIN"),
    QUIT("Quit"),
}

/** The menu for this status. */
internal val TrayStatus.actions: List<TrayAction>
    get() = TrayAction.entries.filter { it != TrayAction.FORGET_PIN || pinCached }

/** What a notification is about. A new one takes the place of the last one of its kind. */
enum class NoticeKind { COPIED, KEY, SYNC }

/** A notification, in plain text that can be shown as it is. One that [isBrief] goes away by itself. */
data class Notice(val kind: NoticeKind, val title: String, val body: String, val isBrief: Boolean = false)

/**
 * The tray icon and notifications. Everything here is best effort: the app works the same without them. All functions
 * return at once, but for [close], which can take a second.
 */
interface AppTray : AutoCloseable {
    fun show(status: TrayStatus)

    fun notify(notice: Notice)
}

/**
 * The tray of this system, or null when it has none. What the user chooses there goes to [onAction], on any thread,
 * which must return at once.
 */
internal fun createTray(os: Os, env: (String) -> String?, onAction: (TrayAction) -> Unit): AppTray? {
    if (os != Os.LINUX) return AwtTray.create(onAction)
    val address = sessionBusAddress(env)
    if (address == null) LOG.info("There is no {}, so there is no tray icon", SESSION_BUS)
    return address?.let { DbusTray(it, onAction = onAction) }
}

private val LOG = LoggerFactory.getLogger(AppTray::class.java)
