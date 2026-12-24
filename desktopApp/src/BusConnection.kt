package no.rosbach.pass

import org.freedesktop.dbus.connections.IDisconnectCallback
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.messages.MethodCall
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A connection of its own to the D-Bus bus at [address], which the log calls [name]. [open] makes it in the background,
 * and then [onConnected] is called with it.
 *
 * Everything that waits for the bus or for another program runs on threads here, which nothing else waits for. So a bus
 * that is missing or never answers costs only what it is for. There is no second attempt: when the session bus is gone,
 * so is the session.
 */
internal class BusConnection(
    private val name: String,
    private val address: String,
    private val onConnected: (DBusConnection) -> Unit,
) : AutoCloseable {
    private val worker = oneThread()

    /** For [usePatiently]. */
    private val patient = oneThread()

    private fun oneThread() = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue(),
        { thread(start = false, isDaemon = true, name = name, block = it::run) },
        // After it was closed.
        ThreadPoolExecutor.DiscardPolicy(),
    )

    @Volatile
    private var isClosed = false

    /** Only for [worker]. */
    private var bus: DBusConnection? = null

    /** Call it once, before anything else. Returns at once. */
    fun open() = worker.execute { attempt("connect", ::connect) }

    private fun connect() {
        MethodCall.setDefaultTimeout(ANSWER_TIME.inWholeMilliseconds)
        val connected = DBusConnectionBuilder.forAddress(address).withShared(false)
            // Or each object that is called would be kept.
            .withImportWeakReferences(true)
            // It would otherwise try again for 10 seconds.
            .transportConfig().withTimeout(0).back()
            .withDisconnectCallback(object : IDisconnectCallback {
                override fun disconnectOnError(e: IOException) = LOG.info("The {} is gone", name)
            })
            .build()
        bus = connected
        if (!isClosed) onConnected(connected)
    }

    /** Runs [block] after everything that was asked for before, if there is a connection. Returns at once. */
    fun use(block: (DBusConnection) -> Unit) = worker.execute { bus?.let { useNow(it, block) } }

    /** As [use], after a [pause]. */
    fun useLater(pause: Duration, block: (DBusConnection) -> Unit) =
        CompletableFuture.delayedExecutor(pause.inWholeMilliseconds, TimeUnit.MILLISECONDS).execute { use(block) }

    /** As [use], for a program that may take its time. Only others of these wait for it, on a thread of their own. */
    fun usePatiently(block: (DBusConnection) -> Unit) = use { bus -> patient.execute { useNow(bus, block) } }

    private fun useNow(bus: DBusConnection, block: (DBusConnection) -> Unit) {
        if (bus.isConnected && !isClosed) attempt("use") { block(bus) }
    }

    /**
     * dbus-java throws all kinds of exceptions, many of them its own runtime exceptions, for a bus that can't be
     * reached, an address that it can't read, and a program that answers with an error or not at all.
     */
    private inline fun attempt(what: String, block: () -> Unit) = try {
        block()
    } catch (e: Exception) {
        // The message may have an entry's name in it, as part of a call.
        val cause = generateSequence<Throwable>(e) { it.cause }.last()
        LOG.info("Could not {} the {}: {}", what, name, cause.javaClass.name)
    }

    /** Drops what hasn't begun, and disconnects. When that takes more than a second, it goes on in the background. */
    override fun close() {
        isClosed = true
        worker.execute { attempt("close") { bus?.disconnect() } }
        worker.shutdown()
        patient.shutdown()
        val _ = worker.awaitTermination(1, TimeUnit.SECONDS)
    }

    private companion object {
        val LOG = LoggerFactory.getLogger(BusConnection::class.java)

        /** How long to wait for the answer to a call. It is for all of dbus-java. */
        val ANSWER_TIME = 3.seconds
    }
}

internal const val SESSION_BUS = "session bus"
internal const val SYSTEM_BUS = "system bus"

/**
 * From `DBUS_SESSION_BUS_ADDRESS`, or else the socket that systemd makes in `XDG_RUNTIME_DIR`. Null when there is
 * neither. dbus-java itself would also look in `~/.dbus`, where it can find the bus of another session.
 */
internal fun sessionBusAddress(env: (String) -> String?): String? {
    env("DBUS_SESSION_BUS_ADDRESS")?.ifEmpty { null }?.let { return it }
    val runtime = env("XDG_RUNTIME_DIR")?.ifEmpty { null } ?: return null
    return Path.of(runtime, "bus").takeIf { Files.exists(it) }?.let { "unix:path=$it" }
}

internal fun systemBusAddress(env: (String) -> String?): String =
    env("DBUS_SYSTEM_BUS_ADDRESS")?.ifEmpty { null } ?: "unix:path=/run/dbus/system_bus_socket"
