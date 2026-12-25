package no.rosbach.pass.git.ssh

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.errors.NoAuthenticationKey
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.UnsupportedCardKey
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.map
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardInfo
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import no.rosbach.pass.crypto.card.RsaPublicKey
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardSshSignerTest {
    private val card = SoftwareOpenPgpCard(testKey)
    private val connector = SimCardConnector(card)
    private val pins = FixedPinProvider("123456")
    private val session = CardSession(connector, pins)
    private val data = "data to sign".encodeToByteArray()

    private class FixedPinProvider(private val pin: String) : PinProvider {
        val requests = mutableListOf<PinRequest>()

        override suspend fun requestPin(request: PinRequest): Pin {
            requests += request
            return Pin(pin.toCharArray())
        }
    }

    /** A connector to [card] where [change] may replace the answer to a command, given its INS byte. */
    private fun changing(change: (Int, ResponseApdu) -> ResponseApdu) = CardConnector {
        connector.open().map { transport ->
            object : CardTransport by transport {
                override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> =
                    transport.transmit(apdu).map { change(apdu[1].toInt() and 0xFF, it) }
            }
        }
    }

    private fun sessionSigning(signature: ByteArray) = CardSession(
        changing { ins, response -> if (ins == INTERNAL_AUTHENTICATE) ResponseApdu(signature, 0x9000) else response },
        pins,
    )

    private suspend fun identity() = CardSshIdentity.read(session).throwIfError()

    private suspend fun cardKey(): Pair<CardInfo, RsaPublicKey> =
        session.withCard { card, info -> info to card.readAuthenticationKey().throwIfError() }.throwIfError()

    private fun verifyCommands() = card.transmitted.count { it[1] == 0x20.toByte() }

    @Test
    fun `the signature verifies with the public key`() = runBlocking {
        val signer = CardSshSigner(session, identity())
        val [_, key] = cardKey()
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(key.modulus, key.exponent))
        val jcaNames = mapOf(
            SshSignatureAlgorithm.RSA_SHA2_512 to "SHA512withRSA",
            SshSignatureAlgorithm.RSA_SHA2_256 to "SHA256withRSA",
        )

        assertEquals(SshPublicKey.rsa(key.modulus, key.exponent), signer.publicKey)
        for (algorithm in SshSignatureAlgorithm.entries) {
            val signature = signer.sign(data, algorithm).throwIfError()

            val verifier = Signature.getInstance(jcaNames.getValue(algorithm))
            verifier.initVerify(publicKey)
            verifier.update(data)
            assertTrue(verifier.verify(signature), algorithm.sshName)
        }
        assertEquals(List(2) { PinPurpose.AUTHENTICATE }, pins.requests.map { it.purpose })
    }

    @Test
    fun `each signature asks whether the user may be asked for the PIN`() = runBlocking {
        var mayPrompt = true
        val signer = CardSshSigner(session, identity()) { mayPrompt }

        for (may in listOf(true, false, true)) {
            mayPrompt = may
            val _ = signer.sign(data, SshSignatureAlgorithm.RSA_SHA2_512).throwIfError()
        }

        assertEquals(listOf(false, true, false), pins.requests.map { it.cachedOnly })
    }

    @Test
    fun `a signature without its leading zeros is padded to the modulus length`() = runBlocking {
        val short = ByteArray(254) { 0x55 }

        val signature = CardSshSigner(sessionSigning(short), identity())
            .sign(data, SshSignatureAlgorithm.RSA_SHA2_512).throwIfError()

        assertContentEquals(byteArrayOf(0, 0) + short, signature)
    }

    @Test
    fun `an empty or too long signature is MalformedCardData`() = runBlocking {
        for (size in listOf(0, 257)) {
            val signer = CardSshSigner(sessionSigning(ByteArray(size)), identity())

            val result = signer.sign(data, SshSignatureAlgorithm.RSA_SHA2_512)

            assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(result).error, "$size bytes")
        }
    }

    @Test
    fun `reading the identity needs no PIN`() = runBlocking {
        val identity = identity()

        assertTrue(pins.requests.isEmpty())
        assertEquals(0, verifyCommands())
        assertEquals(cardKey().first.authenticationFingerprint, identity.fingerprint)
        assertNotEquals(testKey.primaryFingerprint, identity.fingerprint)
        assertNotEquals(testKey.encryptionKeyId, identity.fingerprint.hex.takeLast(16).hexToLong())
    }

    @Test
    fun `another card is NoMatchingKey before the PIN is sent`() = runBlocking {
        val identity = identity()
        val otherCard = SoftwareOpenPgpCard(TestKeys.rsa())
        connector.card = otherCard
        val otherIdentity = identity()

        val result = CardSshSigner(session, identity).sign(data, SshSignatureAlgorithm.RSA_SHA2_512)

        val expected = NoMatchingKey(
            listOf(identity.fingerprint.hex.takeLast(16)),
            otherIdentity.fingerprint.hex.takeLast(16),
        )
        assertEquals(expected.err(), result)
        assertTrue(otherCard.transmitted.none { it[1] == 0x20.toByte() }, "no PIN may be sent")
    }

    @Test
    fun `a remembered PIN isn't sent to another card with the same key`() = runBlocking {
        val cached = CardSession(connector, CachingPinProvider(pins, PinCachePolicy.UntilCleared))
        var mayPrompt = true
        val signer = CardSshSigner(cached, identity()) { mayPrompt }
        val _ = signer.sign(data, SshSignatureAlgorithm.RSA_SHA2_512).throwIfError()
        val otherCard = SoftwareOpenPgpCard(testKey, pin = "654321", serial = "0000BEEF")
        connector.card = otherCard
        mayPrompt = false

        assertEquals(PinEntryCancelled.err(), signer.sign(data, SshSignatureAlgorithm.RSA_SHA2_512))

        assertEquals(1, pins.requests.size)
        assertTrue(otherCard.transmitted.none { it[1] == 0x20.toByte() }, "no PIN may be sent")
        assertEquals(3, otherCard.userPinRetriesLeft)
    }

    @Test
    fun `card errors are passed on`() = runBlocking {
        val signer = CardSshSigner(CardSession(connector, FixedPinProvider("654321")), identity())
        assertEquals(WrongPin(2).err(), signer.sign(data, SshSignatureAlgorithm.RSA_SHA2_512))

        connector.card = null
        val noCard = CardUnavailable(CardUnavailableReason.NO_CARD).err()
        assertEquals(noCard, signer.sign(data, SshSignatureAlgorithm.RSA_SHA2_512))
        assertEquals(noCard, CardSshIdentity.read(session))
    }

    @Test
    fun `a key without an authentication subkey is NoAuthenticationKey`() = runBlocking {
        val withoutKey = SoftwareOpenPgpCard(TestKeys.rsa(withAuthenticationSubkey = false))
        connector.card = withoutKey

        assertEquals(NoAuthenticationKey.err(), CardSshIdentity.read(session))
        assertTrue(withoutKey.transmitted.none { it[1] == READ_KEY.toByte() }, "there is no key to read")
    }

    @Test
    fun `an authentication key that is not RSA is UnsupportedCardKey`() = runBlocking {
        val eddsa = changing { ins, response ->
            if (ins == GET_DATA) ResponseApdu(response.data.withEdDsaAuthenticationKey(), response.sw) else response
        }

        val result = CardSshIdentity.read(CardSession(eddsa, pins))

        assertIs<UnsupportedCardKey>(assertIs<Outcome.Err<*>>(result).error)
        assertTrue(card.transmitted.none { it[1] == READ_KEY.toByte() }, "the key must not be read")
    }

    @Test
    fun `a zero modulus is MalformedCardData`(): Unit = runBlocking {
        val zeroKey = "7f490781010082020003".hexToByteArray()
        val broken = changing { ins, response -> if (ins == READ_KEY) ResponseApdu(zeroKey, 0x9000) else response }

        val result = CardSshIdentity.read(CardSession(broken, pins))

        assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(result).error)
    }

    @Test
    fun `identity survives toLine and parse`() = runBlocking {
        val identity = identity()

        assertEquals("ssh-rsa ${identity.publicKey.base64} openpgp:${identity.fingerprint.hex}", identity.toLine())
        assertEquals(identity, CardSshIdentity.parse(identity.toLine()))
    }

    @Test
    fun `parse of anything else is null`() = runBlocking {
        val line = identity().toLine()
        val [type, key, comment] = line.split(' ')
        val ed25519 = "AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val others = listOf(
            "",
            "$type $key",
            "$type $key ${comment.removePrefix("openpgp:")}",
            "$type $key ${comment.dropLast(2)}",
            "$type $key ${comment.lowercase()}",
            "$type $key $comment more",
            "$type  $key $comment",
            "$type ${key.drop(4)} $comment",
            "$type ${key.dropLast(4)} $comment",
            "$type ${key}AAAA $comment",
            "$type $ed25519 $comment",
            "ssh-ed25519 $ed25519 $comment",
            "ssh-ed25519 $key $comment",
        )
        for (other in others) assertNull(CardSshIdentity.parse(other), other)
    }

    private companion object {
        const val READ_KEY = 0x47
        const val INTERNAL_AUTHENTICATE = 0x88
        const val GET_DATA = 0xCA

        val testKey = TestKeys.rsa()

        /** Changes the algorithm in the authentication key's attributes (`C3`) from RSA to EdDSA. */
        fun ByteArray.withEdDsaAuthenticationKey(): ByteArray {
            val hex = toHexString()
            check("c30601" in hex) { "No RSA attributes" }
            return hex.replaceFirst("c30601", "c30616").hexToByteArray()
        }
    }
}
