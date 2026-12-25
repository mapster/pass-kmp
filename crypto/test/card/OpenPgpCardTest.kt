package no.rosbach.pass.crypto.card

import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.pin.Pin
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenPgpCardTest {
    private val transport = ScriptedTransport()
    private val card = OpenPgpCard(transport)

    private val selectApdu = bytes(0x00, 0xA4, 0x04, 0x00, 0x06, 0xD2, 0x76, 0x00, 0x01, 0x24, 0x01, 0x00)
    private val getDataApdu = bytes(0x00, 0xCA, 0x00, 0x6E, 0x00)
    private val verify123456 = bytes(0x00, 0x20, 0x00, 0x82, 0x06, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36)

    private fun tlv(tag: Int, value: ByteArray): ByteArray {
        val tagBytes = if (tag > 0xFF) bytes(tag shr 8, tag and 0xFF) else bytes(tag)
        val len = when {
            value.size < 0x80 -> bytes(value.size)
            value.size <= 0xFF -> bytes(0x81, value.size)
            else -> bytes(0x82, value.size shr 8, value.size and 0xFF)
        }
        return tagBytes + len + value
    }

    /** Application Related Data: serial 0000ABCD, dec fp 11…11, RSA 4096 decryption, RSA 3072 authentication, 3 retries. */
    private fun applicationRelatedData(authenticationFingerprint: ByteArray = ByteArray(20)): ByteArray {
        val aid = bytes(0xD2, 0x76, 0x00, 0x01, 0x24, 0x01, 0x03, 0x04, 0x00, 0x06, 0x00, 0x00, 0xAB, 0xCD, 0x00, 0x00)
        val fingerprints = ByteArray(20) { 0x22 } + ByteArray(20) { 0x11 } + authenticationFingerprint
        val discretionary =
            tlv(0xC1, bytes(0x01, 0x08, 0x00, 0x00, 0x20, 0x00)) +
                tlv(0xC2, bytes(0x01, 0x10, 0x00, 0x00, 0x20, 0x00)) +
                tlv(0xC3, bytes(0x01, 0x0C, 0x00, 0x00, 0x20, 0x00)) +
                tlv(0xC4, bytes(0x00, 0x7F, 0x7F, 0x7F, 0x03, 0x00, 0x03)) +
                tlv(0xC5, fingerprints)
        return tlv(0x6E, tlv(0x4F, aid) + tlv(0x5F52, bytes(0x00, 0x73, 0x00, 0x00, 0xE0, 0x05, 0x90, 0x00)) + tlv(0x73, discretionary))
    }

    @Test
    fun `select sends the OpenPGP AID`() {
        transport.expect(selectApdu, 0x9000)
        card.select().throwIfError()
        transport.assertExhausted()
    }

    @Test
    fun `select maps 6A82 to NOT_OPENPGP`() {
        transport.expect(selectApdu, 0x6A82)
        assertEquals(CardUnavailable(CardUnavailableReason.NOT_OPENPGP).err(), card.select())
    }

    @Test
    fun `select maps other status words to CardStatusError`() {
        transport.expect(selectApdu, 0x6D00)
        assertEquals(CardStatusError(0x6D00).err(), card.select())
    }

    @Test
    fun `info parses application related data`() {
        transport.expect(getDataApdu, applicationRelatedData(), 0x9000)
        val info = card.info().throwIfError()

        assertEquals("0000ABCD", info.serial)
        assertEquals(Fingerprint("11".repeat(20)), info.decryptionFingerprint)
        assertNull(info.authenticationFingerprint)
        assertEquals(4096, info.decryptionRsaModulusBits)
        assertEquals(3, info.userPinRetriesLeft)
        assertEquals(0x1111111111111111L, info.decryptionKeyId)
        assertNull(info.authenticationKeyId)
        transport.assertExhausted()
    }

    @Test
    fun `info reports the authentication key apart from the decryption key`() {
        transport.expect(getDataApdu, applicationRelatedData(ByteArray(20) { 0x33 }), 0x9000)
        val info = card.info().throwIfError()

        assertEquals(Fingerprint("33".repeat(20)), info.authenticationFingerprint)
        assertEquals(0x3333333333333333L, info.authenticationKeyId)
        assertEquals(3072, info.authenticationRsaModulusBits)
        assertEquals(0x1111111111111111L, info.decryptionKeyId)
        assertEquals(4096, info.decryptionRsaModulusBits)
    }

    @Test
    fun `info with truncated RSA attributes is MalformedCardData`() {
        for (tag in listOf(0xC2, 0xC3)) {
            val discretionary = tlv(tag, bytes(0x01, 0x08)) + tlv(0xC4, ByteArray(7)) + tlv(0xC5, ByteArray(60))
            transport.expect(getDataApdu, tlv(0x6E, tlv(0x4F, ByteArray(16)) + tlv(0x73, discretionary)), 0x9000)
            assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(card.info()).error)
        }
    }

    @Test
    fun `info reports non-RSA decryption key as null modulus and zero fingerprint as null key id`() {
        val aid = ByteArray(16).also { it[13] = 1 }
        val c5 = ByteArray(60)
        val blob = tlv(0x6E, tlv(0x4F, aid) + tlv(0x73, tlv(0xC2, bytes(0x12, 0x2B, 0x06)) + tlv(0xC3, bytes(0x16, 0x2B, 0x06)) + tlv(0xC4, bytes(0, 0, 0, 0, 0, 0, 0)) + tlv(0xC5, c5)))
        transport.expect(getDataApdu, blob, 0x9000)
        val info = card.info().throwIfError()

        assertEquals("00000001", info.serial)
        assertNull(info.decryptionRsaModulusBits)
        assertNull(info.authenticationRsaModulusBits)
        assertNull(info.decryptionFingerprint)
        assertNull(info.decryptionKeyId)
        assertEquals(0, info.userPinRetriesLeft)
    }

    @Test
    fun `info with missing fingerprints is MalformedCardData`() {
        val blob = tlv(0x6E, tlv(0x4F, ByteArray(16)) + tlv(0x73, tlv(0xC4, ByteArray(7))))
        transport.expect(getDataApdu, blob, 0x9000)
        assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(card.info()).error)
    }

    @Test
    fun `info with truncated TLV is MalformedCardData`() {
        transport.expect(getDataApdu, bytes(0x6E, 0x10, 0x4F, 0x02), 0x9000)
        assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(card.info()).error)
    }

    @Test
    fun `info follows 61xx with GET RESPONSE and concatenates`() {
        val blob = applicationRelatedData()
        val first = blob.copyOfRange(0, 40)
        val rest = blob.copyOfRange(40, blob.size)
        transport.expect(getDataApdu, first, 0x6100 or rest.size)
        transport.expect(bytes(0x00, 0xC0, 0x00, 0x00, rest.size), rest, 0x9000)
        assertEquals("0000ABCD", card.info().throwIfError().serial)
        transport.assertExhausted()
    }

    @Test
    fun `6105 response causes GET RESPONSE with concatenated data`() {
        transport.expect(bytes(0x00, 0x2A, 0x80, 0x86, 0x00, 0x00, 0x01, 0xAA, 0x00, 0x00), bytes(1, 2, 3), 0x6105)
        transport.expect(bytes(0x00, 0xC0, 0x00, 0x00, 0x05), bytes(4, 5, 6, 7, 8), 0x9000)
        assertContentEquals(bytes(1, 2, 3, 4, 5, 6, 7, 8), card.decipher(bytes(0xAA)).throwIfError())
        transport.assertExhausted()
    }

    @Test
    fun `verifyPin sends UTF-8 PIN to PW1 82`() {
        transport.expect(verify123456, 0x9000)
        card.verifyPin(Pin("123456".toCharArray()), PinReference.USER).throwIfError()
        transport.assertExhausted()
    }

    @Test
    fun `verifyPin encodes non-ASCII PIN as UTF-8 and uses the SIGN reference`() {
        val pinBytes = bytes(0xC3, 0xA6, 0xC3, 0xB8, 0xC3, 0xA5, 0xF0, 0x9F, 0x94, 0x91)
        transport.expect(bytes(0x00, 0x20, 0x00, 0x81, 0x0A) + pinBytes, 0x9000)
        card.verifyPin(Pin("æøå\uD83D\uDD11".toCharArray()), PinReference.SIGN).throwIfError()
        transport.assertExhausted()
    }

    @Test
    fun `verifyPin maps 63C2 to WrongPin`() {
        transport.expect(verify123456, 0x63C2)
        assertEquals(WrongPin(2).err(), card.verifyPin(Pin("123456".toCharArray()), PinReference.USER))
    }

    @Test
    fun `verifyPin maps 6983 to PinBlocked`() {
        transport.expect(verify123456, 0x6983)
        assertEquals(PinBlocked.err(), card.verifyPin(Pin("123456".toCharArray()), PinReference.USER))
    }

    @Test
    fun `verifyPin maps 6982 to WrongPin with the retries read from the card`() {
        transport.expect(verify123456, 0x6982)
        transport.expect(getDataApdu, applicationRelatedData(), 0x9000)
        assertEquals(WrongPin(3).err(), card.verifyPin(Pin("123456".toCharArray()), PinReference.USER))
        transport.assertExhausted()
    }

    @Test
    fun `verifyPin maps 6A80, for a PIN that is too short, to WrongPin with the retries read from the card`() {
        transport.expect(bytes(0x00, 0x20, 0x00, 0x82, 0x04, 0x31, 0x32, 0x33, 0x34), 0x6A80)
        transport.expect(getDataApdu, applicationRelatedData(), 0x9000)
        assertEquals(WrongPin(3).err(), card.verifyPin(Pin("1234".toCharArray()), PinReference.USER))
        transport.assertExhausted()
    }

    @Test
    fun `verifyPin keeps the 6982 status when the retries can't be read`() {
        val removed = CardUnavailable(CardUnavailableReason.REMOVED).err()
        transport.expect(verify123456, 0x6982)
        transport.expect(getDataApdu, removed)
        assertEquals(CardStatusError(0x6982).err(), card.verifyPin(Pin("123456".toCharArray()), PinReference.USER))
        transport.assertExhausted()
    }

    @Test
    fun `verifyPin maps other status words to CardStatusError`() {
        transport.expect(verify123456, 0x6F00)
        assertEquals(CardStatusError(0x6F00).err(), card.verifyPin(Pin("123456".toCharArray()), PinReference.USER))
    }

    @Test
    fun `verifyPin of an empty or too long PIN is a programmer error`() {
        for (pin in listOf(CharArray(0), CharArray(256) { '1' }, CharArray(128) { 'æ' })) {
            assertFailsWith<IllegalArgumentException> { card.verifyPin(Pin(pin), PinReference.USER) }
        }
    }

    private val getKdfApdu = bytes(0x00, 0xCA, 0x00, 0xF9, 0x00)

    @Test
    fun `usesPinKdf reads the algorithm of the KDF data object`() {
        val iteratedSalted = tlv(0x81, bytes(0x03)) + tlv(0x82, bytes(0x08)) + tlv(0x83, bytes(0x00, 0x10, 0x00, 0x00))
        val cases = listOf(
            iteratedSalted to true,
            tlv(0xF9, iteratedSalted) to true,
            tlv(0x81, bytes(0x00)) to false,
            tlv(0xF9, tlv(0x81, bytes(0x00))) to false,
            ByteArray(0) to false,
        )
        for ([data, expected] in cases) {
            transport.expect(getKdfApdu, data, 0x9000)
            assertEquals(expected.ok(), card.usesPinKdf(), data.hex())
        }
        transport.assertExhausted()
    }

    @Test
    fun `usesPinKdf is false for any status other than 9000`() {
        // Cards that don't know the object answer in various ways.
        for (sw in listOf(0x6A88, 0x6A82, 0x6B00, 0x6D00, 0x6F00)) {
            transport.expect(getKdfApdu, sw)
            assertEquals(false.ok(), card.usesPinKdf())
        }
        transport.assertExhausted()
    }

    @Test
    fun `usesPinKdf reports a malformed data object and a lost card`() {
        val removed = CardUnavailable(CardUnavailableReason.REMOVED).err()
        transport.expect(getKdfApdu, removed)
        assertEquals(removed, card.usesPinKdf())
        transport.expect(getKdfApdu, bytes(0x81, 0x00), 0x9000)
        assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(card.usesPinKdf()).error)
        transport.expect(getKdfApdu, bytes(0x81, 0x05), 0x9000)
        assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(card.usesPinKdf()).error)
        transport.assertExhausted()
    }

    @Test
    fun `transport loss propagates unchanged`() {
        val removed = CardUnavailable(CardUnavailableReason.REMOVED).err()
        transport.expect(selectApdu, removed)
        assertEquals(removed, card.select())
        transport.expect(getDataApdu, removed)
        assertEquals(removed, card.info())
        transport.expect(verify123456, removed)
        assertEquals(removed, card.verifyPin(Pin("123456".toCharArray()), PinReference.USER))
    }

    @Test
    fun `decipher of 513 bytes sends an extended APDU`() {
        val payload = ByteArray(513) { (it * 7).toByte() }
        val expected = bytes(0x00, 0x2A, 0x80, 0x86, 0x00, 0x02, 0x01) + payload + bytes(0x00, 0x00)
        transport.expect(expected, bytes(0x09, 0x08), 0x9000)
        assertContentEquals(bytes(0x09, 0x08), card.decipher(payload).throwIfError())
        transport.assertExhausted()
    }

    @Test
    fun `decipher maps a failing status word to CardStatusError`() {
        transport.expect(bytes(0x00, 0x2A, 0x80, 0x86, 0x00, 0x00, 0x01, 0xAA, 0x00, 0x00), 0x6982)
        assertEquals(CardStatusError(0x6982).err(), card.decipher(bytes(0xAA)))
    }

    /** GENERATE ASYMMETRIC KEY PAIR for the authentication key. */
    private val readAuthenticationKeyApdu =
        bytes(0x00, 0x47, 0x81, 0x00, 0x00, 0x00, 0x02, 0xA4, 0x00, 0x00, 0x00)

    @Test
    fun `readAuthenticationKey parses modulus and exponent`() {
        // P1 = 81 reads the public key. 80 would replace the key on the card with a new one.
        assertEquals(0x81.toByte(), readAuthenticationKeyApdu[2])
        // The top bit is set, so this also checks that the modulus is read as unsigned.
        val modulus = ByteArray(256) { (it + 0x80).toByte() }
        val response = tlv(0x7F49, tlv(0x81, modulus) + tlv(0x82, bytes(0x01, 0x00, 0x01)))
        val first = response.copyOfRange(0, 200)
        val rest = response.copyOfRange(200, response.size)
        transport.expect(readAuthenticationKeyApdu, first, 0x6100 or rest.size)
        transport.expect(bytes(0x00, 0xC0, 0x00, 0x00, rest.size), rest, 0x9000)

        assertEquals(
            RsaPublicKey(BigInteger(1, modulus), BigInteger.valueOf(65537)).ok(),
            card.readAuthenticationKey(),
        )
        transport.assertExhausted()
    }

    @Test
    fun `readAuthenticationKey without a modulus is MalformedCardData`() {
        val exponent = tlv(0x82, bytes(0x01, 0x00, 0x01))
        val incomplete = listOf(
            tlv(0x7F49, exponent),
            tlv(0x7F49, tlv(0x81, ByteArray(0)) + exponent),
            tlv(0x7F49, tlv(0x81, ByteArray(256) { 1 })),
            // An elliptic curve key.
            tlv(0x7F49, tlv(0x86, ByteArray(32) { 1 })),
            ByteArray(0),
        )
        for (response in incomplete) {
            transport.expect(readAuthenticationKeyApdu, response, 0x9000)
            assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(card.readAuthenticationKey()).error, response.hex())
        }
        transport.assertExhausted()
    }

    @Test
    fun `readAuthenticationKey maps a failing status word to CardStatusError`() {
        transport.expect(readAuthenticationKeyApdu, 0x6A88)
        assertEquals(CardStatusError(0x6A88).err(), card.readAuthenticationKey())
    }

    @Test
    fun `internalAuthenticate sends the DigestInfo and returns the signature`() {
        // The size of a SHA-512 DigestInfo.
        val digestInfo = ByteArray(83) { (it * 7).toByte() }
        val signature = ByteArray(256) { it.toByte() }
        val expected = bytes(0x00, 0x88, 0x00, 0x00, 0x00, 0x00, 0x53) + digestInfo + bytes(0x00, 0x00)
        transport.expect(expected, signature, 0x9000)
        assertContentEquals(signature, card.internalAuthenticate(digestInfo).throwIfError())
        transport.assertExhausted()
    }

    @Test
    fun `internalAuthenticate maps a failing status word to CardStatusError`() {
        transport.expect(bytes(0x00, 0x88, 0x00, 0x00, 0x00, 0x00, 0x01, 0xAA, 0x00, 0x00), 0x6982)
        assertEquals(CardStatusError(0x6982).err(), card.internalAuthenticate(bytes(0xAA)))
    }

    private val forgetPin = bytes(0x00, 0x20, 0xFF, 0x82)
    private val isVerified = bytes(0x00, 0x20, 0x00, 0x82)

    @Test
    fun `lock sends VERIFY with P1 FF and no data, and asks whether that helped`() {
        for (locked in listOf(0x63C3, 0x6982)) {
            transport.expect(forgetPin, 0x9000)
            transport.expect(isVerified, locked)
            assertEquals(Unit.ok(), card.lock())
            transport.assertExhausted()
        }
        assertFalse(transport.resetsOnClose)
    }

    @Test
    fun `a card that refuses to be locked is reset when it is closed`() {
        transport.expect(forgetPin, 0x6A86)
        assertEquals(Unit.ok(), card.lock())
        transport.assertExhausted()
        assertTrue(transport.resetsOnClose)
    }

    @Test
    fun `a card that is still unlocked, or doesn't say, is reset when it is closed`() {
        for (status in listOf(0x9000, 0x6700)) {
            val transport = ScriptedTransport()
            transport.expect(forgetPin, 0x9000)
            transport.expect(isVerified, status)
            assertEquals(Unit.ok(), OpenPgpCard(transport).lock())
            transport.assertExhausted()
            assertTrue(transport.resetsOnClose)
        }
    }

    @Test
    fun `losing the card while locking it is an error`() {
        val removed = CardUnavailable(CardUnavailableReason.REMOVED).err()
        transport.expect(forgetPin, removed)
        assertEquals(removed, card.lock())
        transport.expect(forgetPin, 0x9000)
        transport.expect(isVerified, removed)
        assertEquals(removed, card.lock())
    }

    @Test
    fun `after locking, deciphering needs the PIN again`() {
        val key = TestKeys.rsa(bits = TEST_KEY_BITS, withAuthenticationSubkey = false)
        val card = OpenPgpCard(SoftwareOpenPgpCard(key))
        // Well-formed for the card, but not encrypted to it, so an unlocked card answers 6A80 and a locked one 6982.
        val cryptogram = ByteArray(TEST_KEY_BITS / 8 + 1)
        card.verifyPin(Pin("123456".toCharArray()), PinReference.USER).throwIfError()
        assertEquals(CardStatusError(0x6A80).err(), card.decipher(cryptogram))

        card.lock().throwIfError()

        assertEquals(CardStatusError(0x6982).err(), card.decipher(cryptogram))
        assertEquals(3, card.info().throwIfError().userPinRetriesLeft)
    }
}
