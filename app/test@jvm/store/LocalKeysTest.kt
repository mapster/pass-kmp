package no.rosbach.pass.app.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.git.ssh.KnownHosts
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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
        val _ = session.importKey(file(alice), SPEC).throwIfError()

        assertEquals(before, trusted)
        assertEquals(
            listOf<KeyWarning>(KeyWarning.Untrusted(SPEC, alice.primaryFingerprint)), session.keyWarnings.value,
        )
        assertEquals(UntrustedKey(alice.primaryFingerprint, UID, setOf(SPEC), isLocal = true), untrusted)
        assertEquals(RecipientUntrusted(SPEC, alice.primaryFingerprint).err(), create("personal/new"))

        val _ = session.trustKey(untrusted).throwIfError()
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
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        val _ = session.trustKey(untrusted).throwIfError()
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
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        assertEquals(listOf("${alice.recipient}.asc"), clone.paths.keys.listDirectoryEntries().map { it.name })
        val inStore = clone.paths.store.resolve(".gpg-identities").listDirectoryEntries()
        assertEquals(listOf("0.asc"), inStore.map { it.name })
    }

    @Test
    fun `the store's newer version of the key wins`() = runBlocking {
        start()
        val now = Instant.fromEpochSeconds(clone.clock.now().epochSeconds)
        val old = TestKeys.rsa(bits = 1024, uid = UID, keyCreated = now - 100.days, encryptionExpiresAfter = 50.days)
        val _ = session.importKey(file(old), SPEC).throwIfError()
        val _ = session.trustKey(untrusted).throwIfError()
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
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        val _ = session.trustKey(untrusted).throwIfError()
        clone.commitFile(".gpg-identities/alice.asc", otherAlice.publicArmored())
        clone.syncNow()
        assertEquals(UntrustedKey(otherAlice.primaryFingerprint, UID, setOf(SPEC), isLocal = false), untrusted)
    }

    @Test
    fun `nothing is trusted when the key has changed since the question`() = runBlocking {
        start()
        val _ = session.importKey(file(alice), SPEC).throwIfError()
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
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        val asked = untrusted
        val before = trusted
        clone.paths.store.resolve("work").createDirectories().resolve(".gpg-id").writeText("${alice.recipient}\n")

        assertEquals(KeyChanged.err(), session.trustKey(asked))
        assertEquals(before, trusted)
        assertEquals(setOf(SPEC, alice.recipient), untrusted.recipients)
        val _ = session.trustKey(untrusted).throwIfError()
        // A second yes changes nothing.
        assertEquals(TrustedKey(unread = null).ok(), session.trustKey(asked))
    }

    @Test
    fun `a wrong key that was imported can be replaced by the right one, and a trusted one can't`() = runBlocking {
        start()
        val _ = session.importKey(file(otherAlice), SPEC).throwIfError()
        val wrong = clone.paths.keys.resolve("${otherAlice.recipient}.asc")
        wrong.setLastModifiedTime(FileTime.fromMillis(1_000_000_000_000))
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        assertEquals(alice.primaryFingerprint, untrusted.fingerprint)
        val _ = session.trustKey(untrusted).throwIfError()

        wrong.setLastModifiedTime(FileTime.fromMillis(9_000_000_000_000))
        session.refresh().throwIfError()
        assertEquals(emptyList(), session.untrustedKeys.value)
    }

    // What is said matches what is on disk.

    private val storeAside get() = clone.paths.root.resolve("store-aside")

    private fun hideStore() {
        val _ = clone.paths.store.moveTo(storeAside)
    }

    private fun showStore() {
        val _ = storeAside.moveTo(clone.paths.store)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows doesn't move a directory with an open file")
    fun `a key that is saved as trusted is no error when the store can't be read afterwards`() = runBlocking {
        start()
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        // Runs while the settings are saved, so between the two times that the store is read.
        val hiding = clone.scope.launch(Dispatchers.Unconfined) {
            clone.settings.current.first { alice.recipient in it.trustedKeys }
            hideStore()
        }
        val result = session.trustKey(untrusted)
        hiding.join()

        assertNotNull(result.throwIfError().unread)
        assertTrue(alice.recipient in SettingsFile.open(clone.paths).throwIfError().current.value.trustedKeys)
        // The same again, as the question can be asked again until the store is read.
        assertNotNull(session.trustKey(untrusted).throwIfError().unread)
        showStore()
        assertEquals(TrustedKey(unread = null).ok(), session.trustKey(untrusted))
        assertEquals(emptyList(), session.keyWarnings.value)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows doesn't move a directory with an open file")
    fun `nothing is trusted when the store can't be read first, or the settings can't be saved`() = runBlocking {
        start()
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        val [asked, before] = untrusted to trusted
        hideStore()
        assertIs<StoreIoFailure>(assertIs<Outcome.Err<*>>(session.trustKey(asked)).error)
        showStore()
        assertEquals(before, trusted)

        clone.paths.settings.deleteExisting()
        clone.paths.settings.resolve("in the way").createDirectories()
        assertIs<AppFileUnusable>(assertIs<Outcome.Err<*>>(session.trustKey(asked)).error)
        assertEquals(before, trusted)
        assertEquals(asked, untrusted)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows doesn't move a directory with an open file")
    fun `a key that is kept is no error when the store can't be read afterwards`() = runBlocking {
        start()
        hideStore()
        assertNotNull(session.importKey(file(alice), SPEC).throwIfError().unread)
        showStore()
        session.refresh().throwIfError()
        assertEquals(alice.primaryFingerprint, untrusted.fingerprint)
    }

    @Test
    fun `it is told when another key is used than the one that was imported`() = runBlocking {
        start()
        // It has nothing to encrypt to, so the recipient has no key, but it goes first.
        val bare = PGPPublicKeyRing(listOf(otherAlice.publicRing.publicKey))
        clone.commitFile(".gpg-identities/alice.gpg", bare.encoded)
        clone.syncNow()
        assertEquals(
            ImportedKey(isUsed = false, hasOther = true, unread = null).ok(), session.importKey(file(alice), SPEC),
        )
        clone.commitFile(".gpg-identities/alice.gpg", null)
        clone.syncNow()
        assertEquals(
            ImportedKey(isUsed = true, hasOther = false, unread = null).ok(), session.importKey(file(alice), SPEC),
        )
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
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        val _ = session.trustKey(untrusted).throwIfError()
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
    fun `a link that leads nowhere is told about, and doesn't hide the others`() = runBlocking {
        start()
        val _ = session.importKey(file(alice), SPEC).throwIfError()
        val _ = session.trustKey(untrusted).throwIfError()
        val link = clone.paths.keys.resolve("${bob.recipient}.asc")
        val _ = link.createSymbolicLinkPointingTo(directory.resolve("nowhere"))
        session.refresh().throwIfError()

        assertEquals(listOf(link.toString()), session.brokenKeys.value.map { it.file })
        assertEquals(emptyList(), session.keyWarnings.value)
        create("personal/new").throwIfError()
    }

    @Test
    fun `a folder of keys that is a link that leads nowhere is told about`() = runBlocking {
        start()
        val _ = clone.paths.keys.createSymbolicLinkPointingTo(directory.resolve("nowhere"))
        session.refresh().throwIfError()
        assertEquals(clone.paths.keys.toString(), session.brokenKeys.value.single().file)
    }

    @Test
    fun `a kept file that can't be read now isn't replaced`() {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        keys.keep(keys.find(file(alice), SPEC).throwIfError()).throwIfError()
        val kept = clone.paths.keys.listDirectoryEntries().single()
        val content = kept.readBytes()
        val again = keys.find(file(alice.publicRing.encoded), SPEC).throwIfError()
        kept.setPosixFilePermissions(emptySet())
        assumeFalse(Files.isReadable(kept))
        val result = keys.keep(again)
        assertEquals(emptySet(), kept.getPosixFilePermissions(), "it is another file")
        kept.setPosixFilePermissions(PosixFilePermissions.fromString("rw-------"))
        assertIs<Outcome.Err<*>>(result)
        assertContentEquals(content, kept.readBytes())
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
