package no.rosbach.pass.crypto.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok

/** The password a VERIFY command checks: PW1 in mode 81 (signing) or 82 (decryption and other operations). */
enum class PinReference(val p2: Byte) { SIGN(0x81.toByte()), USER(0x82.toByte()) }

/** What the card reports in its Application Related Data (`6E`). Fingerprints are 20-byte v4 fingerprints. */
data class CardInfo(
    val serial: String,
    val decryptionFingerprint: ByteArray?,
    val authenticationFingerprint: ByteArray?,
    val decryptionRsaModulusBits: Int?,
    val userPinRetriesLeft: Int,
) {
    /** The decryption key's ID: the last 8 bytes of its v4 fingerprint. */
    val decryptionKeyId: Long?
        get() = decryptionFingerprint?.let { fp ->
            (fp.size - 8 until fp.size).fold(0L) { acc, i -> (acc shl 8) or (fp[i].toLong() and 0xFF) }
        }

    override fun equals(other: Any?): Boolean =
        other is CardInfo &&
            serial == other.serial &&
            decryptionFingerprint.contentEquals(other.decryptionFingerprint) &&
            authenticationFingerprint.contentEquals(other.authenticationFingerprint) &&
            decryptionRsaModulusBits == other.decryptionRsaModulusBits &&
            userPinRetriesLeft == other.userPinRetriesLeft

    override fun hashCode(): Int {
        var result = serial.hashCode()
        result = 31 * result + decryptionFingerprint.contentHashCode()
        result = 31 * result + authenticationFingerprint.contentHashCode()
        result = 31 * result + (decryptionRsaModulusBits ?: 0)
        result = 31 * result + userPinRetriesLeft
        return result
    }
}

/**
 * The OpenPGP card application (v3.4) over a [CardTransport]. Reference:
 * https://gnupg.org/ftp/specs/OpenPGP-smart-card-application-3.4.pdf
 *
 * Call [select] first. The transport is owned and closed by the caller.
 */
class OpenPgpCard(private val transport: CardTransport) {

    /** Selects the OpenPGP application. A card without it answers `6A82`, which is `NOT_OPENPGP`. */
    fun select(): Outcome<Unit, CardIoError> {
        val response = exchange(SELECT_OPENPGP).ifError { return it.err() }
        return when (response.sw) {
            SW_OK -> Unit.ok()
            SW_FILE_NOT_FOUND -> CardUnavailable(CardUnavailableReason.NOT_OPENPGP).err()
            else -> CardStatusError(response.sw).err()
        }
    }

    /** Reads the Application Related Data (`GET DATA 006E`). */
    fun info(): Outcome<CardInfo, CardIoError> {
        val data = exchangeOk(GET_DATA_APPLICATION_RELATED).ifError { return it.err() }
        return parseInfo(data)
    }

    /**
     * Whether the card expects PINs hashed with a KDF, from the KDF data object (`GET DATA 00F9`). [verifyPin] sends
     * the PIN unhashed, so on such a card even the correct PIN would be rejected and cost an attempt.
     */
    fun usesPinKdf(): Outcome<Boolean, CardIoError> {
        val response = exchange(GET_DATA_KDF).ifError { return it.err() }
        return when (response.sw) {
            SW_OK -> {
                val algorithm = Tlv.find(response.data, TAG_KDF_ALGORITHM).ifError { return it.err() }
                when {
                    algorithm == null -> false.ok()
                    algorithm.size != 1 -> MalformedCardData("KDF algorithm (81) is ${algorithm.size} bytes").err()
                    else -> (algorithm[0] != KDF_NONE).ok()
                }
            }
            SW_REFERENCED_DATA_NOT_FOUND, SW_FILE_NOT_FOUND -> false.ok()
            else -> CardStatusError(response.sw).err()
        }
    }

    /**
     * Verifies [pin] against [ref]. The PIN must be 1 to [MAX_PIN_BYTES] bytes in UTF-8 (see [utf8Size]), and the card
     * must not use a PIN KDF (see [usesPinKdf]).
     *
     * A wrong PIN is [WrongPin], whether the card answers `63Cx`, with `x` retries left, or `6982` as a YubiKey does.
     * For `6982` the retries are read from the card; if that fails, the result is [CardStatusError], since the PIN was
     * rejected all the same. `6983` is [PinBlocked].
     *
     * The UTF-8 encoding of the PIN is zeroed before returning; the caller owns and zeroes [pin].
     */
    fun verifyPin(pin: CharArray, ref: PinReference): Outcome<Unit, CardFailure> {
        val pinBytes = pin.toUtf8ByteArray()
        var apdu = ByteArray(0)
        try {
            require(pinBytes.size in 1..MAX_PIN_BYTES) { "PIN must be 1 to $MAX_PIN_BYTES bytes in UTF-8" }
            apdu = byteArrayOf(0x00, INS_VERIFY, 0x00, ref.p2, pinBytes.size.toByte()) + pinBytes
            val response = exchange(apdu).ifError { return it.err() }
            val sw = response.sw
            return when {
                sw == SW_OK -> Unit.ok()
                sw and 0xFFF0 == SW_WRONG_PIN_PREFIX -> WrongPin(sw and 0x0F).err()
                sw == SW_SECURITY_STATUS_NOT_SATISFIED ->
                    info().map { WrongPin(it.userPinRetriesLeft) }.ifError { CardStatusError(sw) }.err()
                sw == SW_PIN_BLOCKED -> PinBlocked.err()
                else -> CardStatusError(sw).err()
            }
        } finally {
            pinBytes.fill(0)
            apdu.fill(0)
        }
    }

    /**
     * Sends PSO:DECIPHER with [cipherDo] as the data field, as an extended-length APDU with `Le = 0000`. For RSA the
     * data is `00 || ciphertext`; for ECDH it is the Cipher DO `A6 { 7F49 { 86 Q_e } }`.
     */
    fun decipher(cipherDo: ByteArray): Outcome<ByteArray, CardIoError> {
        require(cipherDo.size in 1..0xFFFF) { "PSO:DECIPHER data must be 1 to 65535 bytes" }
        val apdu = byteArrayOf(0x00, INS_PSO, 0x80.toByte(), 0x86.toByte()) +
            byteArrayOf(0x00, (cipherDo.size shr 8).toByte(), cipherDo.size.toByte()) +
            cipherDo +
            byteArrayOf(0x00, 0x00)
        return exchangeOk(apdu)
    }

    /** Like [exchange], but any status other than `9000` is [CardStatusError]. */
    private fun exchangeOk(apdu: ByteArray): Outcome<ByteArray, CardIoError> {
        val response = exchange(apdu).ifError { return it.err() }
        return if (response.sw == SW_OK) response.data.ok() else CardStatusError(response.sw).err()
    }

    /**
     * Transmits [apdu] and follows `61xx` with `GET RESPONSE` until the card stops, concatenating the data. Returns
     * the final status word with all data.
     */
    private fun exchange(apdu: ByteArray): Outcome<ResponseApdu, CardIoError> {
        var response = transport.transmit(apdu).ifError { return it.err() }
        if (response.sw and 0xFF00 != SW_MORE_DATA_PREFIX) return response.ok()

        val chunks = mutableListOf(response.data)
        var rounds = 0
        while (response.sw and 0xFF00 == SW_MORE_DATA_PREFIX) {
            if (++rounds > MAX_GET_RESPONSE_ROUNDS) return MalformedCardData("Too many GET RESPONSE rounds").err()
            val getResponse = byteArrayOf(0x00, INS_GET_RESPONSE, 0x00, 0x00, (response.sw and 0xFF).toByte())
            response = transport.transmit(getResponse).ifError { return it.err() }
            chunks += response.data
        }
        val data = ByteArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(data, offset)
            offset += chunk.size
            chunk.fill(0)
        }
        return ResponseApdu(data, response.sw).ok()
    }

    private fun parseInfo(data: ByteArray): Outcome<CardInfo, MalformedCardData> {
        val aid = Tlv.find(data, TAG_AID).ifError { return it.err() }
            ?: return MalformedCardData("AID (4F) missing").err()
        if (aid.size < 14) return MalformedCardData("AID (4F) is ${aid.size} bytes").err()
        val serial = (10..13).joinToString("") { hexByte(aid[it].toInt()) }

        val fingerprints = Tlv.find(data, TAG_FINGERPRINTS).ifError { return it.err() }
            ?: return MalformedCardData("Fingerprints (C5) missing").err()
        if (fingerprints.size < 60) return MalformedCardData("Fingerprints (C5) are ${fingerprints.size} bytes").err()

        val status = Tlv.find(data, TAG_PW_STATUS).ifError { return it.err() }
            ?: return MalformedCardData("PW status (C4) missing").err()
        if (status.size < 5) return MalformedCardData("PW status (C4) is ${status.size} bytes").err()

        val decryptionAttributes = Tlv.find(data, TAG_DECRYPTION_ATTRIBUTES).ifError { return it.err() }
        val rsaBits = if (decryptionAttributes != null && decryptionAttributes.isNotEmpty() &&
            decryptionAttributes[0] == ALGORITHM_RSA
        ) {
            if (decryptionAttributes.size < 3) return MalformedCardData("RSA attributes (C2) truncated").err()
            ((decryptionAttributes[1].toInt() and 0xFF) shl 8) or (decryptionAttributes[2].toInt() and 0xFF)
        } else {
            null
        }

        return CardInfo(
            serial = serial,
            decryptionFingerprint = fingerprints.fingerprintAt(20),
            authenticationFingerprint = fingerprints.fingerprintAt(40),
            decryptionRsaModulusBits = rsaBits,
            userPinRetriesLeft = status[4].toInt() and 0xFF,
        ).ok()
    }

    private fun ByteArray.fingerprintAt(offset: Int): ByteArray? =
        copyOfRange(offset, offset + 20).takeUnless { fp -> fp.all { it == 0.toByte() } }

    companion object {
        /** The longest PIN, in UTF-8, that the one-byte length of a VERIFY command allows. */
        const val MAX_PIN_BYTES = 0xFF

        private const val SW_OK = 0x9000
        private const val SW_SECURITY_STATUS_NOT_SATISFIED = 0x6982
        private const val SW_FILE_NOT_FOUND = 0x6A82
        private const val SW_REFERENCED_DATA_NOT_FOUND = 0x6A88
        private const val SW_PIN_BLOCKED = 0x6983
        private const val SW_WRONG_PIN_PREFIX = 0x63C0
        private const val SW_MORE_DATA_PREFIX = 0x6100

        /** Bounds GET RESPONSE chaining: 256 rounds of up to 256 bytes covers any 64 KiB response. */
        private const val MAX_GET_RESPONSE_ROUNDS = 256

        private const val INS_VERIFY: Byte = 0x20
        private const val INS_PSO: Byte = 0x2A
        private const val INS_GET_RESPONSE: Byte = 0xC0.toByte()

        private const val TAG_AID = 0x4F
        private const val TAG_DECRYPTION_ATTRIBUTES = 0xC2
        private const val TAG_PW_STATUS = 0xC4
        private const val TAG_FINGERPRINTS = 0xC5
        private const val TAG_KDF_ALGORITHM = 0x81
        private const val ALGORITHM_RSA: Byte = 0x01
        private const val KDF_NONE: Byte = 0x00

        private val SELECT_OPENPGP: ByteArray =
            byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x06, 0xD2.toByte(), 0x76, 0x00, 0x01, 0x24, 0x01, 0x00)
        private val GET_DATA_APPLICATION_RELATED: ByteArray = byteArrayOf(0x00, 0xCA.toByte(), 0x00, 0x6E, 0x00)
        private val GET_DATA_KDF: ByteArray = byteArrayOf(0x00, 0xCA.toByte(), 0x00, 0xF9.toByte(), 0x00)
    }
}

/**
 * Encodes this [CharArray] as UTF-8 without an intermediate `String` or buffer, so the only copy of the secret is the
 * returned array, which the caller zeroes. An unpaired surrogate encodes as `?`, as `String.encodeToByteArray` does.
 */
internal fun CharArray.toUtf8ByteArray(): ByteArray {
    val out = ByteArray(utf8Size())
    var o = 0
    forEachCodePoint { cp ->
        when {
            cp < 0x80 -> out[o++] = cp.toByte()
            cp < 0x800 -> {
                out[o++] = (0xC0 or (cp shr 6)).toByte()
                out[o++] = (0x80 or (cp and 0x3F)).toByte()
            }
            cp < 0x10000 -> {
                out[o++] = (0xE0 or (cp shr 12)).toByte()
                out[o++] = (0x80 or ((cp shr 6) and 0x3F)).toByte()
                out[o++] = (0x80 or (cp and 0x3F)).toByte()
            }
            else -> {
                out[o++] = (0xF0 or (cp shr 18)).toByte()
                out[o++] = (0x80 or ((cp shr 12) and 0x3F)).toByte()
                out[o++] = (0x80 or ((cp shr 6) and 0x3F)).toByte()
                out[o++] = (0x80 or (cp and 0x3F)).toByte()
            }
        }
    }
    return out
}

/** The size of [toUtf8ByteArray]'s result, without making that copy. */
internal fun CharArray.utf8Size(): Int {
    var size = 0
    forEachCodePoint { cp -> size += utf8Length(cp) }
    return size
}

private fun utf8Length(cp: Int): Int = when {
    cp < 0x80 -> 1
    cp < 0x800 -> 2
    cp < 0x10000 -> 3
    else -> 4
}

private inline fun CharArray.forEachCodePoint(action: (Int) -> Unit) {
    var i = 0
    while (i < size) {
        val c = this[i]
        if (c.isHighSurrogate() && i + 1 < size && this[i + 1].isLowSurrogate()) {
            action(0x10000 + ((c.code - 0xD800) shl 10) + (this[i + 1].code - 0xDC00))
            i += 2
        } else {
            action(if (c.isSurrogate()) '?'.code else c.code)
            i += 1
        }
    }
}
