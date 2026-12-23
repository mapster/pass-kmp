package no.rosbach.pass.crypto

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.IntegrityCheckFailed
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.NotIntegrityProtected
import no.rosbach.pass.core.errors.UnsupportedMessage
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.BCPGInputStream
import org.bouncycastle.bcpg.BCPGOutputStream
import org.bouncycastle.bcpg.CompressionAlgorithmTags
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyEncSessionPacket
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.openpgp.PGPCompressedDataGenerator
import org.bouncycastle.openpgp.PGPEncryptedDataGenerator
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPLiteralDataGenerator
import org.bouncycastle.openpgp.operator.PGPDataEncryptorBuilder
import org.bouncycastle.openpgp.operator.PGPKeyEncryptionMethodGenerator
import org.bouncycastle.openpgp.operator.bc.BcPBEKeyEncryptionMethodGenerator
import org.bouncycastle.openpgp.operator.bc.BcPGPDataEncryptorBuilder
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyKeyEncryptionMethodGenerator
import java.io.ByteArrayOutputStream
import java.util.Date
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PassDecryptorTest {
    private val card = SoftwareOpenPgpCard(testKey)
    private var pinRequests = 0
    private val pins = CachingPinProvider(
        object : PinProvider {
            override suspend fun requestPin(request: PinRequest): Pin {
                pinRequests++
                return Pin("123456".toCharArray())
            }
        },
        PinCachePolicy.UntilCleared,
    )
    private val decryptor = PassDecryptor(CardSession(SimCardConnector(card), pins))
    private val plaintext = "example-password\nlogin: test\nnotes: ${"x".repeat(100)}\n".encodeToByteArray()

    private fun encrypt(vararg keys: TestKey, content: ByteArray = plaintext): ByteArray =
        PassEncryptor(
            PublicKeyring.of(*keys.map { it.publicRing }.toTypedArray()),
            keys.map { it.primaryFingerprint }.toSet(),
        ).encrypt(Plaintext(content), keys.map { it.recipient }, allowExpired = false).throwIfError().bytes

    private fun decrypt(message: ByteArray, allowUnprotected: Boolean = false) =
        runBlocking { decryptor.decrypt(Ciphertext(message), allowUnprotected) }

    private fun assertDecrypts(message: ByteArray, allowUnprotected: Boolean = false, expected: ByteArray = plaintext) =
        assertContentEquals(expected, decrypt(message, allowUnprotected).throwIfError().bytes)

    private fun decryptWithLimit(message: ByteArray, maxContentBytes: Int) = runBlocking {
        PassDecryptor(CardSession(SimCardConnector(card), pins), maxContentBytes).decrypt(Ciphertext(message))
    }

    private fun assertCardUntouched() {
        assertEquals(0, pinRequests)
        assertTrue(card.transmitted.isEmpty())
    }

    private fun literal(content: ByteArray = plaintext): ByteArray {
        val out = ByteArrayOutputStream()
        PGPLiteralDataGenerator().open(out, PGPLiteralData.BINARY, "", content.size.toLong(), Date())
            .use { it.write(content) }
        return out.toByteArray()
    }

    private fun compressed(packets: ByteArray, algorithm: Int = CompressionAlgorithmTags.ZIP): ByteArray {
        val out = ByteArrayOutputStream()
        PGPCompressedDataGenerator(algorithm).open(out).use { it.write(packets) }
        return out.toByteArray()
    }

    /** Encrypts [packets], normally a literal data packet, without going through [PassEncryptor]. */
    private fun message(
        packets: ByteArray = literal(),
        integrity: Boolean = true,
        algorithm: Int = SymmetricKeyAlgorithmTags.AES_256,
        methods: List<PGPKeyEncryptionMethodGenerator> = listOf(methodFor(testKey)),
    ): ByteArray {
        val cipher = BcPGPDataEncryptorBuilder(algorithm).setWithIntegrityPacket(integrity)
        val generator = PGPEncryptedDataGenerator(cipher)
        methods.forEach(generator::addMethod)
        val out = ByteArrayOutputStream()
        generator.open(out, packets.size.toLong()).use { it.write(packets) }
        return out.toByteArray()
    }

    private fun methodFor(key: TestKey) =
        BcPublicKeyKeyEncryptionMethodGenerator(key.publicRing.getPublicKey(key.encryptionKeyId))

    private fun hiddenMethodFor(key: TestKey) = methodFor(key).setUseWildcardRecipient(true)

    @Test
    fun `encrypted entries decrypt to the same bytes`() {
        for (content in listOf(plaintext, ByteArray(0), ByteArray(50_000) { it.toByte() })) {
            assertDecrypts(encrypt(testKey, content = content), expected = content)
        }
    }

    @Test
    fun `the card's key can be the second recipient`() = assertDecrypts(encrypt(otherKey, testKey))

    @Test
    fun `armored messages decrypt`() {
        val armored = ByteArrayOutputStream()
        ArmoredOutputStream(armored).use { it.write(encrypt(testKey)) }

        assertDecrypts(armored.toByteArray())
    }

    @Test
    fun `corrupt armor is MalformedMessage before the card is used`() {
        val armored = ByteArrayOutputStream()
        ArmoredOutputStream(armored).use { it.write(encrypt(testKey)) }
        val lines = armored.toByteArray().decodeToString().lines().toMutableList()
        val checksum = lines.indexOfFirst { it.startsWith("=") }
        lines[checksum] = if (lines[checksum] == "=AAAA") "=BBBB" else "=AAAA"

        val message = lines.joinToString("\n").encodeToByteArray()
        assertIs<MalformedMessage>(assertIs<Outcome.Err<*>>(decrypt(message)).error)
        assertCardUntouched()
    }

    @Test
    fun `compressed messages decrypt`() {
        for (algorithm in listOf(CompressionAlgorithmTags.ZIP, CompressionAlgorithmTags.ZLIB)) {
            assertDecrypts(message(compressed(literal(), algorithm)))
        }
    }

    @Test
    fun `content larger than the limit is UnsupportedMessage`() {
        val tooLarge = UnsupportedMessage("Content is larger than the limit").err()

        assertEquals(tooLarge, decryptWithLimit(message(literal(ByteArray(1001))), 1000))
        val expanding = message(compressed(literal(ByteArray(1_000_000))))
        assertTrue(expanding.size < 10_000)
        assertEquals(tooLarge, decryptWithLimit(expanding, 10_000))
    }

    @Test
    fun `content of exactly the limit decrypts`() {
        val content = ByteArray(1000) { it.toByte() }

        for (packets in listOf(literal(content), compressed(literal(content)))) {
            assertContentEquals(content, decryptWithLimit(message(packets), 1000).throwIfError().bytes)
        }
    }

    @Test
    fun `a failed integrity check comes before the limit`() {
        val message = message(literal(ByteArray(1001)))
        message[message.size - 30] = (message[message.size - 30].toInt() xor 1).toByte()

        assertEquals(IntegrityCheckFailed.err(), decryptWithLimit(message, 1000))
    }

    @Test
    fun `compressed packets other than content are refused without being read`() {
        // Bouncy Castle collects consecutive signature packets in memory. The truncated one here fails if it's read.
        val truncatedSignature = byteArrayOf(0xC2.toByte(), 100, 4)
        val signatures = message(compressed(truncatedSignature))

        assertIs<UnsupportedMessage>(assertIs<Outcome.Err<*>>(decrypt(signatures)).error)
    }

    @Test
    fun `hidden recipients decrypt, wherever the card's key is`() {
        assertDecrypts(message(methods = listOf(hiddenMethodFor(testKey))))
        assertDecrypts(message(methods = listOf(hiddenMethodFor(otherKey), hiddenMethodFor(testKey))))
        assertDecrypts(message(methods = listOf(methodFor(otherKey), hiddenMethodFor(testKey))))
    }

    @Test
    fun `a flipped byte fails the integrity check, even when unprotected messages are allowed`() {
        val message = encrypt(testKey)
        message[message.size - 30] = (message[message.size - 30].toInt() xor 1).toByte()

        assertEquals(IntegrityCheckFailed.err(), decrypt(message))
        assertEquals(IntegrityCheckFailed.err(), decrypt(message, allowUnprotected = true))
    }

    @Test
    fun `a flipped byte anywhere in the encrypted body fails the integrity check`() {
        val original = encrypt(testKey)
        val packets = BCPGInputStream(original.inputStream())
        packets.readPacket()
        // The body follows the PKESK, a header with a one or two byte length, and the version.
        val bodyStart = original.size - (packets.available() - 4)

        for (i in bodyStart until original.size) {
            val message = original.copyOf()
            message[i] = (message[i].toInt() xor 0x40).toByte()
            assertEquals(IntegrityCheckFailed.err(), decrypt(message), "byte $i of ${original.size}")
        }
    }

    @Test
    fun `a truncated message is an error`() {
        val message = encrypt(testKey)

        for (cut in listOf(1, 22, 60)) {
            assertIs<MalformedMessage>(assertIs<Outcome.Err<*>>(decrypt(message.copyOf(message.size - cut))).error)
        }
    }

    @Test
    fun `an unprotected message is refused before the card is used, unless allowed`() {
        val message = message(integrity = false)

        assertEquals(false.ok(), decryptor.isIntegrityProtected(Ciphertext(message)))
        assertEquals(NotIntegrityProtected.err(), decrypt(message))
        assertCardUntouched()
        assertDecrypts(message, allowUnprotected = true)
    }

    @Test
    fun `encrypted entries are integrity protected`() {
        assertEquals(true.ok(), decryptor.isIntegrityProtected(Ciphertext(encrypt(testKey))))
        assertCardUntouched()
    }

    @Test
    fun `garbage is MalformedMessage`() {
        val inputs = listOf(ByteArray(0), "not a message".encodeToByteArray(), ByteArray(64) { -1 }, literal())
        for (input in inputs) {
            val integrity = decryptor.isIntegrityProtected(Ciphertext(input))
            assertIs<MalformedMessage>(assertIs<Outcome.Err<*>>(integrity).error)
            assertIs<MalformedMessage>(assertIs<Outcome.Err<*>>(decrypt(input)).error)
        }
        assertCardUntouched()
    }

    @Test
    fun `random and corrupted packets give an error value, never an exception`() {
        // Random bytes can start with a valid packet header, so the kind of error varies.
        val random = Random(42)
        repeat(500) { assertIs<Outcome.Err<*>>(decrypt(ByteArray(80).also(random::nextBytes))) }

        val message = encrypt(testKey)
        for (i in 0 until 160) {
            val corrupted = message.copyOf().also { it[i] = random.nextInt().toByte() }
            when (val result = decrypt(corrupted)) {
                is Outcome.Err -> Unit
                // The byte may be unchanged, or not matter, such as the algorithm RSA encrypt-only.
                is Outcome.Ok -> assertContentEquals(plaintext, result.value.bytes)
            }
        }
    }

    @Test
    fun `decrypted content that isn't a message is MalformedMessage without the content`() {
        val error = assertIs<Outcome.Err<*>>(decrypt(message("secret".encodeToByteArray()))).error

        assertFalse("secret" in assertIs<MalformedMessage>(error).detail)
    }

    @Test
    fun `a message to another key is NoMatchingKey`() {
        assertEquals(
            NoMatchingKey(listOf(otherKey.encryptionHexId), testKey.encryptionHexId).err(),
            decrypt(encrypt(otherKey)),
        )
    }

    @Test
    fun `a message with only a password is UnsupportedMessage`() {
        val digest = BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA256)
        val message = message(methods = listOf(BcPBEKeyEncryptionMethodGenerator("example".toCharArray(), digest)))

        assertIs<UnsupportedMessage>(assertIs<Outcome.Err<*>>(decrypt(message)).error)
        assertCardUntouched()
    }

    @Test
    fun `a cipher other than AES is UnsupportedMessage`() {
        val message = message(algorithm = SymmetricKeyAlgorithmTags.CAST5)

        assertIs<UnsupportedMessage>(assertIs<Outcome.Err<*>>(decrypt(message)).error)
    }

    @Test
    fun `a session key for the null cipher never bypasses decryption`() {
        // Bouncy Castle would return the body of such a message as is.
        val aes = BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256)
        val nullCipher = object : PGPDataEncryptorBuilder by aes {
            override fun getAlgorithm() = SymmetricKeyAlgorithmTags.NULL
        }
        val sessionKeyPacket = methodFor(testKey).generate(nullCipher, ByteArray(32))
        val out = ByteArrayOutputStream()
        BCPGOutputStream(out).use { it.writePacket(sessionKeyPacket) }
        val packets = byteArrayOf(1) + literal()
        val length = byteArrayOf(0xFF.toByte(), 0, 0, (packets.size shr 8).toByte(), packets.size.toByte())
        val header = byteArrayOf(0xD2.toByte()) + length

        assertIs<UnsupportedMessage>(assertIs<Outcome.Err<*>>(decrypt(out.toByteArray() + header + packets)).error)
    }

    @Test
    fun `losing the card during decryption is REMOVED`() {
        val removedOnDecipher = SimCardConnector(card)
        val session = CardSession({
            when (val opened = removedOnDecipher.open()) {
                is Outcome.Err -> opened
                is Outcome.Ok -> object : CardTransport by opened.value {
                    override fun transmit(apdu: ByteArray) =
                        opened.value.also { if (apdu[1] == 0x2A.toByte()) card.removed = true }.transmit(apdu)
                }.ok()
            }
        }, pins)

        val result = runBlocking { PassDecryptor(session).decrypt(Ciphertext(encrypt(testKey))) }

        assertEquals(CardUnavailable(CardUnavailableReason.REMOVED).err(), result)
        assertTrue(card.closed)
    }

    @Test
    fun `a session key ciphertext with a leading zero byte decrypts`() {
        val modulusBytes = TEST_KEY_BITS / 8
        // One in 256 ciphertexts is short.
        val message = generateSequence { encrypt(testKey) }.take(20_000).first { message ->
            val packet = BCPGInputStream(message.inputStream()).readPacket() as PublicKeyEncSessionPacket
            packet.encSessionKey[0].size < 2 + modulusBytes
        }

        assertDecrypts(message)
    }

    @Test
    fun `an RSA ciphertext loses its MPI length and is padded to the modulus length`() {
        assertContentEquals(byteArrayOf(0, -1, 2, 3, 4), rsaCipherDo(byteArrayOf(0, 32, -1, 2, 3, 4), 4).throwIfError())
        assertContentEquals(byteArrayOf(0, 0, 1, 2, 3), rsaCipherDo(byteArrayOf(0, 17, 1, 2, 3), 4).throwIfError())
        assertContentEquals(byteArrayOf(0, 0, 0, 0, 1), rsaCipherDo(byteArrayOf(0, 1, 1), 4).throwIfError())
    }

    @Test
    fun `an RSA ciphertext that doesn't fit the key is MalformedMessage`() {
        val inputs = listOf(
            ByteArray(0),
            byteArrayOf(0),
            byteArrayOf(0, 40, -1, 2, 3, 4, 5), // longer than the modulus
            byteArrayOf(0, 32, 1, 2, 3), // shorter than its MPI length
        )
        for (mpi in inputs) assertIs<Outcome.Err<MalformedMessage>>(rsaCipherDo(mpi, 4))
    }

    @Test
    fun `the plaintext buffer zeroes every array it used`() {
        val buffer = SecretBuffer(initialCapacity = 2)
        val first = buffer.backingArrayForTest
        buffer.readFrom(byteArrayOf(1, 2, 3).inputStream(), limit = 3).throwIfError()
        val second = buffer.backingArrayForTest

        assertContentEquals(ByteArray(2), first)
        assertContentEquals(byteArrayOf(1, 2, 3), buffer.toByteArray())
        buffer.close()
        assertContentEquals(ByteArray(second.size), second)
    }

    @Test
    fun `the plaintext buffer stops reading at the limit and is zeroed on close`() {
        val buffer = SecretBuffer(initialCapacity = 2)
        val input = ByteArray(100) { 1 }.inputStream()

        assertEquals(
            UnsupportedMessage("Content is larger than the limit").err(),
            buffer.use { it.readFrom(input, limit = 3) },
        )
        assertEquals(96, input.available()) // one byte past the limit tells that there is more
        assertTrue(buffer.backingArrayForTest.all { it == 0.toByte() })
    }

    private val TestKey.encryptionHexId get() = encryptionKeyId.toHexString(HexFormat.UpperCase)

    private companion object {
        val testKey = TestKeys.rsa(bits = TEST_KEY_BITS)
        val otherKey = TestKeys.rsa(bits = TEST_KEY_BITS)
    }
}
