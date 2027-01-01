package no.rosbach.pass.app.store

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.store.KeyWarning.Expired
import no.rosbach.pass.app.store.KeyWarning.ExpiresSoon
import no.rosbach.pass.app.store.KeyWarning.NotFound
import no.rosbach.pass.app.store.KeyWarning.Revoked
import no.rosbach.pass.app.store.KeyWarning.Untrusted
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.StoreListing
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.SubkeyUsage.AUTHENTICATION
import no.rosbach.pass.crypto.keys.SubkeyUsage.ENCRYPTION
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.git.CommitIdentity
import no.rosbach.pass.git.GitCredentialProvider
import no.rosbach.pass.git.GitStoreRepository
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.revwalk.RevWalk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** A store is a plain directory where git doesn't matter, and otherwise a clone from a real SSH server. */
@Timeout(60)
class StoreSessionTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(Dispatchers.Default)
    private val clock = object : Clock {
        @Volatile
        var time = Clock.System.now()

        override fun now(): Instant = time
    }
    private val paths by lazy { AppPaths(directory) }
    private val settings by lazy {
        SettingsFile.open(paths).throwIfError().also { trust(it, testKey) }
    }
    private val knownHosts by lazy { KnownHosts(paths.knownHosts) }
    private val card by lazy {
        CardAccess(SimCardConnector(SoftwareOpenPgpCard(testKey)), settings.current, scope, clock).also { card ->
            val _ = scope.launch {
                card.prompt.collect { prompt ->
                    if (prompt == null) return@collect
                    prompts.incrementAndGet()
                    prompt.submit(Pin("123456".toCharArray()))
                }
            }
        }
    }

    /** How many times the user was asked for the PIN. */
    private val prompts = AtomicInteger()
    private val open = mutableListOf<AutoCloseable>()

    @AfterEach
    fun close() {
        for (each in open.reversed()) each.close()
        scope.cancel()
    }

    private fun trust(settings: SettingsFile, vararg keys: TestKey) =
        settings.update { it.copy(trustedKeys = keys.map(TestKey::recipient).toSet()) }.throwIfError()

    private suspend fun tryOpen() = StoreSession.open(paths, settings, card, knownHosts, clock)

    private suspend fun open(): StoreSession = tryOpen().throwIfError().also { open += it }

    /** The files of a store with [entries], for [keys]. */
    private fun files(vararg keys: TestKey, entries: List<String> = listOf(NAME)): Array<RemoteFile> {
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), card.session)
        val encrypted = entries.map { path ->
            val ciphertext = Plaintext("secret of $path\n".encodeToByteArray())
                .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
            RemoteFile("$path.gpg", ciphertext.bytes)
        }
        val keyFiles = keys.mapIndexed { i, key -> RemoteFile(".gpg-identities/$i.asc", key.publicArmored()) }
        val gpgId = file(".gpg-id", keys.joinToString("") { it.recipient + "\n" })
        return (encrypted + keyFiles + gpgId).toTypedArray()
    }

    /** Puts [files] in the store, which isn't a clone. */
    private fun write(vararg files: RemoteFile) {
        for (file in files) paths.store.resolve(file.path).apply { parent.createDirectories() }.writeBytes(file.content)
    }

    /** A clone of a server that has [files]. */
    @IgnorableReturnValue
    private suspend fun clone(vararg files: RemoteFile): GitTestServer {
        val identity = CardSshIdentity.read(card.session).throwIfError()
        settings.update { it.copy(cardIdentity = identity.toLine()) }.throwIfError()
        val server = GitTestServer(directory.resolve("remote.git"), identity.publicKey).also { open += it }
        server.repository.commitFiles("main", *files)
        knownHosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(card.session, identity)).ok()
        }
        val setup = CommitIdentity("setup", "setup@example.invalid")
        GitStoreRepository.clone(server.remote, paths.store, setup, GitAccess(credentials, knownHosts))
            .throwIfError().close()
        return server
    }

    private suspend fun StoreSession.password(path: String = NAME): String {
        val entry = passwords.read(EntryName.parse(path).throwIfError()).throwIfError()
        return entry.toBytes().use { it.bytes.decodeToString() }.also { entry.clear() }
    }

    @Test
    @DisabledOnOs(OS.MAC, OS.WINDOWS, disabledReason = "Names that differ only in case are one file there")
    fun `an entry can be listed and read`() = runBlocking {
        clone(*files(testKey, entries = listOf(NAME, "Work/a/b", "top", "work/c")))

        val session = open()

        assertNull(session.syncProblem)
        assertNotNull(session.sync)
        val names = listOf(NAME, "top", "Work/a/b", "work/c").map { EntryName.parse(it).throwIfError() }
        assertEquals(StoreListing(names, emptyList()), session.listing.value)
        assertEquals(listOf("personal", "Work", "work"), session.profiles.value)
        assertEquals(emptyList(), session.keyWarnings.value)
        assertEquals("secret of $NAME\n", session.password())
    }

    @Test
    @DisabledOnOs(OS.MAC, OS.WINDOWS, disabledReason = "Names that differ only in case are one file there")
    fun `profiles are sorted by their own names`() = runBlocking {
        // As whole paths, `work-old/a` comes before `work/a`.
        write(*files(testKey, entries = listOf("work/a", "work-old/a", "Work/a", "a/b")))

        assertEquals(listOf("a", "Work", "work", "work-old"), open().profiles.value)
    }

    @Test
    fun `a store that can't be opened as a repository can still be read`() = runBlocking {
        clone(*files(testKey))
        paths.store.resolve(".git/HEAD").deleteExisting()

        val session = open()

        assertNull(session.sync)
        val problem = assertIs<NotAClone>(session.syncProblem)
        val name = EntryName.parse(NAME).throwIfError()
        val refused = StoreIoFailure("save", problem.detail).err()
        val [passwords, seen] = session.passwords to session.passwords.versionOf(name).throwIfError()
        val new = EntryName.parse("personal/new.example.com").throwIfError()
        val entry = Entry.new("new".toCharArray(), login = null, url = null)
        assertEquals(refused, passwords.create(new, entry))
        assertEquals(refused, passwords.edit(name, entry, seen))
        assertEquals(refused, passwords.move(name, new))
        assertEquals(refused, passwords.delete(name, seen))
        assertEquals(seen.ok(), passwords.versionOf(name))
        assertFalse(passwords.exists(new))
        assertEquals("secret of $NAME\n", session.password())
        assertEquals(Unit.ok(), session.refresh())
    }

    @Test
    fun `a remote that can't be used doesn't keep the store from being read`() = runBlocking {
        clone(*files(testKey))
        val config = paths.store.resolve(".git/config")
        config.writeText(config.readText().replace("ssh://", "https://"))

        val session = open()

        assertNull(session.sync)
        assertIs<UnsupportedRemote>(session.syncProblem)
        assertEquals("secret of $NAME\n", session.password())
    }

    @Test
    fun `a store that isn't there is an error`() = runBlocking<Unit> {
        assertIs<StoreIoFailure>(assertIs<Outcome.Err<*>>(tryOpen()).error)
    }

    @Test
    fun `a renewed key that a sync brought is used after refresh`() = runBlocking {
        val created = clock.now() - 100.days
        val old = TestKeys.rsa(bits = 1024, keyCreated = created, encryptionExpiresAfter = 50.days)
        val renewed = TestKeys.renewed(old, 500.days, signedAt = clock.now() - 1.days)
        trust(settings, testKey, old)
        val server = clone(*files(testKey, old))
        val session = open()
        val expired = session.keyWarnings.value.single()
        assertEquals(old.recipient, assertIs<Expired>(expired).recipient)

        server.repository.commitFiles("main", *files(testKey, renewed, entries = listOf(NAME, "new/entry")))
        assertEquals(Synced(pulled = 1, pushed = 0).ok(), session.sync?.sync())
        assertEquals(listOf(expired), session.keyWarnings.value)
        assertEquals(Unit.ok(), session.refresh())

        assertEquals(emptyList(), session.keyWarnings.value)
        assertEquals(listOf("new", "personal"), session.profiles.value)
        assertEquals("secret of new/entry\n", session.password("new/entry"))
    }

    @Test
    fun `a key that expires while the app runs shows after refresh`() = runBlocking<Unit> {
        write(*files(testKey))
        val session = open()
        assertEquals(emptyList(), session.keyWarnings.value)

        clock.time += 350.days
        session.refresh().throwIfError()
        assertIs<ExpiresSoon>(session.keyWarnings.value.single())
        clock.time += 50.days
        session.refresh().throwIfError()
        assertIs<Expired>(session.keyWarnings.value.single())
    }

    /** Syncs a change, and returns who committed it. */
    private suspend fun GitTestServer.committer(): String {
        open().use { session ->
            checkNotNull(session.repository).exclusive {
                val content = Ciphertext("changed".encodeToByteArray())
                change("Save it", listOf(FileChange("personal/example.org.gpg", content)))
            }.throwIfError()
            assertEquals(Synced(pulled = 0, pushed = 1).ok(), session.sync?.sync())
        }
        val tip = repository.resolve("refs/heads/main")
        return RevWalk(repository).use { it.parseCommit(tip).authorIdent }.run { "$name <$emailAddress>" }
    }

    @Test
    fun `commits are made by the user ID of the trusted key`() = runBlocking {
        assertEquals("pass-kmp test <test@example.invalid>", clone(*files(testKey)).committer())
    }

    @Test
    fun `of several trusted keys, the one on the card makes the commits`() = runBlocking {
        val other = TestKeys.rsa(bits = 1024, uid = "someone else <else@example.invalid>")
        trust(settings, other, testKey)

        assertEquals("pass-kmp test <test@example.invalid>", clone(*files(other, testKey)).committer())
    }

    @Test
    fun `commits are made by passkmp when no trusted key has a user ID to use`() = runBlocking {
        val nameless = TestKeys.rsa(bits = 1024, uid = "no address")
        trust(settings, nameless)

        assertEquals("passkmp <passkmp@localhost>", clone(*files(testKey, nameless)).committer())
    }

    @Test
    fun `every kind of key trouble gives its warning`() = runBlocking {
        fun key(expiresAfter: Int? = null, revoked: Boolean = false, primaryExpiresAfter: Int? = null) = TestKeys.rsa(
            bits = 1024,
            keyCreated = Instant.fromEpochSeconds(clock.now().epochSeconds) - 100.days,
            encryptionExpiresAfter = expiresAfter?.days,
            revokeEncryption = revoked,
            primaryExpiresAfter = primaryExpiresAfter?.days,
        )
        val today = Instant.fromEpochSeconds(clock.now().epochSeconds)
        clock.time = today
        val missing = "0123456789ABCDEF0123456789ABCDEF01234567"
        val untrusted = key()
        val revoked = key(revoked = true)
        val expired = key(expiresAfter = 90)
        val whollyExpired = key(primaryExpiresAfter = 80)
        val soon = key(expiresAfter = 130)
        val fine = key(expiresAfter = 200)
        val trusted = arrayOf(revoked, expired, whollyExpired, soon, fine)
        write(*files(untrusted, *trusted))
        // Recipients of a folder count as well.
        write(file("work/.gpg-id", "$missing\n${fine.recipient}\n"))
        trust(settings, *trusted)

        val expected = listOf(
            NotFound(missing),
            Untrusted(untrusted.recipient, untrusted.primaryFingerprint),
            Revoked(revoked.recipient, ENCRYPTION),
            Expired(whollyExpired.recipient, ENCRYPTION, today - 20.days),
            Expired(expired.recipient, ENCRYPTION, today - 10.days),
            Expired(whollyExpired.recipient, AUTHENTICATION, today - 20.days),
            ExpiresSoon(soon.recipient, ENCRYPTION, today + 30.days, 30),
        )
        val session = open()
        assertEquals(expected, session.keyWarnings.value)

        settings.update { it.copy(expiryWarningDays = 29) }.throwIfError()
        session.refresh().throwIfError()
        assertEquals(expected.dropLast(1), session.keyWarnings.value)
    }

    @Test
    fun `a key that isn't trusted is Untrusted even when it is valid`() = runBlocking {
        settings.update { it.copy(trustedKeys = emptySet()) }.throwIfError()
        write(*files(testKey))
        val session = open()
        val untrusted = Untrusted(testKey.recipient, testKey.primaryFingerprint)
        assertEquals(listOf<KeyWarning>(untrusted), session.keyWarnings.value)

        trust(settings, testKey)
        session.refresh().throwIfError()

        assertEquals(emptyList(), session.keyWarnings.value)
    }

    @Test
    fun `a damaged key file doesn't stop the others from being used`() = runBlocking {
        write(*files(testKey))
        write(
            file(".gpg-identities/00.asc", "-----BEGIN PGP PUBLIC KEY BLOCK-----\n\nAAAA\n"),
            RemoteFile(".gpg-identities/01.gpg", testKey.publicRing.encoded.copyOf(300)),
        )

        assertEquals(emptyList(), open().keyWarnings.value)
    }

    private inline fun withoutAccess(path: Path, block: () -> Unit) {
        assumeTrue("posix" in path.fileSystem.supportedFileAttributeViews())
        path.setPosixFilePermissions(PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(Files.isReadable(path))
            block()
        } finally {
            path.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `a folder that can't be read hides neither the entries nor the key warnings of the rest`() = runBlocking {
        settings.update { it.copy(trustedKeys = emptySet()) }.throwIfError()
        write(*files(testKey, entries = listOf(NAME, "work/a")))
        withoutAccess(paths.store.resolve("work")) {
            val session = open()

            assertEquals(listOf("work"), session.listing.value.unreadable)
            assertEquals(listOf("personal"), session.profiles.value)
            assertIs<Untrusted>(session.keyWarnings.value.single())
            assertEquals(Unit.ok(), session.refresh())
        }
    }

    @Test
    fun `keys that can't be read fail a refresh, which keeps the old ones, but not open`() = runBlocking {
        write(*files(testKey))
        val session = open()
        withoutAccess(paths.store.resolve(".gpg-identities")) {
            write(*files(testKey, entries = listOf("new/entry")).take(1).toTypedArray())
            assertIs<StoreIoFailure>(assertIs<Outcome.Err<*>>(session.refresh()).error)
            assertEquals(listOf("new", "personal"), session.profiles.value)
            assertEquals(emptyList(), session.keyWarnings.value)

            val second = open()
            assertEquals(listOf<KeyWarning>(NotFound(testKey.recipient)), second.keyWarnings.value)
            assertEquals("secret of $NAME\n", second.password())
        }
    }

    @Test
    fun `reading and refreshing at the same time`() = runBlocking {
        write(*files(testKey))
        val session = open()

        val refreshes = List(20) { async(Dispatchers.Default) { session.refresh() } }
        val reads = List(20) { async(Dispatchers.Default) { session.password() } }

        assertTrue(refreshes.awaitAll().all { it == Unit.ok() })
        assertEquals(setOf("secret of $NAME\n"), reads.awaitAll().toSet())
        assertEquals(1, prompts.get())
        assertEquals(emptyList(), session.keyWarnings.value)
    }

    @Test
    fun `a sync that may not prompt doesn't`() = runBlocking {
        val server = clone(*files(testKey))
        card.clearPin().join()
        prompts.set(0)
        val session = open()

        session.syncMayPrompt = false
        assertEquals(PinEntryCancelled.err(), session.sync?.sync())
        assertEquals(0, prompts.get())
        assertEquals(1, server.authentications, "only the clone logged in")

        session.syncMayPrompt = true
        assertEquals(Synced(pulled = 0, pushed = 0).ok(), session.sync?.sync())
        assertEquals(1, prompts.get())
    }

    @Test
    fun `without a usable card in the settings only the sync fails, until there is one`() = runBlocking {
        val server = clone(*files(testKey))
        val identity = settings.current.value.cardIdentity
        val connections = server.connections
        settings.update { it.copy(cardIdentity = "not a key") }.throwIfError()
        val session = open()

        assertEquals("secret of $NAME\n", session.password())
        for (line in listOf("not a key", null)) {
            settings.update { it.copy(cardIdentity = line) }.throwIfError()
            assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(session.sync?.sync()).error)
        }
        assertEquals(connections, server.connections)

        settings.update { it.copy(cardIdentity = identity) }.throwIfError()
        assertEquals(Synced(pulled = 0, pushed = 0).ok(), session.sync?.sync())
    }

    @Test
    fun `closing twice does nothing`() = runBlocking {
        clone(*files(testKey))
        val session = open()

        session.close()
        session.close()

        // Nothing is left that would keep it from being opened again.
        assertNull(open().syncProblem)
    }

    private companion object {
        const val NAME = "personal/example.com"
        val testKey = TestKeys.rsa()
    }
}
