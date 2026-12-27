package no.rosbach.pass.crypto.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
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
import no.rosbach.pass.crypto.pin.Pin
import java.math.BigInteger

/** The password a VERIFY command checks: PW1 in mode 81 (signing) or 82 (decryption and other operations). */
enum class PinReference(val p2: Byte) { SIGN(0x81.toByte()), USER(0x82.toByte()) }

/** What the card reports in its Application Related Data (`6E`). Fingerprints are 20-byte v4 fingerprints. */
data class CardInfo(
    val serial: String,
    val decryptionFingerprint: Fingerprint?,
    val authenticationFingerprint: Fingerprint?,
    val decryptionRsaModulusBits: Int?,
    /** Null when the algorithm isn't RSA. A card can report an algorithm for a slot without a key. */
    val authenticationRsaModulusBits: Int?,
    val userPinRetriesLeft: Int,
) {
    /** The decryption key's ID: the last 8 bytes of its v4 fingerprint. */
    val decryptionKeyId: Long?
        get() = decryptionFingerprint?.keyId

    /** The authentication key's ID, derived like [decryptionKeyId]. */
    val authenticationKeyId: Long?
        get() = authenticationFingerprint?.keyId

    private val Fingerprint.keyId: Long get() = hex.takeLast(16).hexToLong()
}

/** An RSA public key as the card reports it. */
data class RsaPublicKey(val modulus: BigInteger, val exponent: BigInteger)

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
     *
     * Any status other than `9000` means no KDF, since cards that don't know the object answer in various ways.
     */
    fun usesPinKdf(): Outcome<Boolean, CardIoError> {
        val response = exchange(GET_DATA_KDF).ifError { return it.err() }
        if (response.sw != SW_OK) return false.ok()
        val algorithm = Tlv.find(response.data, TAG_KDF_ALGORITHM).ifError { return it.err() }
        return when {
            algorithm == null -> false.ok()
            algorithm.size != 1 -> MalformedCardData("KDF algorithm (81) is ${algorithm.size} bytes").err()
            else -> (algorithm[0] != KDF_NONE).ok()
        }
    }

    /**
     * Verifies [pin] against [ref]. The PIN must be 1 to [MAX_PIN_BYTES] bytes in UTF-8 (see [utf8Size]), and the card
     * must not use a PIN KDF (see [usesPinKdf]).
     *
     * A wrong PIN is [WrongPin], whether the card answers `63Cx`, with `x` retries left, or `6982` as a YubiKey does.
     * A YubiKey answers `6A80` to one that is too short to be a PIN. For `6982` and `6A80` the retries are read from the
     * card, which also tells whether it cost one; if that fails, the result is [CardStatusError], since the PIN was
     * rejected all the same. With [retriesBefore], which the card had just before this, it is [WrongPin] then too:
     * `6982` costs one, and `6A80` none. `6983` is [PinBlocked].
     *
     * The UTF-8 encoding of the PIN is zeroed before returning; the caller owns and closes [pin].
     */
    fun verifyPin(pin: Pin, ref: PinReference, retriesBefore: Int? = null): Outcome<Unit, CardFailure> {
        val pinBytes = pin.chars.toUtf8ByteArray()
        var apdu = ByteArray(0)
        try {
            require(pinBytes.size in 1..MAX_PIN_BYTES) { "PIN must be 1 to $MAX_PIN_BYTES bytes in UTF-8" }
            apdu = byteArrayOf(0x00, INS_VERIFY, 0x00, ref.p2, pinBytes.size.toByte()) + pinBytes
            val response = exchange(apdu).ifError { return it.err() }
            val sw = response.sw
            return when {
                sw == SW_OK -> Unit.ok()
                sw and 0xFFF0 == SW_WRONG_PIN_PREFIX -> WrongPin(sw and 0x0F).err()
                sw == SW_SECURITY_STATUS_NOT_SATISFIED || sw == SW_WRONG_DATA ->
                    info().map { WrongPin(it.userPinRetriesLeft) }.ifError {
                        val cost = if (sw == SW_SECURITY_STATUS_NOT_SATISFIED) 1 else 0
                        if (retriesBefore != null) WrongPin(retriesBefore - cost) else CardStatusError(sw)
                    }.err()
                sw == SW_PIN_BLOCKED -> PinBlocked.err()
                else -> CardStatusError(sw).err()
            }
        } finally {
            pinBytes.fill(0)
            apdu.fill(0)
        }
    }

    /**
     * Makes the card forget that the user PIN was verified (VERIFY with P1=FF). It needs no PIN and costs no attempt.
     *
     * A YubiKey only knows that from firmware 5.6. So the card is asked afterwards, and unless it says that it is locked,
     * it is reset when the transport is closed. The result is an error only when the card can't be reached.
     *
     * Closing the transport isn't enough for that. The card remembers the PIN until it is unplugged or reset, and a
     * connector may release it without a reset, as the PC/SC one does to share the card with other programs. Until
     * then any program that can reach the card can decrypt and authenticate with it, where the card doesn't ask for a
     * touch. This ends it. The PIN for signing ([PinReference.SIGN]) is separate, and isn't affected.
     */
    fun lock(): Outcome<Unit, CardIoError> {
        val forgotten = exchange(FORGET_USER_PIN).ifError { return it.err() }.sw == SW_OK
        if (!forgotten || !isUserPinNeeded().ifError { return it.err() }) transport.resetOnClose()
        return Unit.ok()
    }

    /** Whether the card says that the user PIN isn't verified now (VERIFY without data). It costs no attempt. */
    private fun isUserPinNeeded(): Outcome<Boolean, CardIoError> = exchange(ASK_USER_PIN).map {
        it.sw and 0xFFF0 == SW_WRONG_PIN_PREFIX || it.sw == SW_SECURITY_STATUS_NOT_SATISFIED
    }

    /**
     * Sends PSO:DECIPHER with [cipherDo] as the data field, as an extended-length APDU with `Le = 0000`. For RSA the
     * data is `00 || ciphertext`; for ECDH it is the Cipher DO `A6 { 7F49 { 86 Q_e } }`.
     */
    fun decipher(cipherDo: ByteArray): Outcome<ByteArray, CardIoError> {
        require(cipherDo.size in 1..0xFFFF) { "PSO:DECIPHER data must be 1 to 65535 bytes" }
        return exchangeOk(extendedApdu(INS_PSO, 0x80.toByte(), 0x86.toByte(), cipherDo))
    }

    /**
     * Reads the public half of the authentication key, which needs no PIN. The command is GENERATE ASYMMETRIC KEY
     * PAIR, where P1 = `81` only reads the key. **P1 = `80` would replace it with a new one, so it is never sent.**
     *
     * A key that isn't RSA is [MalformedCardData]; [CardInfo.authenticationRsaModulusBits] tells them apart.
     */
    fun readAuthenticationKey(): Outcome<RsaPublicKey, CardIoError> {
        val data = exchangeOk(extendedApdu(INS_GENERATE_KEY_PAIR, P1_READ_PUBLIC_KEY, 0x00, AUTHENTICATION_KEY_CRT))
            .ifError { return it.err() }
        val publicKey = Tlv.find(data, TAG_PUBLIC_KEY).ifError { return it.err() }
            ?: return MalformedCardData("Public key (7F49) missing").err()
        val modulus = Tlv.find(publicKey, TAG_RSA_MODULUS).ifError { return it.err() }
        if (modulus == null || modulus.isEmpty()) return MalformedCardData("RSA modulus (81) missing").err()
        val exponent = Tlv.find(publicKey, TAG_RSA_EXPONENT).ifError { return it.err() }
        if (exponent == null || exponent.isEmpty()) return MalformedCardData("RSA exponent (82) missing").err()
        return RsaPublicKey(BigInteger(1, modulus), BigInteger(1, exponent)).ok()
    }

    /**
     * Signs [digestInfo] with the authentication key (INTERNAL AUTHENTICATE), after [verifyPin] with
     * [PinReference.USER]. For RSA it is a DER `DigestInfo` of at most 40 % of the modulus length. The card adds the
     * PKCS#1 v1.5 padding.
     */
    fun internalAuthenticate(digestInfo: ByteArray): Outcome<ByteArray, CardIoError> {
        require(digestInfo.size in 1..0xFFFF) { "INTERNAL AUTHENTICATE data must be 1 to 65535 bytes" }
        return exchangeOk(extendedApdu(INS_INTERNAL_AUTHENTICATE, 0x00, 0x00, digestInfo))
    }

    /** An extended-length command with [data] and `Le = 0000`. */
    private fun extendedApdu(ins: Byte, p1: Byte, p2: Byte, data: ByteArray): ByteArray =
        byteArrayOf(0x00, ins, p1, p2) +
            byteArrayOf(0x00, (data.size shr 8).toByte(), data.size.toByte()) +
            data +
            byteArrayOf(0x00, 0x00)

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

        return CardInfo(
            serial = serial,
            decryptionFingerprint = fingerprints.fingerprintAt(20),
            authenticationFingerprint = fingerprints.fingerprintAt(40),
            decryptionRsaModulusBits =
                rsaModulusBits(data, TAG_DECRYPTION_ATTRIBUTES).ifError { return it.err() },
            authenticationRsaModulusBits =
                rsaModulusBits(data, TAG_AUTHENTICATION_ATTRIBUTES).ifError { return it.err() },
            userPinRetriesLeft = status[4].toInt() and 0xFF,
        ).ok()
    }

    /** The modulus length in the algorithm attributes [tag], or null when they are absent or not for RSA. */
    private fun rsaModulusBits(data: ByteArray, tag: Int): Outcome<Int?, MalformedCardData> {
        val attributes = Tlv.find(data, tag).ifError { return it.err() }
        if (attributes == null || attributes.isEmpty() || attributes[0] != ALGORITHM_RSA) return null.ok()
        if (attributes.size < 3) return MalformedCardData("RSA attributes (${hexByte(tag)}) truncated").err()
        return (((attributes[1].toInt() and 0xFF) shl 8) or (attributes[2].toInt() and 0xFF)).ok()
    }

    /** A key slot without a key has an all-zero fingerprint, which is null here. */
    private fun ByteArray.fingerprintAt(offset: Int): Fingerprint? =
        copyOfRange(offset, offset + 20).takeUnless { fp -> fp.all { it == 0.toByte() } }?.let(Fingerprint::of)

    companion object {
        /** The longest PIN, in UTF-8, that the one-byte length of a VERIFY command allows. */
        const val MAX_PIN_BYTES = 0xFF

        private const val SW_OK = 0x9000
        private const val SW_SECURITY_STATUS_NOT_SATISFIED = 0x6982
        private const val SW_WRONG_DATA = 0x6A80
        private const val SW_FILE_NOT_FOUND = 0x6A82
        private const val SW_PIN_BLOCKED = 0x6983
        private const val SW_WRONG_PIN_PREFIX = 0x63C0
        private const val SW_MORE_DATA_PREFIX = 0x6100

        /** Bounds GET RESPONSE chaining: 256 rounds of up to 256 bytes covers any 64 KiB response. */
        private const val MAX_GET_RESPONSE_ROUNDS = 256

        private const val INS_VERIFY: Byte = 0x20
        private const val INS_PSO: Byte = 0x2A
        private const val INS_GENERATE_KEY_PAIR: Byte = 0x47
        private const val INS_INTERNAL_AUTHENTICATE: Byte = 0x88.toByte()
        private const val INS_GET_RESPONSE: Byte = 0xC0.toByte()

        /** Reads the public key. The other value, `80`, generates a new key and destroys the old one. */
        private const val P1_READ_PUBLIC_KEY: Byte = 0x81.toByte()

        private const val TAG_AID = 0x4F
        private const val TAG_DECRYPTION_ATTRIBUTES = 0xC2
        private const val TAG_AUTHENTICATION_ATTRIBUTES = 0xC3
        private const val TAG_PW_STATUS = 0xC4
        private const val TAG_FINGERPRINTS = 0xC5
        private const val TAG_KDF_ALGORITHM = 0x81
        private const val TAG_PUBLIC_KEY = 0x7F49
        private const val TAG_RSA_MODULUS = 0x81
        private const val TAG_RSA_EXPONENT = 0x82
        private const val ALGORITHM_RSA: Byte = 0x01
        private const val KDF_NONE: Byte = 0x00

        /** The control reference template that selects the authentication key. */
        private val AUTHENTICATION_KEY_CRT: ByteArray = byteArrayOf(0xA4.toByte(), 0x00)

        /** VERIFY with P1 = `FF`, which takes no data. */
        private val FORGET_USER_PIN: ByteArray =
            byteArrayOf(0x00, INS_VERIFY, 0xFF.toByte(), PinReference.USER.p2)

        /** VERIFY without data, which only tells whether the PIN is verified. */
        private val ASK_USER_PIN: ByteArray = byteArrayOf(0x00, INS_VERIFY, 0x00, PinReference.USER.p2)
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
