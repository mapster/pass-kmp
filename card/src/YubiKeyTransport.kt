package no.rosbach.pass.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import java.io.IOException

/** What the Android libraries do for a [YubiKeyTransport]. All of it can fail with an [IOException]. */
internal interface YubiKeyLink {
    /** Sends [command] and returns the whole answer, with the status at its end. */
    fun exchange(command: ByteArray): ByteArray

    fun close()

    /** Makes the key forget the PIN, after [close], where that is needed and can be done. */
    fun reset()
}

/**
 * A YubiKey at a phone. Without Android in it, for the tests.
 *
 * Each command is sent once, byte by byte as it is, and nothing here or in yubikit sends one again: it may have a PIN
 * in it. Chained commands and answers with `61xx` are left to `OpenPgpCard`.
 */
internal class YubiKeyTransport(private val link: YubiKeyLink) : CardTransport {
    private var isClosed = false
    private var isResetWanted = false

    override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
        val answer = unlessGone { link.exchange(apdu) }
        if (answer == null || answer.size < STATUS_SIZE) return CardUnavailable(CardUnavailableReason.REMOVED).err()
        val end = answer.size - STATUS_SIZE
        val sw = ((answer[end].toInt() and 0xFF) shl 8) or (answer[end + 1].toInt() and 0xFF)
        // It may hold a session key.
        return ResponseApdu(answer.copyOf(end), sw).ok().also { answer.fill(0) }
    }

    /**
     * Over USB, [close] then makes the key start anew. If that fails while the key stays plugged in, nobody is told:
     * the app takes the key for locked, but it may know the PIN until it is pulled out.
     *
     * Over NFC this does nothing, as the key forgets the PIN when it leaves the phone, which gives it its power. A key
     * that lies there after [close] may still know the PIN: closing doesn't take the power away, as Android only
     * connects to the key anew. While our screen is in front, only this app can talk to it.
     *
     * When our screen goes, `KeyListener` has Android ignore the key, and then leaves the reader mode. No other app is
     * told of the key until it has been away. Android then lets go of the key and only looks now and then whether it is
     * there, which likely takes its power away, but Android doesn't promise that. So only taking the key away is sure
     * to make it forget the PIN.
     */
    override fun resetOnClose() {
        isResetWanted = true
    }

    /** Only the first call does anything. */
    override fun close() {
        if (isClosed) return
        isClosed = true
        // If it is gone, there is nothing left to release, or to reset.
        val _ = unlessGone { link.close() }
        if (isResetWanted) {
            val _ = unlessGone { link.reset() }
        }
    }

    private companion object {
        const val STATUS_SIZE = 2
    }
}

/** Null when [block] fails since the key is gone. */
internal inline fun <T : Any> unlessGone(block: () -> T): T? = try {
    block()
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    // What Android throws for an NFC tag once it has seen another one, or the same one again.
    null
}
