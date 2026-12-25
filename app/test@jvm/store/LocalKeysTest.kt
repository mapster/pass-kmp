package no.rosbach.pass.app.store

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.KeyChanged
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.RecipientUntrusted
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.git.ssh.KnownHosts
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** The key is for a recipient that the store has no key for. The store is a clone from a real SSH server. */
@Timeout(60)
class LocalKeysTest {
    @TempDir
    lateinit var directory: Path

    private val clone by lazy { ClonedStore(directory.resolve("app")) }
    private val keys by lazy { LocalKeys(clone.paths) }
    private val session get() = clone.store
    private var isStarted = false

    @AfterEach
    fun close() {
        if (isStarted) clone.close()
    }

    /** The user has the key of [ClonedStore.testKey], and the store is for [spec] too. */
    private suspend fun start(spec: String = SPEC) {
        isStarted = true
        clone.start("personal/example.com" to "secret\n")
        clone.commitFile(".gpg-id", "${ClonedStore.testKey.recipient}\n$spec\n".encodeToByteArray())
        clone.syncNow()
        assertEquals(listOf<KeyWarning>(KeyWarning.NotFound(spec)), session.keyWarnings.value)
    }

    private fun file(content: ByteArray, name: String = "key.asc"): Path =
        directory.resolve(name).also { it.writeBytes(content) }

    private fun file(key: TestKey) = file(key.publicArmored())

    private suspend fun create(name: String) =
        session.passwords.create(clone.name(name), Entry.parse(Plaintext("new\n".encodeToByteArray())))

    private val untrusted get() = session.untrustedKeys.value.single()
    private val trusted get() = clone.settings.current.value.trustedKeys

    @Test
    fun `an imported key encrypts after it was trusted, and not before`() = runBlocking {
        start()
        val before = trusted
        session.importKey(file(alice), SPEC).throwIfError()

        assertEquals(before, trusted)
        assertEquals(
            listOf<KeyWarning>(KeyWarning.Untrusted(SPEC, alice.primaryFingerprint)), session.keyWarnings.value,
        )
        assertEquals(UntrustedKey(alice.primaryFingerprint, UID, setOf(SPEC), isLocal = true), untrusted)
        assertEquals(RecipientUntrusted(SPEC, alice.primaryFingerprint).err(), create("personal/new"))

        session.trustKey(untrusted).throwIfError()
        assertEquals(before + alice.recipient, trusted)
        assertEquals(emptyList(), session.keyWarnings.value)
        assertEquals(emptyList(), session.untrustedKeys.value)
        create("personal/new").throwIfError()
        val _ = clone.open("personal/new")
        val others = session.passwords.scanIntegrity().throwIfError().otherRecipients.map { it.path }
        assertFalse("personal/new" in others, "$others")
    }

    @Test
    fun `it is there after a restart`() = runBlocking {
        start()
        session.importKey(file(alice), SPEC).throwIfError()
        session.trustKey(untrusted).throwIfError()
        session.close()
        directory.resolve("key.asc").deleteExisting()

        val settings = SettingsFile.open(clone.paths).throwIfError()
        val hosts = KnownHosts(clone.paths.knownHosts)
        StoreSession.open(clone.paths, settings, clone.card, hosts, clone.clock).throwIfError().use { again ->
            assertEquals(emptyList(), again.keyWarnings.value)
            again.passwords.create(clone.name("personal/new"), Entry.parse(Plaintext("new\n".encodeToByteArray())))
                .throwIfError()
        }
    }

    @Test
    fun `it isn't in the store`() = runBlocking {
        start()
        session.importKey(file(alice), SPEC).throwIfError()
        assertEquals(listOf("${alice.recipient}.asc"), clone.paths.keys.listDirectoryEntries().map { it.name })
        val inStore = clone.paths.store.resolve(".gpg-identities").listDirectoryEntries()
        assertEquals(listOf("0.asc"), inStore.map { it.name })
    }

    @Test
    fun `the store's newer version of the key wins`() = runBlocking {
        start()
        val now = Instant.fromEpochSeconds(clone.clock.now().epochSeconds)
        val old = TestKeys.rsa(bits = 1024, uid = UID, keyCreated = now - 100.days, encryptionExpiresAfter = 50.days)
        session.importKey(file(old), SPEC).throwIfError()
        session.trustKey(untrusted).throwIfError()
        assertIs<KeyWarning.Expired>(session.keyWarnings.value.single())

        val renewed = TestKeys.renewed(old, newEncryptionExpiresAfter = 900.days, signedAt = now - 10.days)
        clone.commitFile(".gpg-identities/alice.asc", renewed.publicArmored())
        clone.syncNow()
        assertEquals(emptyList(), session.keyWarnings.value)
        create("personal/new").throwIfError()
    }

    @Test
    fun `another key that the store gets for the recipient goes before the imported one`() = runBlocking {
        start()
        session.importKey(file(alice), SPEC).throwIfError()
        session.trustKey(untrusted).throwIfError()
        clone.commitFile(".gpg-identities/alice.asc", otherAlice.publicArmored())
        clone.syncNow()
        assertEquals(UntrustedKey(otherAlice.primaryFingerprint, UID, setOf(SPEC), isLocal = false), untrusted)
    }

    @Test
    fun `nothing is trusted when the key has changed since the question`() = runBlocking {
        start()
        session.importKey(file(alice), SPEC).throwIfError()
        val asked = untrusted
        val before = trusted
        // It isn't known here yet: the files have it, and nothing has read them.
        val files = clone.paths.store.resolve(".gpg-identities")
        files.resolve("alice.asc").writeBytes(otherAlice.publicArmored())

        assertEquals(KeyChanged.err(), session.trustKey(asked))
        assertEquals(before, trusted)
        assertEquals(otherAlice.primaryFingerprint, untrusted.fingerprint)
    }

    @Test
    fun `nothing is trusted when the key is for others than it was at the question`() = runBlocking {
        start()
        session.importKey(file(alice), SPEC).throwIfError()
        val asked = untrusted
        val before = trusted
        clone.paths.store.resolve("work").createDirectories().resolve(".gpg-id").writeText("${alice.recipient}\n")

        assertEquals(KeyChanged.err(), session.trustKey(asked))
        assertEquals(before, trusted)
        assertEquals(setOf(SPEC, alice.recipient), untrusted.recipients)
        session.trustKey(untrusted).throwIfError()
        // A second yes changes nothing.
        assertEquals(Unit.ok(), session.trustKey(asked))
    }

    @Test
    fun `a wrong key that was imported can be replaced by the right one, and a trusted one can't`() = runBlocking {
        start()
        session.importKey(file(otherAlice), SPEC).throwIfError()
        val wrong = clone.paths.keys.resolve("${otherAlice.recipient}.asc")
        wrong.setLastModifiedTime(FileTime.fromMillis(1_000_000_000_000))
        session.importKey(file(alice), SPEC).throwIfError()
        assertEquals(alice.primaryFingerprint, untrusted.fingerprint)
        session.trustKey(untrusted).throwIfError()

        wrong.setLastModifiedTime(FileTime.fromMillis(9_000_000_000_000))
        session.refresh().throwIfError()
        assertEquals(emptyList(), session.untrustedKeys.value)
    }

    // The file.

    private fun refusal(content: ByteArray, recipient: String = SPEC): AppFileUnusable {
        val file = file(content)
        val error = assertIs<AppFileUnusable>(assertIs<Outcome.Err<*>>(keys.find(file, recipient)).error)
        assertEquals(file.toString(), error.file)
        return error
    }

    @Test
    fun `finding a key keeps nothing`() {
        val found = keys.find(file(alice), SPEC).throwIfError()
        assertEquals(alice.primaryFingerprint, found.fingerprint)
        assertEquals(UID, found.userId)
        assertFalse(clone.paths.keys.exists())
    }

    @Test
    fun `a file without the recipient's key is refused`() {
        assertEquals(RecipientNotFound(SPEC).err(), keys.find(file(bob), SPEC))
        assertEquals(RecipientNotFound("0".repeat(40)).err(), keys.find(file(bob), "0".repeat(40)))
        assertEquals("it has no public key", refusal("nothing here".encodeToByteArray()).detail)
    }

    @Test
    fun `a key without a valid subkey to encrypt to is refused`() {
        val bare = PGPPublicKeyRing(listOf(alice.publicRing.publicKey))
        assertEquals(RecipientNotFound(SPEC).err(), keys.find(file(bare.encoded), SPEC))
        // The subkey is someone else's, so nothing of this key vouches for it.
        val foreign = bob.publicRing.getPublicKey(bob.encryptionKeyId)
        val tampered = PGPPublicKeyRing.insertPublicKey(bare, foreign)
        assertEquals(RecipientNotFound(SPEC).err(), keys.find(file(tampered.encoded), SPEC))
        val revoked = TestKeys.rsa(bits = 1024, uid = UID, revokeEncryption = true)
        assertContains(refusal(revoked.publicArmored()).detail, "revoked")
    }

    @Test
    fun `only the recipient's key is kept from a file with others`() {
        val found = keys.find(file(bob.publicArmored() + alice.publicArmored()), SPEC).throwIfError()
        keys.keep(found).throwIfError()
        val kept = clone.paths.keys.listDirectoryEntries().single()
        val rings = PublicKeyring.load(listOf(kept)).rings
        assertEquals(alice.recipient, Fingerprint.of(rings.single().publicKey.fingerprint).hex)
    }

    @Test
    fun `a file with several keys for the recipient is refused`() {
        assertContains(refusal(alice.publicArmored() + otherAlice.publicArmored()).detail, "several keys")
        // The fingerprint says which.
        val both = file(alice.publicArmored() + otherAlice.publicArmored())
        assertEquals(otherAlice.primaryFingerprint, keys.find(both, otherAlice.recipient).throwIfError().fingerprint)
        // Two versions of one key are one key.
        assertIs<Outcome.Ok<*>>(keys.find(file(alice.publicArmored() + alice.publicArmored()), SPEC))
    }

    @Test
    fun `a file with a secret key is refused and not kept`() = runBlocking {
        start()
        for (content in listOf(
            alice.secretArmored(), alice.secretRing.encoded, alice.publicArmored() + alice.secretArmored(),
        )) {
            assertContains(refusal(content).detail, "secret key")
            assertIs<Outcome.Err<*>>(session.importKey(file(content), SPEC))
        }
        assertFalse(clone.paths.keys.exists())
    }

    @Test
    fun `a file over 1 MiB is refused`() {
        val key = alice.publicArmored()
        val largest = key + ByteArray(1024 * 1024 - key.size) { '\n'.code.toByte() }
        assertIs<Outcome.Ok<*>>(keys.find(file(largest), SPEC))
        assertContains(refusal(largest + '\n'.code.toByte()).detail, "1 MiB")
    }

    @Test
    fun `a file that can't be read is refused`() {
        assertContains(refusal(alice.publicRing.encoded.copyOf(100)).detail, "can't be read as a key")
        for (path in listOf(directory.resolve("missing.asc"), directory)) {
            assertIs<AppFileUnusable>(assertIs<Outcome.Err<*>>(keys.find(path, SPEC)).error)
        }
    }

    // The files that are kept.

    @Test
    fun `only the owner can read what is kept`() {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        keys.keep(keys.find(file(alice), SPEC).throwIfError()).throwIfError()
        fun mode(path: Path) = PosixFilePermissions.toString(path.getPosixFilePermissions())
        assertEquals("rwx------", mode(clone.paths.keys))
        assertEquals("rw-------", mode(clone.paths.keys.listDirectoryEntries().single()))
    }

    @Test
    fun `an older version of a kept key doesn't undo what the newer one says`() {
        val now = Instant.fromEpochSeconds(Clock.System.now().epochSeconds)
        val old = TestKeys.rsa(bits = 1024, uid = UID, keyCreated = now - 100.days, encryptionExpiresAfter = 50.days)
        val renewed = TestKeys.renewed(old, newEncryptionExpiresAfter = 900.days, signedAt = now - 10.days)
        for (key in listOf(renewed, old)) keys.keep(keys.find(file(key), SPEC).throwIfError()).throwIfError()

        val ring = PublicKeyring.load(clone.paths.keys.listDirectoryEntries()).rings.single()
        assertEquals(2, ring.getPublicKey(old.encryptionKeyId).signatures.asSequence().count())
    }

    @Test
    fun `a broken file that was kept is told about, and doesn't stop the others`() = runBlocking {
        start()
        session.importKey(file(alice), SPEC).throwIfError()
        session.trustKey(untrusted).throwIfError()
        val broken = mapOf(
            // A key under the name of another.
            "${bob.recipient}.asc" to otherAlice.publicArmored(),
            "${"0".repeat(40)}.asc" to "nothing here".encodeToByteArray(),
            "${"1".repeat(40)}.asc" to alice.publicRing.encoded.copyOf(100),
        )
        for ([name, content] in broken) clone.paths.keys.resolve(name).writeBytes(content)
        session.refresh().throwIfError()

        assertEquals(broken.keys.sorted(), session.brokenKeys.value.map { Path.of(it.file).name }.sorted())
        assertEquals(emptyList(), session.keyWarnings.value)
        create("personal/new").throwIfError()

        // Importing it again mends it.
        keys.keep(keys.find(file(bob), bob.recipient).throwIfError()).throwIfError()
        session.refresh().throwIfError()
        assertEquals(2, session.brokenKeys.value.size)
    }

    @Test
    fun `a folder of keys that can't be used is told about, and importing says so`() = runBlocking {
        start()
        clone.paths.keys.writeText("in the way")
        session.refresh().throwIfError()
        assertEquals(clone.paths.keys.toString(), session.brokenKeys.value.single().file)
        assertIs<AppFileUnusable>(assertIs<Outcome.Err<*>>(session.importKey(file(alice), SPEC)).error)
        assertEquals("in the way", clone.paths.keys.readBytes().decodeToString())
        assertTrue(Files.isRegularFile(clone.paths.keys))
        clone.paths.keys.deleteExisting()
        session.refresh().throwIfError()
        assertNull(session.brokenKeys.value.firstOrNull())
    }

    private companion object {
        const val SPEC = "alice@example.invalid"
        const val UID = "pass-kmp test <alice@example.invalid>"
        val alice = TestKeys.rsa(bits = 1024, uid = UID)

        /** For the same recipient. */
        val otherAlice = TestKeys.rsa(bits = 1024, uid = UID)
        val bob = TestKeys.rsa(bits = 1024, uid = "pass-kmp test <bob@example.invalid>")
    }
}
