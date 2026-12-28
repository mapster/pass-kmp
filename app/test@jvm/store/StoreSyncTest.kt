package no.rosbach.pass.app.store

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.ChangeError
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NoAuthenticationKey
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.RemoteRejected
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.git.CommitIdentity
import no.rosbach.pass.git.GitCredentialProvider
import no.rosbach.pass.git.GitStoreRepository
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.transport.PreReceiveHook
import org.eclipse.jgit.transport.ReceiveCommand
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.PosixFilePermissions.asFileAttribute
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Against a real SSH server. The entries aren't encrypted, as nothing here reads one. */
@Timeout(30)
class StoreSyncTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(Dispatchers.Default)
    private val clock = object : Clock {
        @Volatile
        var time = Clock.System.now()

        override fun now(): Instant = time
    }
    private val paths by lazy { AppPaths(directory) }
    private val settings by lazy { SettingsFile.open(paths).throwIfError() }
    private val knownHosts by lazy { KnownHosts(paths.knownHosts) }
    private val reader = SimCardConnector(SoftwareOpenPgpCard(testKey))

    /** What the user answers when asked for the PIN. */
    @Volatile
    private var pin = "123456"

    /** How many times the card was opened, and the user was asked for the PIN. */
    private val cardUses = AtomicInteger()
    private val prompts = AtomicInteger()
    private val card by lazy {
        val connector = CardConnector {
            cardUses.incrementAndGet()
            reader.open()
        }
        CardAccess(connector, settings.current, scope, clock).also { card ->
            val _ = scope.launch {
                card.prompt.collect { prompt ->
                    if (prompt == null) return@collect
                    prompts.incrementAndGet()
                    prompt.submit(Pin(pin.toCharArray()))
                }
            }
        }
    }

    private lateinit var server: GitTestServer
    private lateinit var store: StoreSession
    private lateinit var sync: StoreSync
    private val open = mutableListOf<AutoCloseable>()

    /** Lets go of whatever a hook of the server waits for. */
    private val release = CountDownLatch(1)

    @AfterEach
    fun close() {
        release.countDown()
        for (each in open.reversed()) each.close()
        scope.cancel()
    }

    /** Clones a store with one entry, calls [prepare], and opens it. The PIN is cached, and nothing has been synced. */
    private suspend fun start(prepare: () -> Unit = {}) {
        val identity = CardSshIdentity.read(card.session).throwIfError()
        settings.update { it.copy(cardIdentity = identity.toLine()) }.throwIfError()
        server = GitTestServer(directory.resolve("remote.git"), identity.publicKey).also { open += it }
        commit("personal/example.com")
        knownHosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(card.session, identity)).ok()
        }
        val setup = CommitIdentity("setup", "setup@example.invalid")
        GitStoreRepository.clone(server.remote, paths.store, setup, GitAccess(credentials, knownHosts))
            .throwIfError().close()
        prepare()
        store = StoreSession.open(paths, settings, card, knownHosts, clock).throwIfError().also { open += it }
        sync = StoreSync(store, card, settings, knownHosts, Associations(paths))
        assertTrue(card.pinCached.value)
        prompts.set(0)
        cardUses.set(0)
    }

    /** Makes a commit on the server, after which the store has [entries]. */
    @IgnorableReturnValue
    private fun commit(vararg entries: String, content: String? = null) =
        server.repository.commitFiles("main", *entries.map { file("$it.gpg", content ?: it) }.toTypedArray())

    /** Commits an entry in the clone, as a save would. */
    private suspend fun save(entry: String) = checkNotNull(store.repository).exclusive {
        change("Save it", listOf(FileChange("$entry.gpg", Ciphertext(entry.encodeToByteArray()))))
    }.throwIfError()

    private fun listed(): List<String> = store.listing.value.names.map { it.path }

    private fun lastError() = store.sync?.state?.value?.lastError

    private suspend fun forgetPin() {
        card.clearPin().join()
        cardUses.set(0)
    }

    private suspend fun cachePin() {
        card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }.throwIfError()
        prompts.set(0)
    }

    /** Runs [block], and checks that it neither used the server nor asked for the PIN. */
    private suspend fun quietly(block: suspend () -> Unit) {
        val connections = server.connections
        block()
        assertEquals(connections, server.connections)
        assertEquals(0, prompts.get())
    }

    @Test
    fun `on a computer, a wrong PIN ends the sync`() = runBlocking {
        start()
        forgetPin()
        pin = "000000"
        assertIs<Outcome.Err<*>>(sync.now())
        assertEquals(1, prompts.get())
        assertNull(card.prompt.value)
    }

    // In the background.

    @Test
    fun `a background sync does nothing without a cached PIN`() = runBlocking {
        start()
        forgetPin()

        quietly { sync.inBackground() }

        assertEquals(0, cardUses.get())
        assertNull(lastError())
    }

    @Test
    fun `a background sync does nothing without a card`() = runBlocking {
        start()
        reader.card = null

        quietly { sync.inBackground() }

        assertNull(lastError())
    }

    @Test
    fun `a background sync does nothing within ten minutes of the last`() = runBlocking {
        start()
        assertEquals(Synced(pulled = 0, pushed = 0).ok(), sync.now())
        commit("personal/example.com", "new/entry")
        cardUses.set(0)

        clock.time += 10.minutes
        quietly { sync.inBackground() }
        assertEquals(0, cardUses.get())

        clock.time += 1.minutes
        sync.inBackground()
        assertEquals(listOf("new/entry", "personal/example.com"), listed())
    }

    @Test
    fun `how long that is can be changed in the settings`() = runBlocking {
        start()
        sync.inBackground()
        commit("new/entry")
        clock.time += 3.minutes

        settings.update { it.copy(syncAfterMinutes = 3) }.throwIfError()
        quietly { sync.inBackground() }
        settings.update { it.copy(syncAfterMinutes = 2) }.throwIfError()
        sync.inBackground()

        assertEquals(listOf("new/entry"), listed())
    }

    @Test
    fun `a background sync brings new entries into the listing`() = runBlocking {
        start()
        commit("personal/example.com", "new/entry")

        sync.inBackground()

        assertEquals(listOf("new/entry", "personal/example.com"), listed())
        assertEquals(listOf("new", "personal"), store.profiles.value)
        assertEquals(0, prompts.get())
    }

    @Test
    fun `a background sync that finds the PIN gone ends quietly, and the next one needn't wait`() = runBlocking {
        start()
        commit("new/entry")
        server.beforeAuthentication = { card.clearPin() }

        sync.inBackground()

        assertEquals(0, prompts.get())
        assertNull(lastError())
        assertEquals(listOf("personal/example.com"), listed())

        server.beforeAuthentication = {}
        cachePin()
        sync.inBackground()
        assertEquals(listOf("new/entry"), listed())
    }

    @Test
    fun `an error in the background is in the state`() = runBlocking<Unit> {
        start()
        server.acceptedKey = null

        sync.inBackground()

        assertIs<AuthenticationRejected>(lastError())
        quietly { sync.inBackground() }
    }

    @Test
    fun `files that were changed outside the app are never pushed, and syncing goes on once they are back`() =
        runBlocking {
            start()
            val file = paths.store.resolve("personal/example.com.gpg")
            val stray = paths.store.resolve("notes.txt").apply { writeText("mine") }
            file.deleteExisting()
            val tip = commit("personal/example.com", "new/entry")
            val refused = FilesChangedOutside("${paths.store}", listOf("notes.txt", "personal/example.com.gpg"))

            sync.inBackground()
            assertEquals(refused, lastError())
            assertEquals(refused.err(), sync.now())
            assertEquals(tip, server.repository.resolve("refs/heads/main"))
            assertFalse(file.exists())

            // As `git restore` does.
            Git.open(paths.store.toFile()).use { val _ = it.checkout().setAllPaths(true).call() }
            stray.deleteExisting()
            assertEquals(Synced(pulled = 1, pushed = 0).ok(), sync.now())
            assertNull(lastError())
            assertEquals(listOf("new/entry", "personal/example.com"), listed())
        }

    // One sync at a time.

    @Test
    fun `a background sync does nothing while another sync runs`() = runBlocking {
        start()
        val reached = CompletableDeferred<Unit>()
        server.beforeCommand = {
            reached.complete(Unit)
            release.await()
        }
        val running = async(Dispatchers.Default) { sync.now() }
        reached.await()
        cardUses.set(0)

        quietly { sync.inBackground() }

        assertEquals(0, cardUses.get())
        assertTrue(running.isActive)
        release.countDown()
        assertEquals(Synced(pulled = 0, pushed = 0).ok(), running.await())
    }

    @Test
    fun `a sync that waits for one in the background may ask for the PIN, and that one still may not`() = runBlocking {
        start()
        val reached = CompletableDeferred<Unit>()
        server.beforeAuthentication = {
            if (reached.complete(Unit)) {
                release.await()
                card.clearPin()
            }
        }
        val background = async(Dispatchers.Default) { sync.inBackground() }
        reached.await()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { sync.now() }
        release.countDown()

        background.await()
        assertEquals(Synced(pulled = 0, pushed = 0).ok(), waiting.await())
        assertEquals(1, prompts.get())
    }

    @Test
    fun `after a background sync was cancelled, the next may ask for the PIN`() = runBlocking {
        start()
        val reached = CompletableDeferred<Unit>()
        server.beforeCommand = {
            reached.complete(Unit)
            release.await()
        }
        val background = launch(Dispatchers.Default) { sync.inBackground() }
        reached.await()
        background.cancelAndJoin()
        release.countDown()
        forgetPin()

        assertEquals(Synced(pulled = 0, pushed = 0).ok(), sync.now())
        assertEquals(1, prompts.get())
    }

    // After a sync.

    @Test
    fun `what was pulled is in the listing also when the push failed`() = runBlocking<Unit> {
        start()
        save("mine")
        commit("personal/example.com", "new/entry")
        server.configureReceive = {
            preReceiveHook = PreReceiveHook { _, commands ->
                for (each in commands) each.setResult(ReceiveCommand.Result.REJECTED_OTHER_REASON, "no")
            }
        }

        assertIs<RemoteRejected>(assertIs<Outcome.Err<*>>(sync.now()).error)

        assertEquals(listOf("mine", "new/entry", "personal/example.com"), listed())
    }

    @Test
    fun `what was pulled is in the listing also when the sync was cancelled after that`() = runBlocking {
        start()
        save("mine")
        commit("personal/example.com", "new/entry")
        val reached = CompletableDeferred<Unit>()
        server.beforeCommand = {
            if (it.startsWith("git-receive-pack")) {
                reached.complete(Unit)
                release.await()
            }
        }
        val running = launch(Dispatchers.Default) { val _ = sync.now() }
        reached.await()
        running.cancelAndJoin()

        assertEquals(listOf("mine", "new/entry", "personal/example.com"), listed())
    }

    /** Few packs are too many for this clone. */
    private fun packEagerly(more: String = "") =
        paths.store.resolve(".git/config").appendText("[gc]\n\tautoPackLimit = 1\n$more")

    private fun packs() = paths.store.resolve(".git/objects/pack").listDirectoryEntries("*.pack").size

    /** Syncs until there are several packs, all of them old enough for gc to delete. */
    private suspend fun pileUp() {
        for (count in 1..3) {
            commit("personal/example.com", "new/$count")
            assertEquals(Synced(pulled = 1, pushed = 0).ok(), sync.now())
        }
        val longAgo = FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(60)))
        val files = Files.walk(paths.store.resolve(".git/objects")).use { it.toList() }
        for (file in files) if (Files.isRegularFile(file)) Files.setLastModifiedTime(file, longAgo)
        assertEquals(4, packs())
        clock.time += 11.minutes
    }

    @Test
    fun `after a sync, the store is tidied`() = runBlocking {
        start { packEagerly() }
        pileUp()

        sync.inBackground()

        assertEquals(1, packs())
    }

    @Test
    fun `when the store can't be tidied, the sync has succeeded all the same`() = runBlocking {
        start { packEagerly("\tpruneExpire = nonsense\n") }
        pileUp()

        sync.inBackground()

        assertIs<Outcome.Err<*>>(store.repository?.tidy())
        assertNull(lastError())
        assertEquals(clock.time, store.sync?.state?.value?.lastSynced)
    }

    // After a change here.

    /** As [save], and counts it, as every change does. */
    private suspend fun change(entry: String) {
        save(entry)
        store.sync?.refresh()
    }

    private fun isPushed(entry: String): Boolean = store.sync?.state?.value?.unpushed == 0 &&
        TreeWalk.forPath(server.repository, "$entry.gpg", server.repository.resolve("refs/heads/main^{tree}")) != null

    @Test
    fun `a change is synced though the last sync was a minute ago`() = runBlocking {
        start()
        val _ = sync.now().throwIfError()
        clock.time += 1.minutes
        change("mine")

        sync.afterChange()

        assertTrue(isPushed("mine"))
        assertEquals(0, prompts.get())
        // There is nothing left to do.
        quietly { sync.afterChange() }
    }

    @Test
    fun `a change is synced, but not without a PIN or a card`() = runBlocking {
        start()
        change("mine")
        val inserted = reader.card
        reader.card = null
        quietly { sync.afterChange() }
        assertNull(lastError())

        reader.card = inserted
        forgetPin()
        quietly { sync.afterChange() }
        assertEquals(0, cardUses.get())
        assertNull(lastError())
        assertEquals(1, store.sync?.state?.value?.unpushed)
    }

    @Test
    fun `a change whose sync finds the PIN gone doesn't ask for it`() = runBlocking {
        start()
        change("mine")
        server.beforeAuthentication = { card.clearPin() }

        sync.afterChange()

        assertEquals(0, prompts.get())
        assertNull(lastError())
        assertFalse(isPushed("mine"))
    }

    @Test
    fun `a change waits for a sync that runs`() = runBlocking {
        start()
        val reached = CompletableDeferred<Unit>()
        server.beforeCommand = {
            if (it.startsWith("git-receive-pack") && reached.complete(Unit)) release.await()
        }
        change("first")
        val running = async(Dispatchers.Default) { sync.now() }
        reached.await()
        change("second")
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { sync.afterChange() }
        assertTrue(waiting.isActive)
        release.countDown()

        val _ = running.await().throwIfError()
        waiting.await()
        assertTrue(isPushed("second"))
    }

    @Test
    fun `unpushed changes are pushed at the next chance`() = runBlocking {
        start()
        val _ = sync.now().throwIfError()
        forgetPin()
        change("mine")
        quietly { sync.afterChange() }

        cachePin()
        sync.inBackground()

        assertTrue(isPushed("mine"))
        quietly { sync.inBackground() }
    }

    @Test
    fun `unpushed changes are pushed at the next chance, but not again and again after a failure or a conflict`() =
        runBlocking {
            start()
            change("mine")
            server.acceptedKey.let { key ->
                server.acceptedKey = null
                sync.afterChange()
                assertIs<AuthenticationRejected>(lastError())
                quietly { sync.inBackground() }
                server.acceptedKey = key
                quietly { sync.inBackground() }
            }

            // The other side has another one by that name.
            commit("personal/example.com", "mine", content = "theirs")
            clock.time += 11.minutes
            sync.inBackground()
            assertNull(lastError())
            assertEquals(1, store.sync?.state?.value?.conflicts?.size)
            quietly { sync.inBackground() }
            clock.time += 11.minutes
            cachePin()
            val connections = server.connections
            sync.inBackground()
            assertEquals(connections + 1, server.connections, "it is due again")
        }

    @Test
    fun `what is unsent is sent for a fill, but not without a PIN, after an error, or in a conflict`() = runBlocking {
        start()
        val _ = sync.now().throwIfError()
        assertFalse(sync.hasUnsent)
        quietly { sync.sendChanges() }
        change("mine")
        assertTrue(sync.hasUnsent)
        forgetPin()
        quietly { sync.sendChanges() }
        assertEquals(0, prompts.get())

        cachePin()
        val key = server.acceptedKey
        server.acceptedKey = null
        sync.sendChanges()
        assertIs<AuthenticationRejected>(lastError())
        server.acceptedKey = key
        assertFalse(sync.hasUnsent)
        quietly { sync.sendChanges() }

        clock.time += 11.minutes
        cachePin()
        assertTrue(sync.hasUnsent)
        sync.sendChanges()
        assertTrue(isPushed("mine"))

        change("both")
        commit("personal/example.com", "mine", "both", content = "theirs")
        sync.sendChanges()
        assertEquals(1, store.sync?.state?.value?.conflicts?.size)
        clock.time += 11.minutes
        assertFalse(sync.hasUnsent)
    }

    @Test
    fun `after a fill, a sync that is due or runs is wanted, and waited for`() = runBlocking {
        start()
        assertTrue(sync.isWanted, "it is due")
        forgetPin()
        assertFalse(sync.isWanted, "nobody asks for the PIN for it")
        quietly { sync.finishDue() }
        cachePin()
        sync.finishDue()
        assertNull(lastError())
        assertFalse(sync.isWanted)
        quietly { sync.finishDue() }

        val reached = CompletableDeferred<Unit>()
        server.beforeCommand = {
            reached.complete(Unit)
            release.await()
        }
        val running = async(Dispatchers.Default) { sync.now() }
        reached.await()
        assertTrue(sync.isWanted, "it needs the key")
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { sync.finishDue() }
        assertTrue(waiting.isActive)
        release.countDown()
        val _ = running.await().throwIfError()
        waiting.await()
    }

    @Test
    fun `a sync doesn't clear the note of a change that failed like the last one while it ran`() = runBlocking {
        start()
        val lock = paths.store.resolve(".git/index.lock")
        lock.createFile()
        val first = assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(make("first")).error)
        assertEquals(first, sync.changeNote.value)
        lock.deleteExisting()
        val reached = CompletableDeferred<Unit>()
        server.beforeCommand = {
            if (it.startsWith("git-receive-pack") && reached.complete(Unit)) release.await()
        }
        val running = async(Dispatchers.Default) { sync.now() }
        reached.await()
        lock.createFile()
        assertEquals(first.err(), make("second"))
        release.countDown()
        val _ = running.await().throwIfError()

        assertEquals(first, sync.changeNote.value)

        lock.deleteExisting()
        sync.afterChange()
        assertNull(sync.changeNote.value)
        assertTrue(isPushed("second"))
        assertContains(listed(), "second")
    }

    /** As [save], but as the app makes its changes, so that a failure is noted. */
    private suspend fun make(entry: String): Outcome<Unit, ChangeError> = sync.change {
        checkNotNull(store.repository).exclusive {
            change("Make it", listOf(FileChange("$entry.gpg", Ciphertext(entry.encodeToByteArray()))))
        }
    }

    // The host.

    @Test
    fun `an unknown host stops with its key, and trusting it syncs`() = runBlocking {
        start()
        paths.knownHosts.deleteExisting()
        commit("new/entry")

        val key = assertIs<UnknownHostKey>(assertIs<Outcome.Err<*>>(sync.now()).error)
        assertEquals(listOf("personal/example.com"), listed())

        assertEquals(Synced(pulled = 1, pushed = 0).ok(), sync.trustHost(key))
        assertEquals(listOf("new/entry"), listed())
    }

    @Test
    fun `a host that can't be trusted isn't connected to`() = runBlocking {
        start()

        quietly {
            // It is known by another key.
            assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(sync.trustHost(server.hostKey("ssh-rsa"))).error)
        }
    }

    // The card.

    @Test
    fun `another authentication key on the card is NoMatchingKey, and using the connected card syncs`() = runBlocking {
        start()
        reader.card = SoftwareOpenPgpCard(otherKey, serial = "0000BEEF")
        assertIs<NoMatchingKey>(assertIs<Outcome.Err<*>>(sync.now()).error)
        val other = CardSshIdentity.read(card.session).throwIfError()
        server.acceptedKey = other.publicKey

        assertEquals(Synced(pulled = 0, pushed = 0).ok(), sync.useConnectedCard())

        assertEquals(other.toLine(), settings.current.value.cardIdentity)
    }

    @Test
    fun `another card that is chosen isn't sent the PIN of the old one`() = runBlocking {
        start()
        val other = SoftwareOpenPgpCard(otherKey, pin = "654321", serial = "0000BEEF")
        reader.card = other
        server.acceptedKey = CardSshIdentity.read(card.session).throwIfError().publicKey
        pin = "654321"

        assertEquals(Synced(pulled = 0, pushed = 0).ok(), sync.useConnectedCard())

        assertEquals(1, prompts.get())
        assertEquals(3, other.userPinRetriesLeft)
    }

    @Test
    fun `choosing the same card again keeps its PIN`() = runBlocking {
        start()

        assertEquals(Synced(pulled = 0, pushed = 0).ok(), sync.useConnectedCard())

        assertEquals(0, prompts.get())
        assertTrue(card.pinCached.value)
    }

    @Test
    fun `a card that the server rejects is kept`() = runBlocking {
        start()
        reader.card = SoftwareOpenPgpCard(otherKey, serial = "0000BEEF")

        assertIs<AuthenticationRejected>(assertIs<Outcome.Err<*>>(sync.useConnectedCard()).error)

        val other = CardSshIdentity.read(card.session).throwIfError()
        assertEquals(other.toLine(), settings.current.value.cardIdentity)
    }

    @Test
    fun `using the connected card when none is connected changes nothing`() = runBlocking {
        start()
        val before = settings.current.value
        reader.card = null

        quietly { assertEquals(CardUnavailable(NO_CARD).err(), sync.useConnectedCard()) }

        assertEquals(before, settings.current.value)
    }

    @Test
    fun `using a connected card without an authentication key changes nothing`() = runBlocking {
        start()
        val before = settings.current.value
        reader.card = SoftwareOpenPgpCard(TestKeys.rsa(bits = 1024, withAuthenticationSubkey = false))

        quietly { assertEquals(NoAuthenticationKey.err(), sync.useConnectedCard()) }

        assertEquals(before, settings.current.value)
    }

    // Putting files back.

    /** What [block] gives, in at most 10 seconds, also when it never lets go of its thread. */
    private suspend fun <T> inTime(block: suspend () -> T): T {
        val result = scope.async { block() }
        return withTimeout(10.seconds) { result.await() }
    }

    /** Something changed outside the app, and [paths]' set-aside can't be used. Nothing is lost, and nothing waits. */
    private suspend fun assertUnusableSetAside() {
        commit("personal/example.com", "personal/second")
        val _ = sync.now().throwIfError()
        val changed = paths.store.resolve("personal/example.com.gpg").apply { writeText("changed") }
        val deleted = paths.store.resolve("personal/second.gpg").apply { deleteExisting() }

        val error = assertIs<Outcome.Err<GitIoFailure>>(inTime { sync.undoOutsideChanges() }).error

        assertContains(error.detail, "The folder ${paths.setAside}")
        assertContains(error.detail, "No file was moved")
        assertEquals("changed", changed.readText())
        assertEquals("personal/second", deleted.readText(), "this needs no folder")
        assertIs<FilesChangedOutside>(assertIs<Outcome.Err<*>>(inTime { sync.now() }).error)
        changed.writeText("personal/example.com")
        assertEquals(Synced(pulled = 0, pushed = 0).ok(), inTime { sync.now() })
    }

    @Test
    fun `a set-aside folder that can't be entered is an error, and syncing goes on`() = runBlocking {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        start()
        val folder = paths.setAside.createDirectory(asFileAttribute(emptySet()))
        try {
            assumeFalse(Files.isExecutable(folder), "root can enter it")
            assertUnusableSetAside()
        } finally {
            folder.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `a file in the place of the set-aside folder is an error, and syncing goes on`() = runBlocking {
        start()
        paths.setAside.writeText("in the way")
        assertUnusableSetAside()
        assertEquals("in the way", paths.setAside.readText())
    }

    @Test
    fun `the search for a name in the set-aside folder ends`() = runBlocking {
        start()
        val first = store.newSetAside().throwIfError()
        for (i in 1..1000) {
            val _ = first.resolveSibling(if (i == 1) first.name else "${first.name} ($i)").createDirectories()
        }
        val error = assertIs<Outcome.Err<GitIoFailure>>(inTime { sync.undoOutsideChanges() }).error
        assertContains(error.detail, "The folder ${paths.setAside}")
        assertEquals(Synced(pulled = 0, pushed = 0).ok(), inTime { sync.now() })
    }

    // Without a repository.

    @Test
    fun `a store that can't be synced says why, and changes nothing`() = runBlocking {
        start { paths.store.resolve(".git/HEAD").deleteExisting() }
        val before = settings.current.value
        reader.card = SoftwareOpenPgpCard(otherKey)
        val detail = assertIs<NotAClone>(store.syncProblem).detail

        quietly {
            sync.inBackground()
            val error = GitIoFailure("open the store", detail).err()
            assertEquals(error, sync.now())
            assertEquals(error, sync.trustHost(server.hostKey("ssh-ed25519")))
            assertEquals(error, sync.useConnectedCard())
        }

        assertEquals(0, cardUses.get())
        assertEquals(before, settings.current.value)
    }

    private companion object {
        val testKey = TestKeys.rsa()
        val otherKey = TestKeys.rsa()
    }
}
