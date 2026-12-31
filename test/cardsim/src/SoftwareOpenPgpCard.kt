package no.rosbach.pass.cardsim

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import org.bouncycastle.crypto.DataLengthException
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.encodings.PKCS1Encoding
import org.bouncycastle.crypto.engines.RSAEngine
import org.bouncycastle.crypto.params.RSAKeyParameters
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyConverter
import java.math.BigInteger

/**
 * A software OpenPGP card holding [key], for tests. It answers `SELECT`, `GET DATA 006E` and `00F9`, `VERIFY 82`,
 * `PSO:DECIPHER`, `INTERNAL AUTHENTICATE` and reading the public authentication key (RSA only). PIN verification lasts
 * until a wrong PIN, `VERIFY 82` with P1 = `FF`, [close] or removal. A real card may stay verified after [close].
 *
 * A wrong PIN is answered with `6982`, as a YubiKey does, or with `63Cx` if [wrongPinReportsRetries]. [kdfDo] is the
 * content of the KDF data object (`F9`), which is absent when null. PINs are compared unhashed whatever it says.
 *
 * With [forgetsPin] off it ignores P1 = `FF`, as a YubiKey with firmware before 5.6 may. Then only a reset helps.
 *
 * A PIN under 6 bytes is answered with `6A80` and costs no attempt, as on a YubiKey (seen on the test YubiKey on
 * 2026-12-25, as it isn't documented).
 */
class SoftwareOpenPgpCard(
    val key: TestKey,
    pin: String = "123456",
    var userPinRetriesLeft: Int = 3,
    val serial: String = "0000ABCD",
    private val wrongPinReportsRetries: Boolean = false,
    private val kdfDo: ByteArray? = null,
    private val forgetsPin: Boolean = true,
) : CardTransport {
    private val pinBytes = pin.encodeToByteArray()
    private val serialBytes = serial.hexToByteArray().also { require(it.size == 4) { "The serial must be 8 hex digits" } }
    private val encryptionKey: PGPPublicKey = key.publicRing.getPublicKey(key.encryptionKeyId)
    private val privateKey: RSAKeyParameters = rsaPrivateKey(key.encryptionKeyId)
    private val authenticationPrivateKey: RSAKeyParameters? = key.authenticationKey?.let { rsaPrivateKey(it.keyID) }

    private val log = mutableListOf<ByteArray>()
    private var pinVerified = false

    /** Copies of every APDU sent, including PINs, and including those sent while [removed]. */
    val transmitted: List<ByteArray> get() = log.toList()

    /** When true, [transmit] returns [CardUnavailable] with `REMOVED`. */
    var removed: Boolean = false
        set(value) {
            field = value
            if (value) pinVerified = false
        }

    /** Set by [close] and cleared when [SimCardConnector] opens the card again. */
    var closed: Boolean = false

    override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
        check(!closed) { "The transport is closed" }
        log += apdu.copyOf()
        if (removed) return CardUnavailable(CardUnavailableReason.REMOVED).err()
        return respond(apdu).ok()
    }

    /** How many times it was reset, by a [close] after [resetOnClose]. */
    var resets = 0
        private set
    private var isResetWanted = false

    override fun resetOnClose() {
        isResetWanted = true
    }

    override fun close() {
        if (isResetWanted) resets++
        isResetWanted = false
        closed = true
        pinVerified = false
    }

    private fun respond(apdu: ByteArray): ResponseApdu {
        if (apdu.size < 4) return status(SW_WRONG_LENGTH)
        val data = commandData(apdu) ?: return status(SW_WRONG_LENGTH)
        return when (apdu.copyOf(4).toHexString()) {
            "00a40400" -> status(if (data.contentEquals(OPENPGP_AID)) SW_OK else SW_FILE_NOT_FOUND)
            "00ca006e" -> ResponseApdu(applicationRelatedData(), SW_OK)
            "00ca00f9" -> kdfDo?.let { ResponseApdu(it.copyOf(), SW_OK) } ?: status(SW_REFERENCED_DATA_NOT_FOUND)
            "00200082" -> if (data.isEmpty()) pinStatus() else verify(data)
            "0020ff82" -> forgetPin(data)
            "002a8086" -> decipher(data)
            // Only P1 = 81, which reads the key. 80 would generate a new one, and no test should send it.
            "00478100" -> readPublicKey(data)
            "00880000" -> internalAuthenticate(data)
            else -> status(SW_INSTRUCTION_NOT_SUPPORTED)
        }
    }

    private fun verify(pin: ByteArray): ResponseApdu {
        if (userPinRetriesLeft == 0) return status(SW_PIN_BLOCKED)
        if (pin.size < MIN_PIN_BYTES) return status(SW_WRONG_DATA)
        pinVerified = pin.contentEquals(pinBytes)
        userPinRetriesLeft = if (pinVerified) MAX_PIN_RETRIES else userPinRetriesLeft - 1
        return when {
            pinVerified -> status(SW_OK)
            wrongPinReportsRetries -> status(SW_WRONG_PIN_PREFIX or userPinRetriesLeft)
            else -> status(SW_SECURITY_STATUS_NOT_SATISFIED)
        }
    }

    /** VERIFY without data, which only asks. */
    private fun pinStatus() = status(if (pinVerified) SW_OK else SW_WRONG_PIN_PREFIX or userPinRetriesLeft)

    /** VERIFY with P1 = `FF`, which takes no [data] and leaves the retries as they are. */
    private fun forgetPin(data: ByteArray): ResponseApdu {
        if (data.isNotEmpty()) return status(SW_WRONG_LENGTH)
        if (!forgetsPin) return pinStatus()
        pinVerified = false
        return status(SW_OK)
    }

    /** [data] is `00 || ciphertext`, with the ciphertext as long as the modulus. */
    private fun decipher(data: ByteArray): ResponseApdu {
        if (!pinVerified) return status(SW_SECURITY_STATUS_NOT_SATISFIED)
        val modulusBytes = (privateKey.modulus.bitLength() + 7) / 8
        if (data.size != modulusBytes + 1 || data[0] != 0.toByte()) return status(SW_WRONG_DATA)

        val engine = PKCS1Encoding(RSAEngine())
        engine.init(false, privateKey)
        return try {
            ResponseApdu(engine.processBlock(data, 1, modulusBytes), SW_OK)
        } catch (_: InvalidCipherTextException) {
            status(SW_WRONG_DATA)
        } catch (_: DataLengthException) {
            // The ciphertext is not smaller than the modulus.
            status(SW_WRONG_DATA)
        }
    }

    /** [crt] selects the key. Only the authentication key (`A4`) can be read. */
    private fun readPublicKey(crt: ByteArray): ResponseApdu {
        if (!crt.contentEquals(AUTHENTICATION_KEY_CRT)) return status(SW_WRONG_DATA)
        val public = key.authenticationKey?.let { BcPGPKeyConverter().getPublicKey(it) as RSAKeyParameters }
            ?: return status(SW_REFERENCED_DATA_NOT_FOUND)
        val parts = tlv(0x81, public.modulus.toUnsignedByteArray()) + tlv(0x82, public.exponent.toUnsignedByteArray())
        return ResponseApdu(tlv(0x7F49, parts), SW_OK)
    }

    /** Signs [data] as given, normally a `DigestInfo`, with PKCS#1 v1.5 type 1 padding. */
    private fun internalAuthenticate(data: ByteArray): ResponseApdu {
        val signingKey = authenticationPrivateKey ?: return status(SW_REFERENCED_DATA_NOT_FOUND)
        if (!pinVerified) return status(SW_SECURITY_STATUS_NOT_SATISFIED)
        val modulusBytes = (signingKey.modulus.bitLength() + 7) / 8
        // At most 40 % of the modulus length.
        if (data.size * 5 > modulusBytes * 2) return status(SW_WRONG_DATA)

        val engine = PKCS1Encoding(RSAEngine())
        engine.init(true, signingKey)
        return ResponseApdu(engine.processBlock(data, 0, data.size), SW_OK)
    }

    private fun rsaPrivateKey(keyId: Long): RSAKeyParameters =
        BcPGPKeyConverter().getPrivateKey(key.secretRing.getSecretKey(keyId).extractPrivateKey(null))
            .let { requireNotNull(it as? RSAKeyParameters) { "Only RSA keys are supported" } }

    private fun applicationRelatedData(): ByteArray {
        // RID and application, version 3.4, manufacturer 0006 (Yubico), serial, RFU.
        val aid = OPENPGP_AID + byteArrayOf(0x03, 0x04, 0x00, 0x06) + serialBytes + ByteArray(2)
        // A slot without a key still has attributes: RSA 2048, as on a new YubiKey.
        val authenticationBits = authenticationPrivateKey?.modulus?.bitLength() ?: 2048
        val pinStatus = byteArrayOf(0x00, 0x7F, 0x7F, 0x7F, userPinRetriesLeft.toByte(), 0x00, 0x03)
        val fingerprints = key.publicRing.publicKey.fingerprint +
            encryptionKey.fingerprint +
            (key.authenticationKey?.fingerprint ?: ByteArray(20))
        val discretionary = tlv(0xC2, rsaAttributes(privateKey.modulus.bitLength())) +
            tlv(0xC3, rsaAttributes(authenticationBits)) +
            tlv(0xC4, pinStatus) +
            tlv(0xC5, fingerprints)
        return tlv(0x6E, tlv(0x4F, aid) + tlv(0x73, discretionary))
    }

    private companion object {
        const val MAX_PIN_RETRIES = 3
        const val MIN_PIN_BYTES = 6

        const val SW_OK = 0x9000
        const val SW_WRONG_PIN_PREFIX = 0x63C0
        const val SW_WRONG_LENGTH = 0x6700
        const val SW_SECURITY_STATUS_NOT_SATISFIED = 0x6982
        const val SW_PIN_BLOCKED = 0x6983
        const val SW_WRONG_DATA = 0x6A80
        const val SW_FILE_NOT_FOUND = 0x6A82
        const val SW_REFERENCED_DATA_NOT_FOUND = 0x6A88
        const val SW_INSTRUCTION_NOT_SUPPORTED = 0x6D00

        val OPENPGP_AID: ByteArray = "d27600012401".hexToByteArray()

        val AUTHENTICATION_KEY_CRT: ByteArray = byteArrayOf(0xA4.toByte(), 0x00)

        /** Algorithm attributes for an RSA key of [bits], with a 32-bit exponent. */
        fun rsaAttributes(bits: Int): ByteArray =
            byteArrayOf(0x01, (bits shr 8).toByte(), bits.toByte(), 0x00, 0x20, 0x00)

        /** The big-endian magnitude, without the zero byte that [BigInteger.toByteArray] may add for the sign. */
        fun BigInteger.toUnsignedByteArray(): ByteArray {
            val bytes = toByteArray()
            return if (bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
        }

        fun status(sw: Int) = ResponseApdu(ByteArray(0), sw)

        /** The data field of a short or extended APDU, empty when there is none, or null when `Lc` is inconsistent. */
        fun commandData(apdu: ByteArray): ByteArray? {
            fun byteAt(i: Int) = apdu[i].toInt() and 0xFF
            if (apdu.size <= 5) return ByteArray(0)
            val extended = apdu[4] == 0.toByte()
            if (extended && apdu.size < 7) return null
            val start = if (extended) 7 else 5
            val length = if (extended) (byteAt(5) shl 8) or byteAt(6) else byteAt(4)
            // The data may be followed by Le: one byte in a short APDU, two in an extended one.
            val trailing = apdu.size - start - length
            if (trailing != 0 && trailing != (if (extended) 2 else 1)) return null
            return apdu.copyOfRange(start, start + length)
        }

        /** Encodes one data object with a one- or two-byte [tag] and a [value] shorter than 64 KiB. */
        fun tlv(tag: Int, value: ByteArray): ByteArray {
            val tagBytes = if (tag > 0xFF) byteArrayOf((tag shr 8).toByte(), tag.toByte()) else byteArrayOf(tag.toByte())
            val length = when {
                value.size < 0x80 -> byteArrayOf(value.size.toByte())
                value.size <= 0xFF -> byteArrayOf(0x81.toByte(), value.size.toByte())
                else -> byteArrayOf(0x82.toByte(), (value.size shr 8).toByte(), value.size.toByte())
            }
            return tagBytes + length + value
        }
    }
}

/** Connects to [card], or reports `NO_CARD` when it is null. */
class SimCardConnector(var card: SoftwareOpenPgpCard?) : CardConnector {
    override fun open(): Outcome<CardTransport, CardUnavailable> {
        val present = card ?: return CardUnavailable(CardUnavailableReason.NO_CARD).err()
        present.closed = false
        return present.ok()
    }
}
