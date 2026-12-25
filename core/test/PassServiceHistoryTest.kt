package no.rosbach.pass.core

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.ChangeError
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.NoChanges
import no.rosbach.pass.core.sync.PlainFiles
import no.rosbach.pass.core.sync.StoreHistory
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

class PassServiceHistoryTest {
    private val root: Path = createTempDirectory("passkmp-history")
    private val store = PasswordStore(root)
    private val history = FakeHistory(PlainFiles(store))
    private val crypto = FakeCrypto()
    private val service = PassService(store, crypto, history)
    private val name = name("personal/example.com")
    private val other = name("work/example.org")
    private val filesFailure = GitIoFailure("save", "detail")

    init {
        setRecipients("old@example.invalid")
    }

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun deleteStore() = root.deleteRecursively()

    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun entry(password: String = "pw") = Entry.new(password.toCharArray(), null, null)

    private fun setRecipients(recipient: String) = root.resolve(".gpg-id").writeText("$recipient\n")

    /** What [FakeCrypto] makes of an entry with [password]. */
    private fun encrypted(password: String, recipient: String = "old@example.invalid") =
        "$recipient:${entry(password).toBytes().bytes.decodeToString()}"

    private fun content(name: EntryName) = store.read(name).throwIfError().bytes.decodeToString()

    /** Puts an entry in the store without the service. */
    private fun givenEntry(name: EntryName) =
        store.write(name, Ciphertext(encrypted("pw").encodeToByteArray())).throwIfError()

    @Test
    fun `writing a new entry commits it as added`() = runBlocking<Unit> {
        service.write(name, entry()).throwIfError()

        assertEquals(listOf("Add given password for personal/example.com to store."), history.messages)
        assertEquals(encrypted("pw"), content(name))
        assertTrue(service.exists(name))
        assertFalse(service.exists(other))
    }

    @Test
    fun `writing an existing entry commits it as edited`() = runBlocking<Unit> {
        givenEntry(name)

        service.write(name, entry("changed")).throwIfError()

        assertEquals(listOf("Edit password for personal/example.com using passkmp."), history.messages)
        assertEquals(encrypted("changed"), content(name))
    }

    @Test
    fun `an entry that a sync brings before the write is edited, not added`() = runBlocking<Unit> {
        history.beforeBlock = { givenEntry(name) }

        service.write(name, entry("changed")).throwIfError()

        assertEquals(listOf("Edit password for personal/example.com using passkmp."), history.messages)
    }

    @Test
    fun `deleting commits the removal`() = runBlocking<Unit> {
        givenEntry(name)

        service.delete(name).throwIfError()

        assertEquals(listOf("Remove personal/example.com from store."), history.messages)
        assertFalse(service.exists(name))
    }

    @Test
    fun `moving commits the rename`() = runBlocking<Unit> {
        givenEntry(name)

        service.move(name, other).throwIfError()

        assertEquals(listOf("Rename personal/example.com to work/example.org."), history.messages)
        assertFalse(service.exists(name))
        assertTrue(service.exists(other))
    }

    @Test
    fun `the change and its commit are in the same exclusive block`() = runBlocking<Unit> {
        val before = mutableListOf<List<EntryName>>()
        val after = mutableListOf<List<EntryName>>()
        history.beforeBlock = { before += store.list().throwIfError().names }
        history.afterChange = { after += store.list().throwIfError().names }

        service.write(name, entry()).throwIfError()
        service.move(name, other).throwIfError()
        service.delete(other).throwIfError()

        assertEquals(3, history.blocks)
        assertEquals(listOf(emptyList(), listOf(name), listOf(other)), before)
        assertEquals(listOf(listOf(name), listOf(other), emptyList()), after)
    }

    @Test
    fun `encryption happens before the exclusive block`() = runBlocking<Unit> {
        var isHeld: Boolean? = null
        crypto.onEncrypt = { isHeld = history.isHeld }

        service.write(name, entry()).throwIfError()

        assertEquals(false, isHeld)
    }

    @Test
    fun `an entry is encrypted again when a sync has changed its recipients`() = runBlocking<Unit> {
        val held = mutableListOf<Boolean>()
        crypto.onEncrypt = { held += history.isHeld }
        history.beforeBlock = { if (history.blocks == 1) setRecipients("new@example.invalid") }

        service.write(name, entry()).throwIfError()

        assertEquals(listOf(listOf("old@example.invalid"), listOf("new@example.invalid")), crypto.encryptedTo)
        assertEquals(listOf(false, false), held)
        assertEquals(encrypted("pw", "new@example.invalid"), content(name))
        assertEquals(listOf("Add given password for personal/example.com to store."), history.messages)
        for (plaintext in crypto.plaintexts) assertContentEquals(ByteArray(plaintext.size), plaintext)
    }

    @Test
    fun `nothing is written when a sync has removed the recipients`() = runBlocking<Unit> {
        history.beforeBlock = { root.resolve(".gpg-id").deleteExisting() }

        assertEquals(NoGpgId(name.path).err(), service.write(name, entry()))

        assertFalse(service.exists(name))
        assertEquals(emptyList(), history.messages)
    }

    @Test
    fun `a failed operation commits nothing`() = runBlocking<Unit> {
        givenEntry(name)
        givenEntry(other)
        val missing = name("missing.example.com")

        assertEquals(EntryNotFound(missing.path).err(), service.delete(missing))
        assertEquals(EntryNotFound(missing.path).err(), service.move(missing, name))
        assertEquals(EntryAlreadyExists(other.path).err(), service.move(name, other))
        crypto.failure = RecipientNotFound("old@example.invalid")
        assertEquals(RecipientNotFound("old@example.invalid").err(), service.write(name, entry()))
        crypto.failure = null
        root.resolve("file").writeText("not a directory")
        assertIs<StoreIoFailure>(assertIs<Outcome.Err<*>>(service.write(name("file/example.com"), entry())).error)

        assertEquals(emptyList(), history.messages)
    }

    @Test
    fun `a change that is recorded but not finished is GitIoFailure`() = runBlocking<Unit> {
        history.failure = filesFailure

        assertEquals(filesFailure.err(), service.write(name, entry()))
        assertEquals(encrypted("pw"), content(name))
    }

    @Test
    fun `a rename and a removal that are recorded but not finished are GitIoFailure`() = runBlocking<Unit> {
        givenEntry(name)
        history.failure = filesFailure

        assertEquals(filesFailure.err(), service.move(name, other))
        assertFalse(service.exists(name))
        assertTrue(service.exists(other))

        assertEquals(filesFailure.err(), service.delete(other))
        assertFalse(root.resolve("work").exists())
    }

    @Test
    fun `a change that is refused is StoreIoFailure`() = runBlocking<Unit> {
        givenEntry(name)
        history.refusal = NotChanged("a file is in the way")
        val refused = StoreIoFailure("save", "a file is in the way").err()

        assertEquals(refused, service.write(name, entry("changed")))
        assertEquals(refused, service.move(name, other))
        assertEquals(refused, service.delete(name))

        assertEquals(encrypted("pw"), content(name))
        assertFalse(service.exists(other))
    }

    @Test
    fun `an entry relies on every gpg-id that could apply to it`() = runBlocking<Unit> {
        service.write(name("a/b/c"), entry()).throwIfError()
        assertEquals(listOf("a/b/.gpg-id", "a/.gpg-id", ".gpg-id"), history.relyingOn)

        service.write(name("top"), entry()).throwIfError()
        assertEquals(listOf(".gpg-id"), history.relyingOn)

        service.move(name("a/b/c"), name("d/e")).throwIfError()
        assertEquals(listOf("d/.gpg-id", ".gpg-id"), history.relyingOn)
    }

    @Test
    fun `without a repository, nothing can be changed`() = runBlocking<Unit> {
        givenEntry(name)
        val service = PassService(store, crypto, NoChanges("There is no repository."))
        val refused = StoreIoFailure("save", "There is no repository.").err()

        assertEquals(refused, service.write(name, entry("changed")))
        assertEquals(refused, service.write(other, entry()))
        assertEquals(refused, service.move(name, other))
        assertEquals(refused, service.delete(name))

        assertEquals(encrypted("pw"), content(name))
        assertEquals(listOf(name), store.list().throwIfError().names)
    }

    @Test
    fun `plain files refuse what they can't change, and change nothing`() = runBlocking<Unit> {
        givenEntry(name)
        val content = Ciphertext("content".encodeToByteArray())
        val refused = listOf(
            listOf(FileChange("missing.gpg", null)),
            listOf(FileChange(".gpg-id", content)),
            listOf(FileChange("../outside.gpg", content)),
            listOf(FileChange("missing.gpg", null), FileChange("new.gpg", content)),
        )
        for (changes in refused) {
            val result = PlainFiles(store).exclusive { change("Change", changes) }
            assertIs<NotChanged>(assertIs<Outcome.Err<*>>(result).error)
        }
        assertEquals(listOf(name), store.list().throwIfError().names)
    }

    /** [plain], that records messages, and runs [beforeBlock] as a sync that held the store just before the block. */
    private class FakeHistory(private val plain: PlainFiles) : StoreHistory {
        val messages = mutableListOf<String>()
        var relyingOn = emptyList<String>()
        var blocks = 0
        var isHeld = false
        var beforeBlock: () -> Unit = {}
        var afterChange: () -> Unit = {}

        /** What a change that was made ends with. */
        var failure: GitIoFailure? = null

        /** What a change ends with that isn't made. */
        var refusal: NotChanged? = null

        private inner class Recording(private val scope: StoreHistory.Scope) : StoreHistory.Scope {
            override fun change(
                message: String,
                changes: List<FileChange>,
                relyingOn: List<String>,
            ): Outcome<Unit, ChangeError> {
                assertTrue(isHeld)
                refusal?.let { return it.err() }
                scope.change(message, changes, relyingOn).ifError { return it.err() }
                messages += message
                this@FakeHistory.relyingOn = relyingOn
                afterChange()
                return failure?.err() ?: Unit.ok()
            }
        }

        override suspend fun <T> exclusive(block: StoreHistory.Scope.() -> T): T {
            assertFalse(isHeld, "exclusive isn't reentrant")
            blocks++
            beforeBlock()
            isHeld = true
            try {
                return plain.exclusive { Recording(this).block() }
            } finally {
                isHeld = false
            }
        }
    }

    /** "Encrypts" to the recipients, a colon and the plaintext. */
    private class FakeCrypto : EntryCrypto {
        val encryptedTo = mutableListOf<List<String>>()
        val plaintexts = mutableListOf<ByteArray>()
        var onEncrypt: () -> Unit = {}
        var failure: EncryptError? = null

        override fun encrypt(
            plaintext: Plaintext,
            recipients: List<String>,
            allowExpired: Boolean,
        ): Outcome<Ciphertext, EncryptError> {
            onEncrypt()
            encryptedTo += recipients
            plaintexts += plaintext.bytes
            failure?.let { return it.err() }
            return Ciphertext("${recipients.joinToString()}:".encodeToByteArray() + plaintext.bytes).ok()
        }

        override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean) = error("unused")
        override fun isIntegrityProtected(ciphertext: Ciphertext) = error("unused")
        override fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration) = error("unused")
    }
}
