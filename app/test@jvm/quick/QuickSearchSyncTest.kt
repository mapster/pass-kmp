package no.rosbach.pass.app.quick

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.PublicKeyring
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
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** The syncs that the popup starts, against a real SSH server. */
@Timeout(30)
class QuickSearchSyncTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(Dispatchers.Default)
    private val open = mutableListOf<AutoCloseable>()

    /** Lets the server go on. */
    private val release = CountDownLatch(1)

    private lateinit var server: GitTestServer
    private lateinit var card: CardAccess
    private lateinit var model: QuickSearch

    /** Waits for what goes on, as the store must not be in use when it closes, nor the directory when it is deleted. */
    @AfterEach
    fun close() = runBlocking {
        release.countDown()
        withTimeout(10.seconds) { scope.coroutineContext.job.cancelAndJoin() }
        for (each in open.reversed()) each.close()
    }

    /** With a clone that hasn't been synced, and no PIN cached. */
    private suspend fun start() {
        val paths = AppPaths(directory)
        val settings = SettingsFile.open(paths).throwIfError()
        val knownHosts = KnownHosts(paths.knownHosts)
        card = CardAccess(SimCardConnector(SoftwareOpenPgpCard(testKey)), settings.current, scope)
        scope.launch { card.prompt.collect { it?.submit(Pin("123456".toCharArray())) } }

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
        card.clearPin().join()

        val store = StoreSession.open(paths, settings, card, knownHosts).throwIfError().also { open += it }
        val usage = UsageFile(paths)
        val copier = EntryCopier(store, card, SecretClipboard(FakeClipboard(), settings.current, scope), usage, scope)
        val sync = StoreSync(store, card, settings, knownHosts, Associations(paths))
        model = QuickSearch(store, sync, copier, card, usage, settings, scope)
    }

    private fun commit(vararg names: String) {
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), card.session)
        val files = names.map { name ->
            val ciphertext = Plaintext("secret\n".encodeToByteArray())
                .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
            RemoteFile("$name.gpg", ciphertext.bytes)
        }
        val _ = server.repository.commitFiles("main", *files.toTypedArray())
    }

    private suspend fun awaitHits(vararg names: String) = withTimeout(10.seconds) {
        val _ = model.state.first { state -> state.hits.map { it.name.path }.toSet() == names.toSet() }
    }

    @Test
    fun `the first copy is followed by a sync`() = runBlocking {
        start()
        awaitHits("personal/example.com")
        commit("personal/example.com", "new/entry")
        val syncing = CompletableDeferred<Unit>()
        server.beforeCommand = {
            syncing.complete(Unit)
            release.await()
        }
        val copied = async(start = CoroutineStart.UNDISPATCHED) { model.copied.first() }

        model.choose(EntryField.PASSWORD)

        // The server doesn't answer yet, and that holds up nothing.
        assertEquals("personal/example.com", withTimeout(10.seconds) { copied.await() }.entry.path)
        withTimeout(10.seconds) { syncing.await() }
        assertEquals(false, model.back())
        release.countDown()
        awaitHits("personal/example.com", "new/entry")
        assertNotNull(withTimeout(10.seconds) { model.syncState?.first { !it.running } }?.lastSynced)
        assertNull(model.syncProblem)
    }

    @Test
    fun `opening it syncs in the background when the PIN is cached`() = runBlocking {
        start()
        awaitHits("personal/example.com")
        commit("personal/example.com", "new/entry")
        card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }.throwIfError()

        model.opened()

        awaitHits("personal/example.com", "new/entry")
    }

    private companion object {
        val testKey = TestKeys.rsa(bits = 2048)
    }
}
