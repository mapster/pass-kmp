package no.rosbach.pass.cardsim

import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.OpenPgpCard
import no.rosbach.pass.crypto.card.PinReference
import no.rosbach.pass.crypto.card.RsaPublicKey
import no.rosbach.pass.crypto.pin.Pin
import org.bouncycastle.crypto.encodings.PKCS1Encoding
import org.bouncycastle.crypto.engines.RSAEngine
import org.bouncycastle.crypto.params.ParametersWithRandom
import org.bouncycastle.crypto.params.RSAKeyParameters
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyConverter
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class SoftwareOpenPgpCardTest {
    private val sim = SoftwareOpenPgpCard(sharedKey)
    private val card = OpenPgpCard(sim)

    private fun verify(pin: String) = card.verifyPin(Pin(pin.toCharArray()), PinReference.USER)

    @Test
    fun `info reports the key and the PIN retries`() {
        card.select().throwIfError()
        val info = card.info().throwIfError()

        assertEquals("0000ABCD", info.serial)
        assertEquals(Fingerprint.of(sharedKey.encryptionKey().fingerprint), info.decryptionFingerprint)
        assertEquals(sharedKey.encryptionKeyId, info.decryptionKeyId)
        assertEquals(Fingerprint.of(sharedKey.authenticationKey().fingerprint), info.authenticationFingerprint)
        assertEquals(sharedKey.authenticationKey().keyID, info.authenticationKeyId)
        assertEquals(2048, info.decryptionRsaModulusBits)
        assertEquals(2048, info.authenticationRsaModulusBits)
        assertEquals(3, info.userPinRetriesLeft)
    }

    @Test
    fun `wrong PINs count down until the PIN is blocked`() {
        assertEquals(WrongPin(2).err(), verify("000000"))
        assertEquals(WrongPin(1).err(), verify("000000"))
        assertEquals(WrongPin(0).err(), verify("000000"))
        assertEquals(PinBlocked.err(), verify("123456"))
        assertEquals(0, card.info().throwIfError().userPinRetriesLeft)
    }

    @Test
    fun `a PIN under six bytes is refused without costing an attempt`() {
        val sim = SoftwareOpenPgpCard(sharedKey)
        val response = sim.transmit("0020008204".hexToByteArray() + "1234".encodeToByteArray()).throwIfError()
        assertEquals(0x6A80, response.sw)
        assertEquals(3, sim.userPinRetriesLeft)
    }

    @Test
    fun `VERIFY without data tells whether the PIN was verified`() {
        fun ask() = sim.transmit("00200082".hexToByteArray()).throwIfError().sw
        assertEquals(0x63C3, ask())
        verify("123456").throwIfError()
        assertEquals(0x9000, ask())
        assertEquals(3, sim.userPinRetriesLeft)
    }

    @Test
    fun `an old card ignores being told to forget the PIN, but not a reset`() {
        val old = SoftwareOpenPgpCard(sharedKey, forgetsPin = false)
        OpenPgpCard(old).verifyPin(Pin("123456".toCharArray()), PinReference.USER).throwIfError()
        assertEquals(0x9000, old.transmit("0020ff82".hexToByteArray()).throwIfError().sw)
        assertEquals(0x9000, old.transmit("00200082".hexToByteArray()).throwIfError().sw)

        OpenPgpCard(old).lock().throwIfError()
        old.close()
        assertEquals(1, old.resets)
        old.close()
        assertEquals(1, old.resets)
    }

    @Test
    fun `a wrong PIN is answered with 6982, or with 63Cx on request`() {
        fun wrongPinStatus(sim: SoftwareOpenPgpCard) =
            sim.transmit("0020008206".hexToByteArray() + "000000".encodeToByteArray()).throwIfError().sw

        assertEquals(0x6982, wrongPinStatus(SoftwareOpenPgpCard(sharedKey)))
        assertEquals(0x63C2, wrongPinStatus(SoftwareOpenPgpCard(sharedKey, wrongPinReportsRetries = true)))
    }

    @Test
    fun `the KDF data object is absent unless given`() {
        val getKdf = byteArrayOf(0x00, 0xCA.toByte(), 0x00, 0xF9.toByte(), 0x00)
        val kdfDo = byteArrayOf(0x81.toByte(), 0x01, 0x03)

        assertEquals(0x6A88, sim.transmit(getKdf).throwIfError().sw)
        val response = SoftwareOpenPgpCard(sharedKey, kdfDo = kdfDo).transmit(getKdf).throwIfError()
        assertEquals(0x9000, response.sw)
        assertContentEquals(kdfDo, response.data)
    }

    @Test
    fun `correct PIN resets the retries`() {
        assertEquals(WrongPin(2).err(), verify("000000"))
        assertEquals(2, card.info().throwIfError().userPinRetriesLeft)
        assertEquals(Unit.ok(), verify("123456"))
        assertEquals(3, card.info().throwIfError().userPinRetriesLeft)
    }

    @Test
    fun `decipher without VERIFY is refused`() {
        assertEquals(CardStatusError(0x6982).err(), card.decipher(encryptForCard(byteArrayOf(1, 2, 3))))
    }

    @Test
    fun `decipher after VERIFY returns the plaintext`() {
        val message = ByteArray(35) { it.toByte() }
        verify("123456").throwIfError()
        assertContentEquals(message, card.decipher(encryptForCard(message)).throwIfError())
    }

    @Test
    fun `decipher of a malformed cryptogram is refused`() {
        verify("123456").throwIfError()
        assertEquals(CardStatusError(0x6A80).err(), card.decipher(ByteArray(10)))
        assertEquals(CardStatusError(0x6A80).err(), card.decipher(ByteArray(257)))
        assertEquals(CardStatusError(0x6A80).err(), card.decipher(byteArrayOf(0) + ByteArray(256) { -1 }))
    }

    @Test
    fun `the authentication key is readable without a PIN`() {
        val public = BcPGPKeyConverter().getPublicKey(sharedKey.authenticationKey()) as RSAKeyParameters

        assertEquals(RsaPublicKey(public.modulus, public.exponent).ok(), card.readAuthenticationKey())
        // 81 reads the public key; 80 would generate a new key.
        assertEquals("00478100", sim.transmitted.single().copyOf(4).toHexString())
    }

    @Test
    fun `INTERNAL AUTHENTICATE without VERIFY is refused`() {
        assertEquals(CardStatusError(0x6982).err(), card.internalAuthenticate(sha512DigestInfo(byteArrayOf(1))))
    }

    @Test
    fun `INTERNAL AUTHENTICATE after VERIFY makes a PKCS 1 signature`() {
        val message = "example".encodeToByteArray()
        verify("123456").throwIfError()

        val signature = card.internalAuthenticate(sha512DigestInfo(message)).throwIfError()

        val public = BcPGPKeyConverter().getPublicKey(sharedKey.authenticationKey()) as RSAKeyParameters
        val verifier = Signature.getInstance("SHA512withRSA")
        verifier.initVerify(
            KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(public.modulus, public.exponent)),
        )
        verifier.update(message)
        assertTrue(verifier.verify(signature))
    }

    @Test
    fun `INTERNAL AUTHENTICATE of more than 40 percent of the modulus is refused`() {
        verify("123456").throwIfError()
        // 40 % of 256 bytes is 102.4.
        assertEquals(256, card.internalAuthenticate(ByteArray(102)).throwIfError().size)
        assertEquals(CardStatusError(0x6A80).err(), card.internalAuthenticate(ByteArray(103)))
    }

    @Test
    fun `a card without an authentication key answers 6A88`() {
        val key = TestKeys.rsa(bits = 1024, withAuthenticationSubkey = false)
        val card = OpenPgpCard(SoftwareOpenPgpCard(key))
        card.verifyPin(Pin("123456".toCharArray()), PinReference.USER).throwIfError()

        assertNull(card.info().throwIfError().authenticationKeyId)
        assertEquals(CardStatusError(0x6A88).err(), card.readAuthenticationKey())
        assertEquals(CardStatusError(0x6A88).err(), card.internalAuthenticate(sha512DigestInfo(byteArrayOf(1))))
    }

    @Test
    fun `a failed VERIFY and closing both revoke access`() {
        val cryptogram = encryptForCard(byteArrayOf(1))
        val refused = CardStatusError(0x6982).err()

        verify("123456").throwIfError()
        assertEquals(WrongPin(2).err(), verify("000000"))
        assertEquals(refused, card.decipher(cryptogram))

        verify("123456").throwIfError()
        sim.close()
        assertTrue(sim.closed)
        assertSame(sim, SimCardConnector(sim).open().throwIfError())
        assertFalse(sim.closed)
        assertEquals(refused, card.decipher(cryptogram))
    }

    @Test
    fun `removed card is unavailable`() {
        verify("123456").throwIfError()
        sim.removed = true
        assertEquals(CardUnavailable(CardUnavailableReason.REMOVED).err(), card.select())
        sim.removed = false
        assertEquals(CardStatusError(0x6982).err(), card.decipher(encryptForCard(byteArrayOf(1))))
    }

    @Test
    fun `connector without a card reports NO_CARD`() {
        assertEquals(CardUnavailable(CardUnavailableReason.NO_CARD).err(), SimCardConnector(null).open())
    }

    @Test
    fun `transmitted keeps a copy of each APDU`() {
        card.select().throwIfError()
        verify("123456").throwIfError()
        assertEquals(2, sim.transmitted.size)
        assertContentEquals(byteArrayOf(0x00, 0x20, 0x00, 0x82.toByte(), 6) + "123456".encodeToByteArray(), sim.transmitted[1])
    }

    @Test
    fun `key can be created already expired`() {
        val created = Instant.fromEpochSeconds((Clock.System.now() - 400.days).epochSeconds)
        val key = TestKeys.rsa(keyCreated = created, encryptionExpiresAfter = 30.days, withAuthenticationSubkey = false)

        val binding = key.bindings().single()
        assertEquals(created.epochSeconds, key.encryptionKey().creationTime.time / 1000)
        assertEquals(created.epochSeconds, binding.creationTime.time / 1000)
        assertEquals(30.days.inWholeSeconds, binding.hashedSubPackets.keyExpirationTime)
        assertNull(OpenPgpCard(SoftwareOpenPgpCard(key)).info().throwIfError().authenticationFingerprint)
    }

    @Test
    fun `renewed adds a newer binding signature`() {
        val signedAt = Clock.System.now()
        val renewed = TestKeys.renewed(sharedKey, newEncryptionExpiresAfter = 700.days, signedAt = signedAt)

        assertEquals(1, sharedKey.bindings().size)
        assertEquals(sharedKey.primaryFingerprint, renewed.primaryFingerprint)
        assertEquals(sharedKey.encryptionKeyId, renewed.encryptionKeyId)
        for (key in listOf(renewed, TestKey.loadSecret(renewed.secretArmored()))) {
            val bindings = key.bindings()
            assertEquals(2, bindings.size)
            val newest = bindings.maxBy { it.creationTime }
            assertEquals(signedAt.epochSeconds, newest.creationTime.time / 1000)
            assertEquals(700.days.inWholeSeconds, newest.hashedSubPackets.keyExpirationTime)
        }
    }

    @Test
    fun `revoked encryption subkey carries a valid revocation`() {
        val key = TestKeys.rsa(encryptionExpiresAfter = null, revokeEncryption = true, withAuthenticationSubkey = false)
        assertEquals(0, key.bindings().single().hashedSubPackets.keyExpirationTime)
        assertEquals(1, key.verified(PGPSignature.SUBKEY_REVOCATION).size)
    }

    @Test
    fun `armored secret key round-trips`() {
        val loaded = TestKey.loadSecret(sharedKey.secretArmored())
        assertEquals(sharedKey.primaryFingerprint, loaded.primaryFingerprint)
        assertEquals(sharedKey.encryptionKeyId, loaded.encryptionKeyId)
        assertContentEquals(sharedKey.publicRing.encoded, loaded.publicRing.encoded)
        assertTrue(sharedKey.publicArmored().decodeToString().startsWith("-----BEGIN PGP PUBLIC KEY BLOCK-----"))
    }

    private fun TestKey.encryptionKey(): PGPPublicKey = publicRing.getPublicKey(encryptionKeyId)

    /** The ring holds the primary key, the encryption subkey and the authentication subkey, in that order. */
    private fun TestKey.authenticationKey(): PGPPublicKey = publicRing.publicKeys.asSequence().last()

    /** The DER prefix of a SHA-512 `DigestInfo` (RFC 8017, section 9.2), and the hash of [message]. */
    private fun sha512DigestInfo(message: ByteArray): ByteArray =
        "3051300d060960864801650304020305000440".hexToByteArray() +
            MessageDigest.getInstance("SHA-512").digest(message)

    private fun TestKey.bindings(): List<PGPSignature> = verified(PGPSignature.SUBKEY_BINDING)

    /** The encryption subkey's signatures of [type], each checked against the primary key. */
    private fun TestKey.verified(type: Int): List<PGPSignature> =
        encryptionKey().getSignaturesOfType(type).asSequence().toList().onEach {
            it.init(BcPGPContentVerifierBuilderProvider(), publicRing.publicKey)
            assertTrue(it.verifyCertification(publicRing.publicKey, encryptionKey()))
        }

    /** RSA-encrypts [message] to the card's key, as the `00 || ciphertext` that PSO:DECIPHER takes. */
    private fun encryptForCard(message: ByteArray): ByteArray {
        val engine = PKCS1Encoding(RSAEngine())
        engine.init(true, ParametersWithRandom(BcPGPKeyConverter().getPublicKey(sharedKey.encryptionKey()), SecureRandom()))
        return byteArrayOf(0) + engine.processBlock(message, 0, message.size)
    }

    private companion object {
        /** Shared because generating RSA keys is slow. */
        val sharedKey: TestKey by lazy { TestKeys.rsa() }
    }
}
