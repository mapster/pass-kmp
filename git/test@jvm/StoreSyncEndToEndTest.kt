package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.StoreListing
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.CloneError
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.SyncResult.Conflicted
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.sync.SyncService
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The whole chain as an app puts it together, on devices that each have a card with the same key. */
@Timeout(60)
class StoreSyncEndToEndTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private val apps = mutableListOf<App>()

    /** A store made elsewhere, with [EXISTING] in it. */
    @BeforeEach
    fun startServer(): Unit = runBlocking {
        server = GitTestServer(directory.resolve("remote.git"), sshPublicKey(testKey))
        val noCard = CardSession(SimCardConnector(null), object : PinProvider {
            override suspend fun requestPin(request: PinRequest): Pin? = error("not needed")
        })
        val existing = Plaintext("existing\n".encodeToByteArray()).use { plaintext ->
            PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), noCard)
                .encrypt(plaintext, listOf(testKey.recipient), allowExpired = false).throwIfError()
        }
        server.repository.commitFiles(
            "main",
            file(".gpg-id", "${testKey.recipient}\n"),
            RemoteFile(".gpg-identities/test.asc", testKey.publicArmored()),
            RemoteFile("$EXISTING.gpg", existing.bytes),
        )
    }

    @AfterEach
    fun close() {
        for (app in apps) app.close()
        server.close()
    }

    /** The app running on [device], from its start. What it keeps between runs is in files named after the device. */
    private inner class App(device: String) : AutoCloseable {
        private val target = directory.resolve(device)
        private val identityFile = directory.resolve("$device-identity")
        private val hosts = KnownHosts(directory.resolve("$device-hosts"))
        private val author = CommitIdentity("pass-kmp test", "test@example.invalid")

        /** How many times the user was asked for the PIN. */
        val pinPrompts = AtomicInteger()
        private val prompt = object : PinProvider {
            override suspend fun requestPin(request: PinRequest): Pin? {
                pinPrompts.incrementAndGet()
                return rightPin()
            }
        }
        private val session = CardSession(
            SimCardConnector(SoftwareOpenPgpCard(testKey)),
            CachingPinProvider(prompt, PinCachePolicy.DESKTOP_DEFAULT),
        )

        private lateinit var repository: GitStoreRepository
        private lateinit var crypto: PassCrypto
        lateinit var service: PassService
            private set
        lateinit var sync: SyncService
            private set

        init {
            apps += this
        }

        /** Sets the device up: reads the card, trusts the server and clones. */
        suspend fun firstRun() {
            identityFile.writeText(CardSshIdentity.read(session).throwIfError().toLine())

            val unknown = assertIs<UnknownHostKey>(assertIs<Outcome.Err<*>>(clone()).error)
            assertEquals(server.hostKey("ssh-ed25519"), unknown)
            assertEquals(0, pinPrompts.get(), "nothing so far needs the PIN")
            hosts.trust(unknown).throwIfError()

            use(clone().throwIfError())
        }

        /** Starts with what [firstRun] left on the device. */
        fun start() = use(GitStoreRepository.open(target, author, access()).throwIfError())

        private suspend fun clone(): Outcome<GitStoreRepository, CloneError> =
            GitStoreRepository.clone(server.remote, target, author, access())

        private fun access(): GitAccess {
            val identity = checkNotNull(CardSshIdentity.parse(identityFile.readText()))
            val credentials = object : GitCredentialProvider {
                override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(session, identity)).ok()
            }
            return GitAccess(credentials, hosts)
        }

        private fun use(opened: GitStoreRepository) {
            repository = opened
            val store = PasswordStore(target)
            val keyring = PublicKeyring.load(store.publicKeyFiles().throwIfError())
            crypto = PassCrypto(keyring, setOf(testKey.primaryFingerprint), session)
            service = PassService(store, crypto, history = opened)
            sync = SyncService(opened)
        }

        suspend fun write(name: EntryName, content: String) {
            val entry = Plaintext(content.encodeToByteArray()).use(Entry::parse)
            if (service.exists(name)) service.edit(name, entry, service.versionOf(name).throwIfError()).throwIfError()
            else service.create(name, entry).throwIfError()
            entry.clear()
            sync.refresh()
        }

        suspend fun read(name: EntryName): String {
            val entry = service.read(name).throwIfError()
            return entry.toBytes().use { it.bytes.decodeToString() }.also { entry.clear() }
        }

        /** What [side] has of a file in conflict, decrypted. */
        suspend fun readVersion(file: ConflictedFile, side: ConflictSide): String {
            val version: Ciphertext = assertNotNull(repository.conflictVersion(file, side).throwIfError())
            return crypto.decrypt(version, allowUnprotected = false).throwIfError()
                .use { it.bytes.decodeToString() }
        }

        override fun close() {
            if (::repository.isInitialized) repository.close()
        }
    }

    @Test
    fun `two devices share a store, and settle a conflict`() = runBlocking<Unit> {
        val a = App("a").apply { firstRun() }
        val b = App("b").apply { firstRun() }
        for (app in listOf(a, b)) {
            assertEquals(StoreListing(listOf(existing), emptyList()).ok(), app.service.list())
            assertEquals("existing\n", app.read(existing))
        }

        a.write(name, "first\nlogin: alice\n")
        assertEquals(1, a.sync.state.value.unpushed)
        assertEquals(Synced(pulled = 0, pushed = 1).ok(), a.sync.sync())
        assertEquals(0, a.sync.state.value.unpushed)
        assertEquals(Synced(pulled = 1, pushed = 0).ok(), b.sync.sync())
        assertEquals("first\nlogin: alice\n", b.read(name))

        a.write(name, "from a\n")
        b.write(name, "from b\n")
        assertEquals(Synced(pulled = 0, pushed = 1).ok(), a.sync.sync())
        assertIs<Conflicted>(b.sync.sync().throwIfError())
        val conflict = b.sync.state.value.conflicts.single()
        assertEquals(name, conflict.entry)
        assertEquals("from b\n", b.read(name))
        assertEquals("from b\n", b.readVersion(conflict, ConflictSide.LOCAL))
        assertEquals("from a\n", b.readVersion(conflict, ConflictSide.REMOTE))

        // B's edit and the merge.
        val resolved = b.sync.resolve(mapOf(conflict to ConflictSide.LOCAL))
        assertEquals(Synced(pulled = 1, pushed = 2).ok(), resolved)
        assertEquals(emptyList(), b.sync.state.value.conflicts)
        assertEquals("from b\n", b.read(name))

        assertEquals(Synced(pulled = 2, pushed = 0).ok(), a.sync.sync())
        assertEquals("from b\n", a.read(name))
        for (app in listOf(a, b)) {
            assertNull(app.sync.state.value.lastError)
            assertEquals(0, app.sync.state.value.unpushed)
            assertEquals(1, app.pinPrompts.get())
        }
    }

    @Test
    fun `an app that is started again has its store, and what it didn't push`() = runBlocking<Unit> {
        val before = App("a").apply { firstRun() }
        before.write(name, "offline\n")
        before.close()

        val after = App("a").apply { start() }

        assertEquals(1, after.sync.state.value.unpushed)
        assertEquals("offline\n", after.read(name))
        assertEquals(Synced(pulled = 0, pushed = 1).ok(), after.sync.sync())
        assertEquals(1, after.pinPrompts.get())
        assertEquals(setOf(".gpg-id", ".gpg-identities/test.asc", "$EXISTING.gpg", "$NAME.gpg"), serverPaths())
    }

    private fun serverPaths(): Set<String> = server.repository.files().keys

    private companion object {
        const val EXISTING = "personal/example.org"
        const val NAME = "personal/example.com"
        val existing = EntryName.parse(EXISTING).throwIfError()
        val name = EntryName.parse(NAME).throwIfError()
        val testKey = TestKeys.rsa()
    }
}
