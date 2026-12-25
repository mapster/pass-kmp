package no.rosbach.pass.crypto

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.ExpiredRecipient
import no.rosbach.pass.core.IntegrityScan
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.StoreListing
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.IntegrityCheckFailed
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.NotIntegrityProtected
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinKdfUnsupported
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.ReadEntryError
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.RecipientRevoked
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.UnsupportedMessage
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.PlainFiles
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.openpgp.PGPEncryptedDataGenerator
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPLiteralDataGenerator
import org.bouncycastle.openpgp.operator.bc.BcPGPDataEncryptorBuilder
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyKeyEncryptionMethodGenerator
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class PassServiceEndToEndTest {
    private val root: Path = Files.createTempDirectory("pass-service-test")
    private val store = PasswordStore(root)
    private val name = entryName("personal/example.com")

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun deleteStore() = root.deleteRecursively()

    /** Makes [key] the recipient of the temp store. */
    private fun setUpStore(key: TestKey = validKey) {
        Files.writeString(root.resolve(".gpg-id"), "${key.recipient}\n")
        val identities = Files.createDirectories(root.resolve(".gpg-identities"))
        Files.write(identities.resolve("test.asc"), key.publicArmored())
    }

    /** A service over the temp store, set up with [key] as its recipient, trusted, and on the card. */
    private fun service(key: TestKey = validKey): PassService {
        setUpStore(key)
        return service(PublicKeyring.load(store.publicKeyFiles().throwIfError()), listOf(key))
    }

    /** A service over the temp store as it is, that trusts [keys]. The first of them is on the card. */
    private fun service(
        keyring: PublicKeyring,
        keys: List<TestKey>,
        wrap: (EntryCrypto) -> EntryCrypto = { it },
    ): PassService {
        val pins = CachingPinProvider(
            object : PinProvider {
                override suspend fun requestPin(request: PinRequest) = Pin("123456".toCharArray())
            },
            PinCachePolicy.UntilCleared,
        )
        val crypto = PassCrypto(
            keyring,
            keys.map { it.primaryFingerprint }.toSet(),
            CardSession(SimCardConnector(SoftwareOpenPgpCard(keys.first())), pins),
        )
        return PassService(store, wrap(crypto), PlainFiles(store))
    }

    private fun entry() = Entry.new("pw".toCharArray(), "alice", "https://example.com")

    private fun PassService.readNow(name: EntryName, allowUnprotected: Boolean = false) =
        runBlocking { read(name, allowUnprotected) }

    private fun PassService.writeNow(name: EntryName, entry: Entry, acceptedExpired: Set<String> = emptySet()) =
        runBlocking {
            if (exists(name)) edit(name, entry, versionOf(name).throwIfError(), acceptedExpired)
            else create(name, entry, acceptedExpired)
        }

    private fun assertExampleEntry(entry: Entry) {
        assertContentEquals("pw".toCharArray(), entry.password)
        assertEquals("alice", entry.login)
        assertEquals("https://example.com", entry.url)
    }

    @Test
    fun `a written entry is listed and reads back`() {
        val service = service()

        service.writeNow(name, entry()).throwIfError()

        assertExampleEntry(service.readNow(name).throwIfError())
        assertEquals(StoreListing(listOf(name), emptyList()).ok(), service.list())
        assertEquals(IntegrityScan(emptyList(), emptyList(), emptyList()).ok(), service.scanIntegrity())
    }

    @Test
    fun `an expired key is refused unless accepted`() {
        val service = service(expiredKey)

        val error = assertIs<RecipientExpired>(assertIs<Outcome.Err<*>>(service.writeNow(name, entry())).error)
        assertEquals(StoreListing(emptyList(), emptyList()).ok(), service.list())

        service.writeNow(name, entry(), acceptedExpired = setOf(error.keyId)).throwIfError()
        assertExampleEntry(service.readNow(name).throwIfError())
    }

    /** Makes [keys] the recipients of the temp store, as a sync could at any time. */
    private fun setRecipients(vararg keys: TestKey) {
        val _ = Files.write(root.resolve(".gpg-id"), keys.map { it.recipient })
    }

    private fun keyringOf(vararg keys: TestKey) = PublicKeyring.of(*keys.map { it.publicRing }.toTypedArray())

    private fun ExpiredRecipient.asError() = RecipientExpired(spec, keyId, expiredAt)

    /** What is in the entry's file, or null when there is none. */
    private fun stored(): List<Byte>? = store.read(name).map { it.bytes.toList() }.ifError { null }

    @Test
    fun `an expired key is reported for each recipient, and saving needs a yes to each`() {
        setRecipients(validKey, expiredKey, otherExpiredKey)
        val service = service(
            keyringOf(validKey, expiredKey, otherExpiredKey), listOf(validKey, expiredKey, otherExpiredKey),
        )

        val expired = service.expiredRecipients(name).throwIfError()
        val [first, second] = expired
        val both = expired.map { it.keyId }.toSet()

        assertEquals(listOf(expiredKey, otherExpiredKey).map { it.recipient }, expired.map { it.spec })
        for (what in listOf("a new entry", "an edit")) {
            val before = stored()
            assertEquals(first.asError().err(), service.writeNow(name, entry()), what)
            assertEquals(second.asError().err(), service.writeNow(name, entry(), setOf(first.keyId)), what)
            assertEquals(first.asError().err(), service.writeNow(name, entry(), setOf(second.keyId)), what)
            assertEquals(before, stored(), what)

            service.writeNow(name, entry(), both).throwIfError()
            assertNotEquals(before, stored(), what)
        }
    }

    @Test
    fun `a yes doesn't cover an expired key that becomes a recipient during the encryption`() {
        for (what in listOf("a new entry", "an edit")) {
            setRecipients(expiredKey)
            var onEncrypted: () -> Unit = {}
            val service = service(keyringOf(expiredKey, otherExpiredKey), listOf(expiredKey, otherExpiredKey)) { real ->
                object : EntryCrypto by real {
                    override fun encrypt(plaintext: Plaintext, recipients: List<String>, acceptedExpired: Set<String>) =
                        real.encrypt(plaintext, recipients, acceptedExpired).also { onEncrypted() }
                }
            }
            val accepted = service.expiredRecipients(name).throwIfError().map { it.keyId }.toSet()
            onEncrypted = { setRecipients(expiredKey, otherExpiredKey) }
            val before = stored()

            val error = assertIs<Outcome.Err<*>>(service.writeNow(name, entry(), accepted), what).error

            assertEquals(otherExpiredKey.recipient, assertIs<RecipientExpired>(error, what).spec)
            assertEquals(before, stored(), what)
            onEncrypted = {}
            setRecipients(expiredKey)
            service.writeNow(name, entry(), accepted).throwIfError()
        }
    }

    @Test
    fun `a revoked key is refused also then`() {
        val service = service(revokedKey)

        assertEquals(emptyList(), service.expiredRecipients(name).throwIfError())
        val id = revokedKey.encryptionKeyId.toHexString(HexFormat.UpperCase)
        val result = service.writeNow(name, entry(), acceptedExpired = setOf(id))

        assertIs<RecipientRevoked>(assertIs<Outcome.Err<*>>(result).error)
        assertEquals(StoreListing(emptyList(), emptyList()).ok(), service.list())
    }

    @Test
    fun `writing without a gpg-id is NoGpgId`() {
        val service = service()
        Files.delete(root.resolve(".gpg-id"))

        assertEquals(NoGpgId(name.path).err(), service.writeNow(name, entry()))
    }

    @Test
    fun `reading a missing entry is EntryNotFound`() {
        val result = service().readNow(name)

        assertEquals(EntryNotFound(name.path).err(), result)
        assertEquals("not found", describe(assertIs<Outcome.Err<ReadEntryError>>(result).error))
    }

    /** Compiles without `else`, so the UI can handle every read error the same way. */
    private fun describe(error: ReadEntryError): String = when (error) {
        is EntryNotFound -> "not found"
        is StoreIoFailure -> "store"
        is CardUnavailable -> "card unavailable"
        is CardStatusError -> "card status"
        is MalformedCardData -> "card data"
        is WrongPin -> "wrong PIN"
        PinTooLong -> "PIN too long"
        PinKdfUnsupported -> "KDF PIN"
        PinBlocked -> "PIN blocked"
        PinEntryCancelled -> "cancelled"
        is NoMatchingKey -> "other key"
        IntegrityCheckFailed -> "tampered"
        NotIntegrityProtected -> "unprotected"
        is UnsupportedMessage -> "unsupported"
        is MalformedMessage -> "malformed"
    }

    @Test
    fun `key health covers each recipient once, across all gpg-id files`() {
        val service = service(expiringKey)
        // Another set with the same recipient.
        val team = Files.createDirectories(root.resolve("team"))
        Files.writeString(team.resolve(".gpg-id"), "${expiringKey.recipient}\nmissing@example.invalid\n")

        val health = service.keyHealth().throwIfError()

        assertEquals(listOf(expiringKey.recipient, "missing@example.invalid"), health.map { it.recipient })
        assertIs<SubkeyState.ExpiringSoon>(health.first().encryption)
        assertIs<SubkeyState.Valid>(service.keyHealth(warnWithin = 7.days).throwIfError().first().encryption)
    }

    @Test
    fun `key health of a store with one recipient is one entry`() {
        assertIs<SubkeyState.ExpiringSoon>(service(expiringKey).keyHealth().throwIfError().single().encryption)
    }

    @Test
    fun `an unprotected entry is found by the scan and repaired by writing it again`() {
        val service = service()
        store.write(name, unprotectedMessage(validKey)).throwIfError()

        assertEquals(listOf(name), service.scanIntegrity().throwIfError().unprotected)
        assertEquals(NotIntegrityProtected.err(), service.readNow(name))

        val entry = service.readNow(name, allowUnprotected = true).throwIfError()
        assertExampleEntry(entry)
        service.writeNow(name, entry).throwIfError()

        assertEquals(IntegrityScan(emptyList(), emptyList(), emptyList()).ok(), service.scanIntegrity())
        assertExampleEntry(service.readNow(name).throwIfError())
    }

    @Test
    fun `a garbage file is malformed in the scan, without hiding other entries`() {
        val service = service()
        val garbage = entryName("personal/broken.example.com")
        store.write(garbage, Ciphertext("not a message".encodeToByteArray())).throwIfError()
        store.write(name, unprotectedMessage(validKey)).throwIfError()

        assertEquals(IntegrityScan(listOf(name), listOf(garbage), emptyList()).ok(), service.scanIntegrity())
    }

    @Test
    fun `decrypted bytes are zeroed after reading`() {
        val decrypted = entry().toBytes()
        val real = service()
        val service = PassService(store, object : EntryCrypto by unusedCrypto {
            override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean) = decrypted.ok()
        }, PlainFiles(store))
        real.writeNow(name, entry()).throwIfError()

        assertExampleEntry(service.readNow(name).throwIfError())
        assertContentEquals(ByteArray(decrypted.bytes.size), decrypted.bytes)
    }

    @Test
    fun `plaintext is zeroed after writing, also when encryption fails or throws`() {
        setUpStore()
        val expected = entry().toBytes().bytes
        val outcomes = listOf<() -> Outcome<Ciphertext, EncryptError>>(
            { Ciphertext(byteArrayOf(1)).ok() },
            { RecipientNotFound("missing@example.invalid").err() },
            { error("bug") },
        )
        for ([i, outcome] in outcomes.withIndex()) {
            lateinit var captured: ByteArray
            val service = PassService(store, object : EntryCrypto by unusedCrypto {
                override fun encrypt(
                    plaintext: Plaintext,
                    recipients: List<String>,
                    acceptedExpired: Set<String>,
                ): Outcome<Ciphertext, EncryptError> {
                    assertContentEquals(expected, plaintext.bytes)
                    captured = plaintext.bytes
                    return outcome()
                }
            }, PlainFiles(store))

            when (i) {
                0 -> service.writeNow(name, entry()).throwIfError()
                1 -> assertEquals(RecipientNotFound("missing@example.invalid").err(), service.writeNow(name, entry()))
                else -> {
                    val bug = assertFailsWith<IllegalStateException> { service.writeNow(name, entry()) }
                    assertEquals("bug", bug.message)
                }
            }
            assertContentEquals(ByteArray(expected.size), captured)
        }
    }

    /** The example entry, encrypted to [key] without an MDC. */
    private fun unprotectedMessage(key: TestKey): Ciphertext {
        val content = entry().toBytes().bytes
        val literal = ByteArrayOutputStream()
        PGPLiteralDataGenerator().open(literal, PGPLiteralData.BINARY, "", content.size.toLong(), Date())
            .use { it.write(content) }
        val packets = literal.toByteArray()

        val cipher = BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256).setWithIntegrityPacket(false)
        val generator = PGPEncryptedDataGenerator(cipher)
        generator.addMethod(BcPublicKeyKeyEncryptionMethodGenerator(key.publicRing.getPublicKey(key.encryptionKeyId)))
        val out = ByteArrayOutputStream()
        generator.open(out, packets.size.toLong()).use { it.write(packets) }
        return Ciphertext(out.toByteArray())
    }

    private companion object {
        val validKey = TestKeys.rsa(bits = TEST_KEY_BITS)
        val expiredKey = expiredKey()
        val otherExpiredKey = expiredKey()
        val revokedKey = TestKeys.rsa(bits = TEST_KEY_BITS, revokeEncryption = true)

        /** Created a day ago, so the encryption subkey expires in 30 days. */
        val expiringKey = TestKeys.rsa(bits = TEST_KEY_BITS, encryptionExpiresAfter = 31.days)

        private fun expiredKey() = TestKeys.rsa(
            bits = TEST_KEY_BITS,
            keyCreated = Clock.System.now() - 10.days,
            encryptionExpiresAfter = 5.days,
        )

        fun entryName(path: String): EntryName = EntryName.parse(path).throwIfError()

        /** Delegate for fakes that override only what they use. */
        val unusedCrypto: EntryCrypto = object : EntryCrypto {
            override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean) = error("unused")
            override fun isIntegrityProtected(ciphertext: Ciphertext) = error("unused")
            override fun encrypt(plaintext: Plaintext, recipients: List<String>, acceptedExpired: Set<String>) =
                error("unused")
            override fun keyHealth(
                recipients: List<String>,
                now: Instant,
                warnWithin: Duration,
            ) = error("unused")
        }
    }
}
