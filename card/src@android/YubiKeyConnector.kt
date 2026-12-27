package no.rosbach.pass.card

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.nfc.Tag
import android.nfc.tech.IsoDep
import com.yubico.yubikit.android.transport.nfc.NfcYubiKeyDevice
import com.yubico.yubikit.android.transport.usb.UsbYubiKeyDevice
import com.yubico.yubikit.android.transport.usb.connection.SmartCardConnectionHandler
import com.yubico.yubikit.android.transport.usb.connection.UsbSmartCardConnection
import com.yubico.yubikit.core.smartcard.SmartCardConnection
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardTransport
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** How long a command may take over NFC. A key can wait for a touch, and decrypting takes a while itself. */
private const val NFC_TIMEOUT_MILLIS = 30_000

/** What yubikit asks for, and only uses for calls that aren't used here. It never starts a thread. */
private val unused: ExecutorService by lazy { Executors.newSingleThreadExecutor() }

/** Connects to the key that Android has found as [tag]. Not on the main thread. */
fun connectNfc(tag: Tag): Outcome<CardTransport, CardUnavailable> {
    if (IsoDep.get(tag) == null) return unavailable(CardUnavailableReason.NOT_OPENPGP)
    val connection = try {
        unlessGone {
            NfcYubiKeyDevice(tag, NFC_TIMEOUT_MILLIS, unused).openConnection(SmartCardConnection::class.java)
        }
    } catch (_: UnsupportedOperationException) {
        // This phone can't talk to that kind of tag.
        return unavailable(CardUnavailableReason.NOT_OPENPGP)
    } ?: return unavailable(CardUnavailableReason.REMOVED)
    val transport = YubiKeyTransport(NfcLink(connection))
    val takesLongCommands = unlessGone { connection.isExtendedLengthApduSupported }
    if (takesLongCommands == true) return transport.ok()
    transport.close()
    return unavailable(
        if (takesLongCommands == null) CardUnavailableReason.REMOVED else CardUnavailableReason.SHORT_COMMANDS_ONLY,
    )
}

/** Whether [device] is from Yubico. It may still have nothing for smart cards. */
fun isYubiKey(device: UsbDevice): Boolean = device.vendorId == UsbYubiKeyDevice.YUBICO_VENDOR_ID

/** Connects to [device], which turns its power on anew. The user must have allowed that. Not on the main thread. */
fun connectUsb(manager: UsbManager, device: UsbDevice): Outcome<CardTransport, CardUnavailable> =
    openUsb(manager, device).map { connection -> YubiKeyTransport(UsbLink(connection, manager, device)) }

/**
 * Without yubikit's `UsbYubiKeyDevice`, which fails with a `NullPointerException` when Android can't open the device, as
 * when it was just pulled out.
 */
private fun openUsb(manager: UsbManager, device: UsbDevice): Outcome<UsbSmartCardConnection, CardUnavailable> {
    val handler = SmartCardConnectionHandler()
    if (!handler.isAvailable(device)) return unavailable(CardUnavailableReason.NOT_OPENPGP)
    if (!manager.hasPermission(device)) return unavailable(CardUnavailableReason.NO_CARD)
    val usb = manager.openDevice(device) ?: return unavailable(CardUnavailableReason.REMOVED)
    val connection = try {
        unlessGone { handler.createConnection(device, usb) }
    } catch (_: IllegalStateException) {
        usb.close()
        // Its interface for smart cards isn't a whole one.
        return unavailable(CardUnavailableReason.NOT_OPENPGP)
    }
    if (connection != null) return connection.ok()
    usb.close()
    return unavailable(CardUnavailableReason.REMOVED)
}

private fun unavailable(reason: CardUnavailableReason) = CardUnavailable(reason).err()

private class NfcLink(private val connection: SmartCardConnection) : YubiKeyLink {
    override fun exchange(command: ByteArray): ByteArray = connection.sendAndReceive(command)
    override fun close() = connection.close()

    /** See [YubiKeyTransport.resetOnClose]. */
    override fun reset() {}
}

private class UsbLink(
    private val connection: UsbSmartCardConnection,
    private val manager: UsbManager,
    private val device: UsbDevice,
) : YubiKeyLink {
    override fun exchange(command: ByteArray): ByteArray = connection.sendAndReceive(command)
    override fun close() = connection.close()

    /** Connecting turns the power on anew. When that fails, nobody is told, and the key may still know the PIN. */
    override fun reset() {
        val again = openUsb(manager, device)
        if (again is Outcome.Ok) again.value.close()
    }
}
