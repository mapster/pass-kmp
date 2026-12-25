package no.rosbach.pass.crypto

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.openpgp.PGPEncryptedDataGenerator
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator
import org.bouncycastle.openpgp.operator.PGPKeyEncryptionMethodGenerator
import org.bouncycastle.openpgp.operator.bc.BcPBEKeyEncryptionMethodGenerator
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.bc.BcPGPDataEncryptorBuilder
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyKeyEncryptionMethodGenerator
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Clock

class PassCryptoTest {
    private val key = TestKeys.rsa(bits = TEST_KEY_BITS)
    private val pins = object : PinProvider {
        override suspend fun requestPin(request: PinRequest) = Pin("123456".toCharArray())
    }
    private val crypto: EntryCrypto = PassCrypto(
        PublicKeyring.of(key.publicRing),
        setOf(key.primaryFingerprint),
        CardSession(SimCardConnector(SoftwareOpenPgpCard(key)), pins),
    )

    @Test
    fun `an encrypted entry is protected and decrypts to the same bytes`() = runBlocking {
        val plaintext = Plaintext("example-password\nlogin: test\n".encodeToByteArray())

        val message = crypto.encrypt(plaintext, listOf(key.recipient)).throwIfError()

        assertEquals(true.ok(), crypto.isIntegrityProtected(message))
        assertContentEquals(plaintext.bytes, crypto.decrypt(message).throwIfError().bytes)
    }

    @Test
    fun `the health of a usable key is Valid`() {
        val health = crypto.keyHealth(listOf(key.recipient), Clock.System.now()).single()

        assertEquals(key.primaryFingerprint, health.primaryFingerprint)
        assertIs<SubkeyState.Valid>(health.encryption)
        assertIs<SubkeyState.Valid>(health.authentication)
    }

    @Test
    fun `an unknown recipient has no keys`() {
        assertEquals(
            listOf(KeyHealth("nobody@example.invalid", null, SubkeyState.Missing, SubkeyState.Missing)),
            crypto.keyHealth(listOf("nobody@example.invalid"), Clock.System.now()),
        )
    }

    private val other = TestKeys.rsa(bits = TEST_KEY_BITS)

    /** Encrypts to [methods], or those of [keys]. */
    private fun messageTo(vararg keys: TestKey, methods: List<PGPKeyEncryptionMethodGenerator> = keys.map(::to)) =
        ByteArrayOutputStream().also { out ->
            val generator = PGPEncryptedDataGenerator(BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256))
            methods.forEach(generator::addMethod)
            generator.open(out, 1L).use { it.write(0) }
        }.let { Ciphertext(it.toByteArray()) }

    private fun to(key: TestKey) =
        BcPublicKeyKeyEncryptionMethodGenerator(key.publicRing.getPublicKey(key.encryptionKeyId))

    /** Whether [message] is for [recipients], when those keys and that of `key` are known. */
    private fun matches(message: Ciphertext, vararg recipients: String, known: PGPPublicKeyRing = other.publicRing) =
        PassCrypto(PublicKeyring.of(key.publicRing, known), emptySet(), CardSession(SimCardConnector(null), pins))
            .matchesRecipients(message, recipients.toList()).throwIfError()

    @Test
    fun `a message matches when it is for exactly the recipients`() {
        assertEquals(true, matches(messageTo(key), key.recipient))
        assertEquals(true, matches(messageTo(key, other), other.recipient, key.recipient, key.recipient))
        assertEquals(false, matches(messageTo(key), other.recipient))
        assertEquals(false, matches(messageTo(key), key.recipient, other.recipient), "one can't read it")
        assertEquals(false, matches(messageTo(key, other), key.recipient), "someone else can read it")
        val alsoPassword = listOf(to(key), BcPBEKeyEncryptionMethodGenerator("test".toCharArray()))
        assertEquals(false, matches(messageTo(methods = alsoPassword), key.recipient))
    }

    @Test
    fun `an entry encrypted to an older subkey of the same key is no mismatch`() {
        val newer = TestKeys.rsa(bits = TEST_KEY_BITS).let { it.publicRing.getPublicKey(it.encryptionKeyId) }
        val rotated = PGPPublicKeyRing.insertPublicKey(other.publicRing, bind(newer, other))
        val newest = messageTo(methods = listOf(BcPublicKeyKeyEncryptionMethodGenerator(newer)))

        assertEquals(true, matches(messageTo(other), other.recipient, known = rotated))
        assertEquals(true, matches(newest, other.recipient, known = rotated))
        assertEquals(false, matches(newest, other.recipient), "it isn't in the key")
    }

    @Test
    fun `a subkey that someone has only put into a recipient's key file doesn't count`() {
        val foreign = key.publicRing.getPublicKey(key.encryptionKeyId)
        val forged = PGPPublicKeyRing.insertPublicKey(other.publicRing, foreign)
        assertEquals(false, matches(messageTo(key), other.recipient, known = forged))
    }

    @Test
    fun `a hidden recipient can't be told`() {
        val hidden = to(key).setUseWildcardRecipient(true)
        assertNull(matches(messageTo(methods = listOf(hidden)), key.recipient))
        assertNull(matches(messageTo(methods = listOf(to(key), hidden)), key.recipient))
        assertEquals(false, matches(messageTo(methods = listOf(to(other), hidden)), key.recipient))
    }

    @Test
    fun `a recipient without a key can't be told, unless another one is missing`() {
        assertNull(matches(messageTo(key), key.recipient, "nobody@example.invalid"))
        assertNull(matches(messageTo(key, other), key.recipient, "nobody@example.invalid"))
        assertEquals(false, matches(messageTo(other), key.recipient, "nobody@example.invalid"))
    }

    @Test
    fun `what isn't a message has no recipients to compare`() {
        val result = crypto.matchesRecipients(Ciphertext("garbage".encodeToByteArray()), listOf(key.recipient))
        assertIs<MalformedMessage>(assertIs<Outcome.Err<*>>(result).error)
    }

    /** [subkey] as one of [owner]'s own. */
    private fun bind(subkey: PGPPublicKey, owner: TestKey): PGPPublicKey {
        val primary = owner.secretRing.publicKey
        val signer = BcPGPContentSignerBuilder(primary.algorithm, HashAlgorithmTags.SHA256)
        val generator = PGPSignatureGenerator(signer, primary)
        generator.init(PGPSignature.SUBKEY_BINDING, owner.secretRing.secretKey.extractPrivateKey(null))
        generator.setHashedSubpackets(
            PGPSignatureSubpacketGenerator().apply { setKeyFlags(true, KeyFlags.ENCRYPT_STORAGE) }.generate(),
        )
        return PGPPublicKey.addCertification(subkey, generator.generateCertification(primary, subkey))
    }
}
