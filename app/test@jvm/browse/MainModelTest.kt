package no.rosbach.pass.app.browse

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.store.SettableClock
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.throwIfError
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
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/** Against a real SSH server. */
@Timeout(30)
class MainModelTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(Dispatchers.Default)
    private val open = mutableListOf<AutoCloseable>()
    private val reader = SimCardConnector(SoftwareOpenPgpCard(testKey))

    private lateinit var server: GitTestServer
    private lateinit var card: CardAccess
    private lateinit var settings: SettingsFile
    private lateinit var store: StoreSession
    private lateinit var model: MainModel
    private val clipboard = FakeClipboard()

    /** Waits for what goes on, as the store must not be in use when it closes, nor the directory when it is deleted. */
    @AfterEach
    fun close() = runBlocking {
        withTimeout(10.seconds) { scope.coroutineContext.job.cancelAndJoin() }
        for (each in open.reversed()) each.close()
    }

    /** With a clone that hasn't been synced, no PIN cached, and a host that is known only if [trusted]. */
    private suspend fun start(
        trusted: Boolean = true,
        modelScope: CoroutineScope = scope,
        clock: Clock = Clock.System,
        prepare: (AppPaths) -> Unit = {},
    ) {
        val paths = AppPaths(directory)
        settings = SettingsFile.open(paths).throwIfError()
        card = CardAccess(reader, settings.current, scope)
        val identity = CardSshIdentity.read(card.session).throwIfError()
        settings.update { it.copy(cardIdentity = identity.toLine()) }.throwIfError()
        server = GitTestServer(directory.resolve("remote.git"), identity.publicKey).also { open += it }
        commit("personal/example.com")

        // With another file for the known hosts, so that the app's own can be left empty.
        val setupHosts = KnownHosts(directory.resolve("setup-hosts"))
        setupHosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(card.session, identity)).ok()
        }
        val setup = CommitIdentity("setup", "setup@example.invalid")
        answering {
            GitStoreRepository.clone(server.remote, paths.store, setup, GitAccess(credentials, setupHosts))
                .throwIfError().close()
        }
        card.clearPin().join()

        prepare(paths)
        val knownHosts = KnownHosts(paths.knownHosts)
        if (trusted) knownHosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
        val store = StoreSession.open(paths, settings, card, knownHosts, clock).throwIfError().also { open += it }
        this.store = store
        val clipboard = SecretClipboard(clipboard, settings.current, scope)
        val copier = EntryCopier(store, card, clipboard, UsageFile(paths), scope)
        val sync = StoreSync(store, card, settings, knownHosts, Associations(paths))
        val browser = Browser(store, sync, copier, card, scope)
        model = MainModel(store, sync, browser, copier, settings, card, clipboard, modelScope)
    }

    private fun commit(vararg entries: String) {
        val gpgId = file(".gpg-id", testKey.recipient + "\n")
        val key = file(".gpg-identities/test.asc", testKey.publicArmored().decodeToString())
        val _ = server.repository
            .commitFiles("main", gpgId, key, *entries.map { file("$it.gpg", it) }.toTypedArray())
    }

    /** Runs [block], and gives the PIN when it is asked for. */
    private suspend fun answering(block: suspend () -> Unit) {
        val job = scope.async { block() }
        card.prompt.filterNotNull().first().submit(Pin("123456".toCharArray()))
        job.await()
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(10.seconds) { while (!condition()) delay(2) }

    /** The prompt is there as for the user, in the state of the browser. */
    private suspend fun enterPin() {
        until { model.browser.state.value.phase is QuickPhase.Pin }
        assertIs<QuickPhase.Pin>(model.browser.state.value.phase).prompt.submit(Pin("123456".toCharArray()))
    }

    private suspend fun awaitDone() = until { !model.isSyncing.value }

    private val lastError get() = model.syncState?.value?.lastError
    private val listed get() = model.listing.value.names.map { it.path }

    @Test
    fun `sync now asks for the PIN and lists what was pulled`() = runBlocking {
        start()
        commit("personal/example.com", "work/new")

        model.syncNow()
        model.syncNow()
        enterPin()
        awaitDone()

        assertEquals(listOf("personal/example.com", "work/new"), listed)
        assertEquals(listOf("personal", "work"), model.profiles.value)
        assertEquals(1, server.authentications - AUTHENTICATIONS_BEFORE)
        assertNull(lastError)
        assertNull(model.syncError.value)
    }

    @Test
    fun `it can be awaited how a sync went, also by who came while it went on`() = runBlocking {
        start()
        commit("personal/example.com", "work/new")
        val first = model.syncNow()
        val second = model.syncNow()
        assertTrue(first.isActive)
        enterPin()

        assertEquals(SyncResult.Synced(pulled = 1, pushed = 0).ok(), withTimeout(10.seconds) { first.await() })
        assertEquals(first.await(), second.await())
        assertFalse(model.isSyncing.value)

        assertEquals(SyncResult.Synced(0, 0).ok(), withTimeout(10.seconds) { model.syncNow().await() })
    }

    @Test
    fun `whoever awaits a sync is let go when the model ends`() = runBlocking {
        start()
        val going = model.syncNow()
        until { model.browser.state.value.phase is QuickPhase.Pin }
        scope.cancel()
        withTimeout(10.seconds) { going.join() }
        assertTrue(going.isCancelled)
        assertFalse(model.isSyncing.value)
    }

    @Test
    fun `a host that isn't known can be trusted, and is then synced with`() = runBlocking {
        start(trusted = false)
        model.syncNow()
        awaitDone()
        val key = assertIs<UnknownHostKey>(lastError)
        assertNull(model.syncError.value, "it is in the state of the sync")

        model.trustHost(key)
        enterPin()
        awaitDone()

        assertNull(lastError)
    }

    @Test
    fun `another YubiKey can be used, and what kept it from that is an error`() = runBlocking {
        start()
        reader.card = SoftwareOpenPgpCard(otherKey)
        model.syncNow()
        enterPin()
        awaitDone()
        assertIs<NoMatchingKey>(lastError)

        reader.card = null
        model.useConnectedCard()
        awaitDone()
        assertEquals(CardUnavailable(NO_CARD), model.syncError.value)

        reader.card = SoftwareOpenPgpCard(testKey)
        model.useConnectedCard()
        enterPin()
        awaitDone()
        assertNull(model.syncError.value)
        assertNull(lastError)
    }

    @Test
    fun `a prompt that is cancelled is no error of its own`() = runBlocking {
        start()
        model.syncNow()
        until { model.browser.state.value.phase is QuickPhase.Pin }
        assertTrue(model.browser.back())
        awaitDone()
        assertNull(model.syncError.value)
    }

    @Test
    fun `putting the files back moves what was changed, syncs, and says so until it is read`() = runBlocking {
        start()
        answering {
            val entry = directory.resolve("store/personal/example.com.gpg")
            entry.writeText("changed")
            model.syncNow()
            awaitDone()
            assertIs<FilesChangedOutside>(lastError)

            model.putFilesBack()
            awaitDone()
            assertNull(lastError)
            assertNull(model.syncError.value)
            val setAside = model.setAside.value.single().throwIfError()
            assertEquals(model.setAsideFolder, setAside.directory.parent)
            assertEquals("changed", setAside.directory.resolve("personal/example.com.gpg").readText())
            assertEquals("personal/example.com", entry.readText())
            model.dismissSetAside(model.setAside.value)
            assertEquals(emptyList(), model.setAside.value)
        }
    }

    @Test
    fun `what was put back earlier is told until it is read, also after another time`() = runBlocking {
        start()
        answering {
            suspend fun putBack() {
                directory.resolve("store/personal/example.com.gpg").writeText("changed")
                model.putFilesBack()
                awaitDone()
            }
            putBack()
            val first = model.setAside.value
            putBack()
            val both = model.setAside.value
            assertEquals(2, both.map { it.throwIfError().directory }.distinct().size)
            assertEquals(first, both.drop(1), "the newest is first")

            model.dismissSetAside(first)
            assertEquals(both.take(1), model.setAside.value)
        }
    }

    @Test
    fun `the same failure is told once`() = runBlocking<Unit> {
        start()
        directory.resolve("store/.git/HEAD").writeText("ref: refs/heads/none\n")
        repeat(2) {
            model.putFilesBack()
            awaitDone()
        }
        assertIs<Outcome.Err<*>>(model.setAside.value.single())
    }

    @Test
    fun `when the files can't be put back, that is said until it is read, and nothing is synced`() = runBlocking {
        start()
        directory.resolve("store/personal/example.com.gpg").writeText("changed")
        directory.resolve("set-aside").writeText("in the way")
        model.putFilesBack()
        awaitDone()
        assertIs<Outcome.Err<*>>(model.setAside.value.single())
        assertNull(model.syncError.value, "it isn't told twice")
        assertNull(lastError)
        assertEquals("changed", directory.resolve("store/personal/example.com.gpg").readText())
    }

    @Test
    fun `settings are saved or refused, and the key warnings follow them`() = runBlocking {
        start()
        val fingerprint = testKey.primaryFingerprint.hex
        assertEquals(1, model.keyWarnings.value.filterIsInstance<KeyWarning.Untrusted>().size)

        val refused = assertIs<Outcome.Err<AppFileUnusable>>(model.save { it.copy(clipboardSeconds = 4) })
        assertEquals("the setting clipboardSeconds must be from 5 to 600", refused.error.detail)
        assertEquals(45, model.settings.value.clipboardSeconds)

        model.save { it.copy(trustedKeys = setOf(fingerprint)) }.throwIfError()
        assertFalse(model.keyWarnings.value.isEmpty(), "only the days count here")
        model.save { it.copy(expiryWarningDays = 30) }.throwIfError()
        assertEquals(emptyList(), model.keyWarnings.value)
    }

    @Test
    fun `the store can be changed, unless the clone can't be opened`() = runBlocking {
        start()
        assertTrue(model.canChange)
        assertNull(model.changeNote.value)
        assertTrue(model.editor.create("personal"))
    }

    @Test
    fun `the password of a draft is copied before it is saved, and its name isn't told`() = runBlocking {
        start()
        val copies = CopyOnWriteArrayList<Copied>()
        val _ = scope.launch(start = CoroutineStart.UNDISPATCHED) { model.draftCopied.collect { copies += it } }
        model.copyDraftPassword()
        assertTrue(model.editor.create("personal"))
        model.copyDraftPassword()
        assertNull(clipboard.text)

        model.editor.typePassword("new password".toCharArray(), checkNotNull(model.editor.state.value).passwordNumber)
        model.copyDraftPassword()
        assertEquals("new password", clipboard.text)
        assertEquals(true, clipboard.secret)
        assertTrue(clipboard.given.single().all { it == '\u0000' })
        model.editor.change { it.copy(name = "personal/new") }
        model.copyDraftPassword()
        withTimeout(5.seconds) { while (copies.size < 2) delay(2) }
        assertEquals(listOf(null, null), copies.map { it.entry?.path })
    }

    @Test
    fun `a copy from the draft that fails says so until the next one, or the next draft`() = runBlocking {
        start()
        val copies = CopyOnWriteArrayList<Copied>()
        val _ = scope.launch(start = CoroutineStart.UNDISPATCHED) { model.draftCopied.collect { copies += it } }
        suspend fun begin() {
            assertTrue(model.editor.create(null))
            model.editor.typePassword(charArrayOf('a'), checkNotNull(model.editor.state.value).passwordNumber)
        }
        begin()
        clipboard.busy = true
        model.copyDraftPassword()
        assertEquals(ClipboardBusy, model.draftCopyError.value)
        clipboard.busy = false
        model.copyDraftPassword()
        assertNull(model.draftCopyError.value)

        withTimeout(5.seconds) { while (copies.isEmpty()) delay(2) }
        model.notDelivered(copies.single())
        assertEquals(ClipboardBusy, model.draftCopyError.value)
        assertEquals(QuickPhase.Searching, model.browser.state.value.phase)

        model.editor.discard()
        withTimeout(5.seconds) { while (model.draftCopyError.value != null) delay(2) }
    }

    @Test
    fun `a clone that can't be opened can't be changed, and says why`() = runBlocking {
        start { it.store.resolve(".git/HEAD").deleteExisting() }
        assertFalse(model.canChange)
        assertIs<NotAClone>(model.syncProblem)
        Unit
    }

    @Test
    fun `a failed copy from the draft isn't forgotten when the model is late to hear of that draft`() = runBlocking {
        val late = LateDispatcher()
        start(modelScope = CoroutineScope(scope.coroutineContext + late))
        assertTrue(model.editor.create(null))
        model.editor.typePassword(charArrayOf('a'), checkNotNull(model.editor.state.value).passwordNumber)
        clipboard.busy = true
        model.copyDraftPassword()
        assertEquals(ClipboardBusy, model.draftCopyError.value)

        late.catchUp()
        assertEquals(ClipboardBusy, model.draftCopyError.value)

        model.editor.discard()
        late.catchUp()
        assertNull(model.draftCopyError.value)
        clipboard.busy = false
        late.isEnding = true
        late.catchUp()
    }

    /** Does nothing until [catchUp], as when the computer is busy, unless it [isEnding]. */
    private class LateDispatcher : CoroutineDispatcher() {
        private val waiting = ConcurrentLinkedQueue<Runnable>()

        @Volatile
        var isEnding = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (isEnding) Dispatchers.Default.dispatch(context, block) else waiting += block
        }

        fun catchUp() = generateSequence(waiting::poll).forEach(Runnable::run)
    }

    @Test
    fun `an unusable set-aside folder is told once, whenever it is tried`() = runBlocking {
        val clock = SettableClock()
        start(clock = clock)
        directory.resolve("store/personal/example.com.gpg").writeText("changed")
        directory.resolve("set-aside").writeText("in the way")
        repeat(3) {
            clock.time += 1.seconds
            model.putFilesBack()
            awaitDone()
        }
        assertIs<Outcome.Err<*>>(model.setAside.value.single())
        Unit
    }

    /** Has every change wait until the latch is let go. */
    private suspend fun holdChanges(): CountDownLatch {
        val [held, reached] = CountDownLatch(1) to CompletableDeferred<Unit>()
        scope.launch(Dispatchers.IO) {
            checkNotNull(store.repository).exclusive { reached.complete(Unit); held.await() }
        }
        reached.await()
        return held
    }

    @Test
    fun `it can be awaited whether a change that the user confirmed was made`() = runBlocking {
        start()
        assertFalse(model.isChanging)
        assertTrue(model.awaitChanges())
        for (isMade in listOf(true, false)) {
            val name = model.listing.value.names.single()
            model.browser.select(name)
            model.browser.askRename()
            assertFalse(model.isChanging, "the user hasn't said yes")
            val held = holdChanges()
            model.browser.confirmRename("work/$isMade")
            assertTrue(model.isChanging)
            // As when the window is closed.
            model.browser.hide()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { model.awaitChanges() }
            assertFalse(waiting.isCompleted)
            // Someone else changes it meanwhile.
            if (!isMade) directory.resolve("store/${name.path}.gpg").writeText("changed")
            held.countDown()

            assertEquals(isMade, withTimeout(10.seconds) { waiting.await() })
            assertFalse(model.isChanging)
            assertEquals(!isMade, model.browser.failedChange.value != null)
        }
    }

    private companion object {
        /** That of the clone. */
        const val AUTHENTICATIONS_BEFORE = 1
        val testKey = TestKeys.rsa()
        val otherKey = TestKeys.rsa()
    }
}
