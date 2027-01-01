package no.rosbach.pass.app.setup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.app.card.PinPrompts
import no.rosbach.pass.app.PassApp
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.setup.SetupStep.Card
import no.rosbach.pass.app.setup.SetupStep.HostKey
import no.rosbach.pass.app.setup.SetupStep.Remote
import no.rosbach.pass.app.setup.SetupStep.TrustKeys
import no.rosbach.pass.app.store.FakePermission
import no.rosbach.pass.app.store.LocalNetwork
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.HostKeyChanged
import no.rosbach.pass.core.errors.LocalNetworkBlocked
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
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
import org.eclipse.jgit.api.Git
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The whole app against a real SSH server and a simulated card. A [restart] is a new [PassApp] with the same files. */
@Timeout(60)
class SetupTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(Dispatchers.Default)
    private val paths by lazy { AppPaths(directory.resolve("app")) }
    private val reader = SimCardConnector(SoftwareOpenPgpCard(testKey))

    /** How many times the card was opened, and the user was asked for the PIN. */
    private val cardUses = AtomicInteger()
    private val prompts = AtomicInteger()

    /** Called each time the app opens the card. It may block. */
    @Volatile
    private var onCardUse: () -> Unit = {}

    /** What the user does when asked for the PIN. */
    @Volatile
    private var onPrompt: (PinPrompt) -> Unit = { it.submit(Pin("123456".toCharArray())) }

    private var network: LocalNetwork? = null
    private lateinit var app: PassApp
    private val open = mutableListOf<AutoCloseable>()

    /** Lets go of whatever a hook of the server waits for. */
    private val release = CountDownLatch(1)

    private val server by lazy {
        // Read with a session of its own, so that it doesn't count as a use by the app.
        val session = CardSession(SimCardConnector(SoftwareOpenPgpCard(testKey)), PinPrompts())
        val identity = runBlocking { CardSshIdentity.read(session) }.throwIfError()
        GitTestServer(directory.resolve("remote.git"), identity.publicKey).also { open += it }
    }
    private val url get() = "ssh://git@127.0.0.1:${server.remote.port}/srv/it's%20a%20store.git"

    @AfterEach
    fun close() {
        release.countDown()
        if (::app.isInitialized) app.close()
        for (each in open.reversed()) each.close()
        scope.cancel()
    }

    /** Starts the app and waits for what it does first. */
    @IgnorableReturnValue
    private suspend fun start(): AppState {
        val connector = CardConnector {
            cardUses.incrementAndGet()
            onCardUse()
            reader.open()
        }
        app = PassApp(paths, connector, scope, network = network)
        val _ = app.card.let { card ->
            scope.launch {
                card.prompt.collect { prompt ->
                    if (prompt == null) return@collect
                    prompts.incrementAndGet()
                    onPrompt(prompt)
                }
            }
        }
        return app.state.first { it != AppState.Starting }
    }

    @IgnorableReturnValue
    private suspend fun restart(): AppState {
        app.close()
        return start()
    }

    @Test
    fun `cloning from a server at home asks to use the local network first, and says when that is refused`() =
        runBlocking<Unit> {
            serve(*files(testKey))
            val permission = FakePermission()
            network = LocalNetwork(permission) { listOf(InetAddress.getByName("192.168.1.2")) }
            chooseCard()
            setup.clone(url)
            assertEquals(LocalNetworkBlocked, step<Remote>().error)
            assertEquals(1, permission.asked)
            assertEquals(0, prompts.get())

            permission.answer = true
            setup.clone(url)
            step<HostKey>()
            setup.trustHost()
            step<TrustKeys>()
            assertEquals(2, permission.asked)
        }

    private val setup get() = assertIs<AppState.SettingUp>(app.state.value).setup

    @IgnorableReturnValue
    private inline fun <reified S : SetupStep> step(): S = assertIs<S>(setup.step.value, "${setup.step.value}")

    private fun settings() = SettingsFile.open(paths).throwIfError().current.value

    /** An entry that [testKey] can read, `.gpg-id` with [recipients], and the public [keys]. */
    private fun files(vararg keys: TestKey, recipients: List<String> = keys.map { it.recipient }): Array<RemoteFile> {
        val session = CardSession(SimCardConnector(null), PinPrompts())
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), session)
        val ciphertext = Plaintext("secret\n".encodeToByteArray())
            .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
        val keyFiles = keys.mapIndexed { i, key -> RemoteFile(".gpg-identities/$i.asc", key.publicArmored()) }
        val gpgId = file(".gpg-id", recipients.joinToString("") { it + "\n" })
        return (listOf(RemoteFile("$NAME.gpg", ciphertext.bytes), gpgId) + keyFiles).toTypedArray()
    }

    private val marker get() = paths.store.resolve(".git/passkmp-setup")

    /** For using a clone without the app. */
    private fun access(key: TestKey): GitAccess {
        val session = CardSession(SimCardConnector(SoftwareOpenPgpCard(key)), AlwaysThePin)
        val identity = runBlocking { CardSshIdentity.read(session) }.throwIfError()
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(session, identity)).ok()
        }
        return GitAccess(credentials, KnownHosts(paths.knownHosts))
    }

    private object AlwaysThePin : PinProvider {
        override suspend fun requestPin(request: PinRequest) = Pin("123456".toCharArray())
    }

    private fun serve(vararg files: RemoteFile) {
        server.repository.commitFiles("main", *files)
    }

    /** Goes on to [Remote]. */
    private suspend fun chooseCard() {
        start()
        setup.readCard()
        step<Remote>()
    }

    /** Goes on to [TrustKeys] with a clone of [files]. */
    private suspend fun cloneStore(vararg files: RemoteFile) {
        serve(*files)
        chooseCard()
        setup.clone(url)
        setup.trustHost()
        step<TrustKeys>()
    }

    private fun shown(key: TestKey, spec: String = key.recipient, onThisCard: Boolean = key == testKey) =
        RecipientKey(spec, key.primaryFingerprint, "pass-kmp test <test@example.invalid>", onThisCard)

    // The way through.

    @Test
    fun `from an empty directory to a readable store`() = runBlocking<Unit> {
        serve(*files(testKey))
        start()
        assertEquals(Card(busy = false, error = null), setup.step.value)

        setup.readCard()
        val line = step<Remote>().publicKey
        assertEquals(server.acceptedKey, CardSshIdentity.parse(line)?.publicKey)
        assertEquals(Remote(line, busy = false, error = null), setup.step.value)

        setup.clone(url)
        assertTrue(step<HostKey>().key.fingerprint.startsWith("SHA256:"))
        assertFalse(paths.knownHosts.exists())

        setup.trustHost()
        assertEquals(TrustKeys(listOf(shown(testKey)), canStartOver = true, error = null), setup.step.value)
        assertEquals(1, prompts.get())

        setup.trustKeys()
        val store = assertIs<AppState.Ready>(app.state.value).store
        assertNull(store.syncProblem)
        assertEquals(emptyList(), store.keyWarnings.value)
        val entry = store.passwords.read(EntryName.parse(NAME).throwIfError()).throwIfError()
        assertEquals("secret\n", entry.toBytes().use { it.bytes.decodeToString() })
        entry.clear()
        assertIs<AppState.Ready>(restart())
    }

    @Test
    fun `setup goes on after a restart`() = runBlocking<Unit> {
        serve(*files(testKey))
        start()

        restart()
        assertEquals(Card(busy = false, error = null), setup.step.value)
        setup.readCard()
        val remote = step<Remote>()

        restart()
        assertEquals(remote, setup.step.value)
        setup.clone(url)
        step<HostKey>()

        restart()
        assertEquals(remote, setup.step.value)
        setup.clone(url)
        setup.trustHost()
        val keys = step<TrustKeys>()

        restart()
        assertEquals(keys, setup.step.value)
        setup.trustKeys()
        assertIs<AppState.Ready>(app.state.value)
        assertIs<AppState.Ready>(restart())
    }

    // The card.

    @Test
    fun `a card that can't be read says why, and can be tried again`() = runBlocking<Unit> {
        val card = reader.card
        reader.card = null
        start()

        setup.readCard()
        assertEquals(Card(busy = false, CardUnavailable(NO_CARD)), setup.step.value)

        reader.card = card
        setup.readCard()
        step<Remote>()
    }

    @Test
    fun `a saved card that can't be parsed counts as missing`() = runBlocking {
        chooseCard()
        val line = step<Remote>().publicKey
        app.settings.update { it.copy(cardIdentity = "nonsense") }.throwIfError()

        restart()
        assertEquals(Card(busy = false, error = null), setup.step.value)
        setup.readCard()

        assertEquals(line, step<Remote>().publicKey)
    }

    @Test
    fun `another card can be chosen instead, and isn't sent the PIN of the old one`() = runBlocking {
        chooseCard()
        app.card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }.throwIfError()
        assertTrue(app.card.pinCached.value)
        val before = step<Remote>()
        val other = SoftwareOpenPgpCard(otherKey, pin = "654321", serial = "0000BEEF")
        reader.card = other

        setup.readCard()

        val after = step<Remote>()
        assertNotEquals(before.publicKey, after.publicKey)
        assertEquals(Remote(checkNotNull(settings().cardIdentity), busy = false, error = null), after)
        assertFalse(app.card.pinCached.value)
        onPrompt = { it.submit(Pin("654321".toCharArray())) }
        server.acceptedKey = CardSshIdentity.parse(after.publicKey)?.publicKey
        serve(*files(testKey))
        setup.clone(url)
        setup.trustHost()
        step<TrustKeys>()
        assertEquals(3, other.userPinRetriesLeft)
    }

    @Test
    fun `when another card can't be read, the old one stays`() = runBlocking {
        chooseCard()
        app.card.clearPin().join()
        val before = step<Remote>()
        val saved = settings()
        reader.card = null
        val reached = CompletableDeferred<Unit>()
        onCardUse = {
            reached.complete(Unit)
            release.await()
        }

        val reading = async(Dispatchers.Default) { setup.readCard() }
        reached.await()
        assertEquals(before.copy(busy = true), setup.step.value)
        setup.clone("nonsense")
        assertEquals(before.copy(busy = true), setup.step.value)
        release.countDown()
        reading.await()

        assertEquals(before.copy(error = CardUnavailable(NO_CARD)), setup.step.value)
        assertEquals(saved, settings())
    }

    // The remote.

    @Test
    fun `a URL that can't be used says why and asks nothing of the card`() = runBlocking {
        chooseCard()
        // Choosing the card has also locked it, in the background.
        app.card.clearPin().join()
        cardUses.set(0)

        for (url in listOf("https://example.com/store.git", "ssh://git:hunter2@example.com/store.git", "")) {
            setup.clone(url)

            val step = step<Remote>()
            assertFalse(step.busy)
            assertFalse("hunter2" in assertIs<UnsupportedRemote>(step.error).reason)
        }
        assertEquals(0, cardUses.get())
        assertEquals(0, prompts.get())
    }

    @Test
    fun `a rejected SSH key goes back to the public key`() = runBlocking {
        serve(*files(testKey))
        chooseCard()
        val before = step<Remote>()
        val accepted = server.acceptedKey
        server.acceptedKey = null

        setup.clone(url)
        setup.trustHost()
        assertEquals(before.copy(error = AuthenticationRejected("127.0.0.1")), setup.step.value)

        server.acceptedKey = accepted
        setup.clone(url)
        step<TrustKeys>()
        assertEquals(1, prompts.get())
    }

    @Test
    fun `a PIN that isn't given goes back to the public key`() = runBlocking {
        serve(*files(testKey))
        chooseCard()
        onPrompt = { it.cancel() }

        setup.clone(url)
        setup.trustHost()

        assertEquals(PinEntryCancelled, step<Remote>().error)
        assertFalse(paths.store.exists())
    }

    @Test
    fun `a rejected host goes back to the public key, and isn't trusted`() = runBlocking {
        serve(*files(testKey))
        chooseCard()
        val before = step<Remote>()
        setup.clone(url)
        step<HostKey>()

        setup.rejectHost()

        assertEquals(before, setup.step.value)
        assertFalse(paths.knownHosts.exists())
        assertEquals(0, prompts.get())
    }

    @Test
    fun `a changed host key can't be trusted here`() = runBlocking {
        serve(*files(testKey))
        val other = GitTestServer(directory.resolve("other.git"), server.acceptedKey, keyTypes = listOf("ssh-ed25519"))
            .also { open += it }
        KnownHosts(paths.knownHosts).trust(other.hostKey("ssh-rsa")).throwIfError()
        val known = paths.knownHosts.readText()
        chooseCard()

        setup.clone(url.replace("${server.remote.port}", "${other.remote.port}"))
        val shown = setup.step.value
        assertIs<HostKeyChanged>(assertIs<Remote>(shown).error)
        setup.trustHost()

        assertEquals(shown, setup.step.value)
        assertEquals(known, paths.knownHosts.readText())
        assertEquals(0, prompts.get())
    }

    @Test
    fun `a cancelled clone can be tried again`() = runBlocking<Unit> {
        serve(*files(testKey))
        chooseCard()
        val before = step<Remote>()
        setup.clone(url)
        val asked = CompletableDeferred<Unit>()
        onPrompt = { asked.complete(Unit) }
        val cloning = launch(Dispatchers.Default) { setup.trustHost() }
        asked.await()
        assertEquals(before.copy(busy = true), setup.step.value)

        cloning.cancelAndJoin()

        assertEquals(before, setup.step.value)
        assertNull(app.card.prompt.value)
        onPrompt = { it.submit(Pin("123456".toCharArray())) }
        setup.clone(url)
        step<TrustKeys>()
    }

    @Test
    fun `a clone that is done when it is cancelled is gone on with`() = runBlocking<Unit> {
        serve(*files(testKey))
        chooseCard()
        setup.clone(url)
        val cloned = CompletableDeferred<Unit>()
        onCardUse = {
            if (paths.store.exists()) {
                cloned.complete(Unit)
                release.await()
            }
        }
        val cloning = launch(Dispatchers.Default) { setup.trustHost() }
        cloned.await()

        cloning.cancel()
        release.countDown()
        cloning.join()

        step<TrustKeys>()
    }

    @Test
    fun `a call that doesn't fit the step does nothing`() = runBlocking {
        serve(*files(testKey))
        start()
        val card = setup.step.value
        setup.clone(url)
        setup.trustHost()
        setup.rejectHost()
        setup.trustKeys()
        setup.startOver()
        assertEquals(card, setup.step.value)

        setup.readCard()
        val reached = CompletableDeferred<Unit>()
        server.beforeAuthentication = {
            reached.complete(Unit)
            release.await()
        }
        setup.clone(url)
        val running = async(Dispatchers.Default) { setup.trustHost() }
        reached.await()
        val busy = step<Remote>()
        assertTrue(busy.busy)
        val connections = server.connections
        setup.clone(url)
        setup.clone("nonsense")
        setup.readCard()
        setup.rejectHost()
        assertEquals(busy, setup.step.value)
        assertEquals(connections, server.connections)

        release.countDown()
        running.await()
        step<TrustKeys>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { setup.trustKeys() }
        setup.trustKeys()
        setup.startOver()
        first.await()
        assertIs<AppState.Ready>(app.state.value)
        assertTrue(paths.store.exists())
    }

    @Test
    fun `something that isn't a clone is kept, and an empty directory is cloned to`() = runBlocking<Unit> {
        chooseCard()
        paths.store.createDirectory()
        restart()
        step<Remote>()

        for (file in files(testKey)) {
            val path = paths.store.resolve(file.path)
            path.parent.createDirectories()
            Files.write(path, file.content)
        }
        restart()
        val keys = step<TrustKeys>()
        assertEquals(TrustKeys(listOf(shown(testKey)), canStartOver = false, error = null), keys)
        setup.startOver()
        assertIs<StoreIoFailure>(step<TrustKeys>().error)
        assertTrue(paths.store.resolve("$NAME.gpg").exists())

        setup.trustKeys()
        assertIs<AppState.Ready>(app.state.value)
    }

    // The keys.

    @Test
    fun `the keys to trust are those in every gpg-id, once each, and the card's own is marked`() = runBlocking {
        val keyId = testKey.encryptionKeyId.toHexString(HexFormat.UpperCase)
        val spaced = "0x" + testKey.recipient.lowercase()
        cloneStore(
            *files(otherKey, testKey, thirdKey, recipients = listOf(otherKey.recipient, spaced)),
            file("work/.gpg-id", "${testKey.recipient}\n$keyId # the same\n${otherKey.recipient}\n"),
            file("work/deep/.gpg-id", "someone@example.invalid\nsomeone@example.invalid\n"),
        )

        val missing = RecipientKey("someone@example.invalid", fingerprint = null, userId = null, onThisCard = false)
        assertEquals(
            TrustKeys(listOf(shown(otherKey), shown(testKey, spaced), missing), canStartOver = true, error = null),
            setup.step.value,
        )
    }

    @Test
    fun `without a card, none of the keys is marked`() = runBlocking {
        cloneStore(*files(testKey))
        reader.card = null

        restart()

        assertEquals(listOf(shown(testKey, onThisCard = false)), step<TrustKeys>().keys)
        assertNull(step<TrustKeys>().error)
    }

    @Test
    fun `a recipient without a key can't be trusted`() = runBlocking {
        cloneStore(*files(testKey, otherKey, recipients = listOf("someone@example.invalid", testKey.recipient)))
        assertNull(step<TrustKeys>().keys.first().fingerprint)

        setup.trustKeys()

        assertIs<AppState.Ready>(app.state.value)
        assertEquals(setOf(testKey.recipient), settings().trustedKeys)
    }

    @Test
    fun `when no recipient has a key, nothing is trusted, also after a restart`() = runBlocking {
        cloneStore(*files(otherKey, recipients = listOf("someone@example.invalid", "0123456789ABCDEF")))

        setup.trustKeys()
        val step = step<TrustKeys>()
        assertEquals(RecipientNotFound("someone@example.invalid"), step.error)
        assertEquals(2, step.keys.size)
        assertEquals(emptySet(), settings().trustedKeys)

        restart()
        assertEquals(step, setup.step.value)
    }

    @Test
    fun `a store without recipients says so`() = runBlocking {
        cloneStore(file("$NAME.gpg", "not encrypted"))

        assertEquals(TrustKeys(emptyList(), canStartOver = true, NoGpgId("")), setup.step.value)
        setup.trustKeys()
        assertEquals(TrustKeys(emptyList(), canStartOver = true, NoGpgId("")), setup.step.value)

        restart()
        assertEquals(TrustKeys(emptyList(), canStartOver = true, NoGpgId("")), setup.step.value)
    }

    @Test
    fun `only the keys that were shown are trusted`() = runBlocking {
        cloneStore(*files(testKey))
        paths.store.resolve(".gpg-id").writeText(otherKey.recipient + "\n")
        Files.write(paths.store.resolve(".gpg-identities/0.asc"), otherKey.publicArmored())

        setup.trustKeys()

        assertEquals(setOf(testKey.recipient), settings().trustedKeys)
    }

    @Test
    fun `keys that have appeared are shown before they can be trusted`() = runBlocking {
        cloneStore(*files(otherKey, recipients = listOf(testKey.recipient)))
        Files.write(paths.store.resolve(".gpg-identities/1.asc"), testKey.publicArmored())

        setup.trustKeys()

        assertEquals(TrustKeys(listOf(shown(testKey)), canStartOver = true, error = null), setup.step.value)
        assertEquals(emptySet(), settings().trustedKeys)
    }

    // Starting over.

    @Test
    fun `starting over deletes the new clone and nothing else`() = runBlocking<Unit> {
        cloneStore(*files(testKey))
        val mine = paths.root.resolve("mine").also { it.writeText("mine") }
        val outside = directory.resolve("outside").createDirectory()
        val precious = outside.resolve("precious").also { it.writeText("precious") }
        // Where they don't count as files of the store.
        paths.store.resolve(".git/info/directory").createSymbolicLinkPointingTo(outside)
        paths.store.resolve(".git/info/file").createSymbolicLinkPointingTo(precious)
        val before = settings()
        val names = { paths.root.listDirectoryEntries().map { it.name }.toSet() }
        val beside = names() - "store"

        setup.startOver()

        assertEquals(Remote(checkNotNull(before.cardIdentity), busy = false, error = null), setup.step.value)
        assertEquals(beside, names())
        assertEquals("mine", mine.readText())
        assertEquals("precious", precious.readText())
        assertEquals(before, settings())

        setup.clone(url)
        step<TrustKeys>()
    }

    @Test
    fun `starting over works after a restart too`() = runBlocking {
        cloneStore(file("$NAME.gpg", "not encrypted"))
        restart()
        assertTrue(step<TrustKeys>().canStartOver)

        setup.startOver()

        step<Remote>()
        assertFalse(paths.store.exists())
    }

    @Test
    fun `starting over keeps what the server doesn't have`() = runBlocking {
        cloneStore(*files(testKey), file(".gitignore", "ignored\n"))
        val changed = paths.store.resolve(".gpg-id")
        val committed = changed.readText()

        for (name in listOf(".gpg-id", "ignored", "new/mine.gpg")) {
            val file = paths.store.resolve(name)
            file.parent.createDirectories()
            file.writeText("mine")
            setup.startOver()
            assertIs<GitIoFailure>(step<TrustKeys>().error, name)
            assertEquals("mine", file.readText())
            if (file == changed) file.writeText(committed) else file.deleteExisting()
        }

        val mine = listOf(FileChange("mine.gpg", Ciphertext("mine".encodeToByteArray())))
        GitStoreRepository.open(paths.store, CommitIdentity("test", "test@example.invalid"), access(testKey))
            .throwIfError().use { it.exclusive { change("Add mine", mine) }.throwIfError() }
        setup.startOver()

        assertIs<GitIoFailure>(step<TrustKeys>().error)
        assertEquals("mine", paths.store.resolve("mine.gpg").readText())
    }

    @Test
    fun `a clone that the user placed is never deleted`() = runBlocking<Unit> {
        serve(*files(testKey))
        val _ = Files.createDirectory(paths.root)
        val access = access(testKey)
        access.knownHosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
        GitStoreRepository.clone(
            server.remote, paths.store, CommitIdentity("test", "test@example.invalid"), access,
        ).throwIfError().close()
        start()
        setup.readCard()

        val untracked = paths.store.resolve("mine.gpg")
        val change = listOf(
            {},
            { Git.open(paths.store.toFile()).use { val _ = it.branchCreate().setName("mine").call() } },
            { untracked.writeText("mine") },
        )
        for (each in change) {
            each()
            assertFalse(step<TrustKeys>().canStartOver)
            setup.startOver()
            assertIs<StoreIoFailure>(step<TrustKeys>().error)
            assertTrue(paths.store.resolve("$NAME.gpg").exists())
            restart()
        }
        assertEquals("mine", untracked.readText())
        Git.open(paths.store.toFile()).use { assertNotNull(it.repository.resolve("refs/heads/mine")) }
    }

    @Test
    fun `once the keys were trusted, the clone can't be started over`() = runBlocking {
        cloneStore(*files(testKey))
        assertTrue(marker.exists())
        setup.trustKeys()
        assertIs<AppState.Ready>(app.state.value)
        assertFalse(marker.exists())

        // As when the settings are lost.
        app.settings.update { it.copy(trustedKeys = emptySet()) }.throwIfError()
        restart()
        assertFalse(step<TrustKeys>().canStartOver)
        setup.startOver()

        assertIs<StoreIoFailure>(step<TrustKeys>().error)
        assertTrue(paths.store.resolve("$NAME.gpg").exists())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows has other permissions")
    fun `a marker that can't be removed doesn't stop setup, and goes at a later start`() = runBlocking {
        assumeFalse(System.getProperty("user.name") == "root")
        cloneStore(*files(testKey))
        val permissions = marker.parent.getPosixFilePermissions()
        marker.parent.setPosixFilePermissions(PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            setup.trustKeys()
            assertIs<AppState.Ready>(app.state.value)
            assertTrue(marker.exists())
        } finally {
            marker.parent.setPosixFilePermissions(permissions)
        }

        assertIs<AppState.Ready>(restart())
        assertFalse(marker.exists())
    }

    @Test
    fun `starting over doesn't touch a store that is a link`() = runBlocking {
        cloneStore(*files(testKey))
        val elsewhere = directory.resolve("elsewhere")
        val _ = Files.move(paths.store, elsewhere)
        paths.store.createSymbolicLinkPointingTo(elsewhere)

        setup.startOver()

        assertIs<StoreIoFailure>(step<TrustKeys>().error)
        assertTrue(Files.isSymbolicLink(paths.store))
        assertTrue(elsewhere.resolve(".git").exists(LinkOption.NOFOLLOW_LINKS))
    }

    private companion object {
        const val NAME = "personal/example.com"
        val testKey = TestKeys.rsa()
        val otherKey = TestKeys.rsa()
        val thirdKey = TestKeys.rsa(bits = 1024)
    }
}
