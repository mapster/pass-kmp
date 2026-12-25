@file:Suppress("FunctionName") // They are called as in D-Bus.

package no.rosbach.pass

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.matchrules.DBusMatchRuleBuilder
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.slf4j.LoggerFactory

/**
 * Calls [onAway] when the computer is about to sleep, or when the session is told to lock, on a thread of its own. It
 * listens to logind on the system bus at [address]. Without that, or without logind, it does nothing.
 *
 * - `loginctl lock-session` locks the session, and so do the lock keys of most desktops. **`swaylock` on its own tells
 *   nobody**, so under Sway it takes an idle manager that calls `loginctl`, or that the computer sleeps.
 * - The computer doesn't wait for [onAway]. What is quick is done in time, and the rest when it wakes up.
 * - The session is [sessionId], from `XDG_SESSION_ID`, or else the one that logind finds for this process.
 * - macOS and Windows have [watchAway] instead.
 */
internal class DbusSleepWatcher(address: String, private val sessionId: String?, private val onAway: () -> Unit) :
    AutoCloseable {
    private val bus = BusConnection(SYSTEM_BUS, address, ::start)

    init {
        bus.open()
    }

    private fun start(bus: DBusConnection) {
        val dbus = bus.getRemoteObject(BUS, "/org/freedesktop/DBus", DBus::class.java)
        val signals = SleepSignals({ orNull { dbus.GetNameOwner(LOGIND) } }, onAway)
        signals.lookUp()
        // The rules can't have the sender, as dbus-java compares that with the unique name of whoever sent it.
        val sleep = DBusMatchRuleBuilder.create().withType(LogindManager.PrepareForSleep::class.java).build()
        val _ = bus.addSigHandler<LogindManager.PrepareForSleep>(sleep) { signals.onSleep(it.source, it.begins) }
        val session = findSession(bus)
            ?: return LOG.info("logind has no session for this process, so locking isn't noticed")
        val lock =
            DBusMatchRuleBuilder.create().withType(LogindSession.Lock::class.java).withPath(session).build()
        val _ = bus.addSigHandler<LogindSession.Lock>(lock) { signals.onLock(it.source) }
    }

    private fun findSession(bus: DBusConnection): String? {
        val manager = bus.getRemoteObject(LOGIND, "/org/freedesktop/login1", LogindManager::class.java)
        val byId = sessionId?.let { id -> orNull { manager.GetSession(id) } }
        return (byId ?: orNull { manager.GetSessionByPID(UInt32(ProcessHandle.current().pid())) })?.path
    }

    private inline fun <T> orNull(call: () -> T): T? = try {
        call()
    } catch (_: DBusExecutionException) {
        null
    }

    override fun close() = bus.close()

    private companion object {
        val LOG = LoggerFactory.getLogger(DbusSleepWatcher::class.java)
        const val BUS = "org.freedesktop.DBus"
        const val LOGIND = "org.freedesktop.login1"
    }
}

/**
 * Decides which signals count. Any program on the bus can send one that looks right, so only those from logind do. The
 * bus itself fills in who sent a signal, and never gives a name twice.
 *
 * logind's unique name comes from [findLogind], or null when that fails. Then a signal counts, whoever sent it:
 * forgetting the PIN once too often is harmless, and keeping it isn't.
 */
internal class SleepSignals(private val findLogind: () -> String?, private val onAway: () -> Unit) {
    @Volatile
    private var logind: String? = null

    /** Finds logind before there is a signal, so that the first one doesn't have to wait for the bus. */
    fun lookUp() {
        logind = findLogind()
    }

    /** [begins] is false when the computer has woken up. */
    fun onSleep(sender: String?, begins: Boolean) {
        if (begins && isLogind(sender)) onAway()
    }

    fun onLock(sender: String?) {
        if (isLogind(sender)) onAway()
    }

    private fun isLogind(sender: String?): Boolean {
        if (sender != null && sender == logind) return true
        // Asked again for another one, as logind may have been restarted.
        val found = findLogind() ?: return true
        logind = found
        return sender == found
    }
}

@DBusInterfaceName("org.freedesktop.login1.Manager")
internal interface LogindManager : DBusInterface {
    fun GetSession(id: String): DBusPath
    fun GetSessionByPID(pid: UInt32): DBusPath

    class PrepareForSleep(path: String, val begins: Boolean) : DBusSignal(path, begins)
}

@DBusInterfaceName("org.freedesktop.login1.Session")
internal interface LogindSession : DBusInterface {
    class Lock(path: String) : DBusSignal(path)
}
