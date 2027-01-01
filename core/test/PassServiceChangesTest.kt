package no.rosbach.pass.core

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.NameTooSimilar
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.OtherRecipients
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.sync.NoChanges
import no.rosbach.pass.core.sync.PlainFiles
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS

/** What [PassService] refuses to change. What it does to a real clone is in `EntryChangesTest`, in `git`. */
class PassServiceChangesTest {
    private val root: Path = createTempDirectory("passkmp-changes")
    private val store = PasswordStore(root)
    private val history = FakeHistory(PlainFiles(store))
    private val crypto = FakeCrypto()
    private val service = PassService(store, crypto, history)
    private val name = name("personal/example.com")
    private val other = name("personal/example.org")

    init {
        setRecipients("", ALICE)
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun deleteStore() = root.deleteRecursively()

    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun entry(password: String = "new") = Entry.new(password.toCharArray(), null, null)

    private fun setRecipients(folder: String, vararg recipients: String) =
        root.resolve(folder).createDirectories().resolve(".gpg-id")
            .writeText(recipients.joinToString("\n", postfix = "\n"))

    /** Puts an entry in the store without the service, as a sync does. */
    private fun givenEntry(name: EntryName, content: String = "old") =
        store.write(name, Ciphertext(content.encodeToByteArray())).throwIfError()

    private fun givenEntry(path: String) = givenEntry(name(path))

    /** Every entry, with what is in its file. */
    private fun entries(): Map<String, String> = store.list().throwIfError().names
        .associate { it.path to store.read(it).throwIfError().bytes.decodeToString() }

    private fun version(name: EntryName) = service.versionOf(name).throwIfError()

    /** Runs [change], and checks that it ends with [error] and changes nothing. */
    private fun assertRefused(error: Any, change: suspend () -> Outcome<Unit, *>) = runBlocking {
        val before = entries()
        assertEquals(error.err(), change())
        assertEquals(before, entries())
        assertEquals(emptyList(), history.messages)
    }

    @Test
    fun `a version is that of the content`() {
        givenEntry(name)
        givenEntry(other)
        val old = version(name)
        assertEquals(old, version(other))

        givenEntry(name, "changed")
        assertNotEquals(old, version(name))
        givenEntry(name)
        assertEquals(old, version(name))

        assertEquals(EntryNotFound("missing").err(), service.versionOf(name("missing")))
        assertFalse(old.sha256 in "$old")
    }

    @Test
    fun `an opened entry has the version that was decrypted`() = runBlocking {
        givenEntry(name, "$ALICE:first\n")
        val first = version(name)
        crypto.onDecrypt = { givenEntry(name, "$ALICE:second\n") }

        val opened = service.open(name).throwIfError()

        assertContentEquals("first".toCharArray(), opened.entry.password)
        assertEquals(first, opened.version)
        assertNotEquals(first, version(name))
    }

    @Test
    fun `creating never replaces an entry`() {
        givenEntry(name)
        assertRefused(EntryAlreadyExists(name.path)) { service.create(name, entry()) }
    }

    @Test
    fun `creating never replaces an entry that a sync brings by that name during the encryption`() = runBlocking {
        crypto.onEncrypt = { givenEntry(name) }

        assertEquals(EntryAlreadyExists(name.path).err(), service.create(name, entry()))

        assertEquals(mapOf(name.path to "old"), entries())
    }

    @Test
    fun `an edit replaces the version that was seen`() = runBlocking {
        givenEntry(name)

        service.edit(name, entry(), version(name)).throwIfError()

        assertEquals(mapOf(name.path to "$ALICE:new\n"), entries())
    }

    @Test
    fun `an edit of an entry that has changed since is EntryChanged and changes nothing`() {
        givenEntry(name)
        val seen = version(name)
        givenEntry(name, "theirs")
        assertRefused(EntryChanged(name.path)) { service.edit(name, entry(), seen) }
    }

    @Test
    fun `an outdated edit is EntryChanged before anyone is asked about a key`() {
        givenEntry(name)
        val seen = version(name)
        givenEntry(name, "theirs")
        crypto.failure = RecipientExpired(ALICE, "0123456789ABCDEF", Instant.fromEpochSeconds(0))
        assertRefused(EntryChanged(name.path)) { service.edit(name, entry(), seen) }
        assertEquals(emptyList(), crypto.encryptedTo)
    }

    @Test
    fun `an edit of an entry that is gone is EntryNotFound`() {
        givenEntry(name)
        val seen = version(name)
        store.delete(name).throwIfError()
        assertRefused(EntryNotFound(name.path)) { service.edit(name, entry(), seen) }
    }

    @Test
    fun `an edit of an entry that changes during the encryption is EntryChanged`() = runBlocking {
        givenEntry(name)
        crypto.onEncrypt = { givenEntry(name, "theirs") }

        assertEquals(EntryChanged(name.path).err(), service.edit(name, entry(), version(name)))

        assertEquals(mapOf(name.path to "theirs"), entries())
    }

    @Test
    fun `an edit is encrypted again when a sync has changed the recipients`() = runBlocking {
        givenEntry(name)
        history.beforeBlock = { if (history.blocks == 1) setRecipients("", BOB) }

        service.edit(name, entry(), version(name)).throwIfError()

        assertEquals(mapOf(name.path to "$BOB:new\n"), entries())
    }

    @Test
    fun `a repair replaces the version that was seen, with a message of its own`() = runBlocking {
        givenEntry(name, "${UNPROTECTED}old")

        service.repair(name, entry(), version(name)).throwIfError()

        assertEquals(mapOf(name.path to "$ALICE:new\n"), entries())
        assertEquals(listOf("Re-encrypt ${name.path} with integrity protection."), history.messages)
        assertEquals(listOf("personal/.gpg-id", ".gpg-id"), history.relyingOn)
    }

    @Test
    fun `a repair of an entry that has changed, also during the encryption, or is gone, changes nothing`() {
        givenEntry(name, "${UNPROTECTED}old")
        val seen = version(name)
        givenEntry(name, "${UNPROTECTED}theirs")
        assertRefused(EntryChanged(name.path)) { service.repair(name, entry(), seen) }
        assertEquals(emptyList(), crypto.encryptedTo)

        val newer = version(name)
        history.beforeBlock = { givenEntry(name, "${UNPROTECTED}newest") }
        runBlocking { assertEquals(EntryChanged(name.path).err(), service.repair(name, entry(), newer)) }
        assertEquals(mapOf(name.path to "${UNPROTECTED}newest"), entries())

        history.beforeBlock = {}
        store.delete(name).throwIfError()
        assertRefused(EntryNotFound(name.path)) { service.repair(name, entry(), newer) }
    }

    @Test
    fun `an entry that is protected isn't repaired`() {
        givenEntry(name)
        assertRefused(EntryChanged(name.path)) { service.repair(name, entry(), version(name)) }
    }

    @Test
    fun `an entry that was opened tells whether it lacks protection, if that is allowed`() = runBlocking {
        givenEntry(name, "$UNPROTECTED:old\n")
        assertTrue(service.open(name, allowUnprotected = true).throwIfError().lacksProtection)
        givenEntry(name, "$ALICE:old\n")
        assertFalse(service.open(name, allowUnprotected = true).throwIfError().lacksProtection)
    }

    @Test
    fun `deleting an entry that has changed since is EntryChanged`() {
        givenEntry(name)
        val seen = version(name)
        givenEntry(name, "theirs")
        assertRefused(EntryChanged(name.path)) { service.delete(name, seen) }
    }

    @Test
    fun `an entry is moved as it is, whichever version that is`() = runBlocking {
        givenEntry(name)
        history.beforeBlock = { givenEntry(name, "theirs") }

        service.move(name, other).throwIfError()

        assertEquals(mapOf(other.path to "theirs"), entries())
    }

    @Test
    fun `in a store whose clone can't be opened, every change is refused and no file is touched`() {
        givenEntry(name)
        val service = PassService(store, crypto, NoChanges("There is no repository."))
        val refused = StoreIoFailure("save", "There is no repository.")

        assertRefused(refused) { service.create(other, entry()) }
        assertRefused(refused) { service.edit(name, entry(), version(name)) }
        assertRefused(refused) { service.delete(name, version(name)) }
        assertRefused(refused) { service.move(name, other) }
    }

    /** Checks that neither a new entry nor a renamed one can be [path], since there is [existing]. */
    private fun assertTooSimilar(path: String, new: String, existing: String) {
        val from = name("elsewhere/x")
        givenEntry(from)
        assertRefused(NameTooSimilar(new, existing)) { service.create(name(path), entry()) }
        assertRefused(NameTooSimilar(new, existing)) { service.move(from, name(path)) }
    }

    @Test
    fun `a new name that differs from another only in case is refused`() {
        givenEntry(name)
        assertTooSimilar("personal/Example.com", "personal/Example.com", "personal/example.com")
    }

    @Test
    fun `a new folder that differs from another only in case is refused`() {
        givenEntry("a/personal/example.com")
        assertTooSimilar("a/Personal/other", "a/Personal", "a/personal")
        assertTooSimilar("A/personal/deep/other", "A", "a")
    }

    @Test
    fun `a new name that differs from another only in how letters are stored is refused`() {
        givenEntry("$NFC/$NFD")
        assertTooSimilar("$NFC/$NFC", "$NFC/$NFC", "$NFC/$NFD")
        assertTooSimilar("$NFD/other", NFD, NFC)
        assertTooSimilar("$NFC/A\u030A", "$NFC/A\u030A", "$NFC/$NFD")
    }

    @Test
    fun `an entry and a folder that would have the same name on disk are too similar`() {
        givenEntry("a.GPG/x")
        assertTooSimilar("a", "a", "a.GPG")
    }

    @Test
    @DisabledOnOs(OS.MAC, OS.WINDOWS, disabledReason = "Names that differ only in case are one file there")
    fun `an entry can have the name of a folder, and be in one that is there twice`() = runBlocking {
        for (path in listOf("personal/a", "Personal/b")) givenEntry(path)

        for (path in listOf("personal", "personal/c", "Personal/d")) service.create(name(path), entry()).throwIfError()

        val result = service.create(name("personal/B"), entry())
        assertEquals(NameTooSimilar("personal/B", "Personal/b").err(), result)
    }

    @Test
    fun `a similar name that a sync brings during the encryption is refused`() = runBlocking {
        crypto.onEncrypt = { givenEntry(name) }

        val result = service.create(name("personal/Example.com"), entry())

        assertEquals(NameTooSimilar("personal/Example.com", name.path).err(), result)
        assertEquals(mapOf(name.path to "old"), entries())
    }

    @Test
    fun `renaming only the case is refused too, but going through another name works`() = runBlocking {
        givenEntry(name)
        val [entry, folder] = listOf("personal/Example.com", "Personal/example.com").map(::name)
        assertRefused(NameTooSimilar(entry.path, name.path)) { service.move(name, entry) }
        assertRefused(NameTooSimilar("Personal", "personal")) { service.move(name, folder) }

        service.move(name, name("in between")).throwIfError()
        service.move(name("in between"), name("Personal/Example.com")).throwIfError()

        assertEquals(mapOf("Personal/Example.com" to "old"), entries())
    }

    @Test
    fun `a folder that can't be read doesn't refuse a new name elsewhere`() = runBlocking {
        givenEntry("locked/x")
        givenEntry(name)
        val locked = root.resolve("locked")
        assumeTrue("posix" in root.fileSystem.supportedFileAttributeViews())
        locked.setPosixFilePermissions(PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(Files.isReadable(locked))
            service.create(other, entry()).throwIfError()
            service.move(name, name("work/example.com")).throwIfError()
        } finally {
            locked.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals(setOf("locked/x", other.path, "work/example.com"), entries().keys)
    }

    @Test
    fun `an entry can't be renamed to a folder with other recipients`() {
        setRecipients("work", ALICE, BOB)
        givenEntry(name)
        givenEntry("work/x")

        assertRefused(OtherRecipients("work/deep")) { service.move(name, name("work/deep/example.com")) }
        assertRefused(OtherRecipients("personal")) { service.move(name("work/x"), other) }
        assertRefused(OtherRecipients("")) { service.move(name("work/x"), name("x")) }
        setRecipients("nobody", "# none")
        assertRefused(OtherRecipients("nobody")) { service.move(name, name("nobody/x")) }
    }

    @Test
    fun `an entry can be renamed to a folder with the same recipients in another gpg-id`() = runBlocking {
        setRecipients("personal", BOB, ALICE)
        setRecipients("work", ALICE, BOB, ALICE)
        givenEntry(name)

        service.move(name, name("work/example.com")).throwIfError()

        assertEquals(mapOf("work/example.com" to "old"), entries())
    }

    @Test
    fun `an expired key is reported for each recipient`() {
        val at = Instant.fromEpochSeconds(1_700_000_000)
        crypto.encryption = mapOf(
            ALICE to SubkeyState.Expired("0123456789ABCDEF", at),
            BOB to SubkeyState.Expired("FEDCBA9876543210", at),
            "valid@example.invalid" to SubkeyState.Valid("1111111111111111", null),
            "soon@example.invalid" to SubkeyState.ExpiringSoon("2222222222222222", at, 0),
            "revoked@example.invalid" to SubkeyState.Revoked("3333333333333333"),
        )
        setRecipients("team", *crypto.encryption.keys.toTypedArray(), "missing@example.invalid", ALICE)

        assertEquals(
            listOf(ExpiredRecipient(ALICE, "0123456789ABCDEF", at), ExpiredRecipient(BOB, "FEDCBA9876543210", at)).ok(),
            service.expiredRecipients(name("team/new")),
        )
        assertEquals(listOf(ALICE), service.expiredRecipients(name).throwIfError().map { it.spec })
        setRecipients("")
        assertEquals(NoGpgId(name.path).err(), service.expiredRecipients(name))
    }

    private companion object {
        const val ALICE = "alice@example.invalid"
        const val BOB = "bob@example.invalid"
        const val NFC = "\u00E5"
        const val NFD = "a\u030A"
    }
}
