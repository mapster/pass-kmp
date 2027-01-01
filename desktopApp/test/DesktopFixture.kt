package no.rosbach.pass

import androidx.compose.ui.window.application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.Hotkey
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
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
import no.rosbach.pass.hotkey.GlobalHotkey
import no.rosbach.pass.ipc.Command
import no.rosbach.pass.ipc.sendCommand
import no.rosbach.pass.tray.AppTray
import no.rosbach.pass.tray.TrayAction
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.revwalk.ObjectWalk
import org.eclipse.jgit.revwalk.RevWalk
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The app in [directory], which stays as it is until a function here changes it. Its simulated card has [pin]. */
internal class DesktopFixture(
    directory: Path,
    private val pin: String,
    private val clipboard: () -> DesktopClipboard,
) : AutoCloseable {
    /** With the PIN 123456. */
    constructor(directory: Path, clipboard: () -> DesktopClipboard) : this(directory, "123456", clipboard)

    val paths = AppPaths(directory)
    val socket: Path = directory.resolve("passkmp.sock")
    private val sim = SimCardConnector(SoftwareOpenPgpCard(testKey, pin))

    @Volatile
    private var opening = CountDownLatch(0)

    /** Keeps the card from being opened until the latch is let go. */
    fun slowCard(): CountDownLatch = CountDownLatch(1).also { opening = it }

    @Volatile
    private var touch = CountDownLatch(0)

    /** From now on, the card does nothing until the latch is let go. */
    fun waitForTouch(): CountDownLatch = CountDownLatch(1).also { touch = it }

    fun removeCard() {
        sim.card = null
    }

    fun stopServer() = checkNotNull(server).close()

    /** What opening the card throws from now on, which nobody expects. */
    @Volatile
    var cardFailure: RuntimeException? = null

    /** Keeps the server from letting anyone log in until the second latch is let go. The first tells of a try. */
    fun holdLogin(): Pair<CountDownLatch, CountDownLatch> {
        val [reached, goOn] = CountDownLatch(1) to CountDownLatch(1)
        checkNotNull(server).beforeAuthentication = {
            reached.countDown()
            goOn.await()
        }
        return reached to goOn
    }

    /** How many times the card was opened. */
    @Volatile
    var cardUses = 0
        private set

    private val connector = CardConnector {
        cardUses++
        opening.await()
        cardFailure?.let { throw it }
        sim.open().map { transport ->
            object : CardTransport by transport {
                override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
                    touch.await()
                    return transport.transmit(apdu)
                }
            }
        }
    }

    lateinit var desktop: DesktopApp
        private set
    private var windows: Thread? = null
    private var server: GitTestServer? = null

    val popup: Popup get() = checkNotNull(desktop.popup)
    val phase: QuickPhase get() = popup.search.state.value.phase

    /** Makes a store that is set up, with an entry for each of [names] that holds [content]. */
    fun setUp(names: List<String>, content: String = "password\nlogin: me\n", clipboardSeconds: Int = 45) {
        val session = CardSession(sim, noPin)
        val entry = encrypt(content)
        for (name in names) {
            paths.store.resolve("$name.gpg").apply { parent.createDirectories() }.writeBytes(entry.bytes)
        }
        val identity = runBlocking { CardSshIdentity.read(session) }.throwIfError()
        SettingsFile.open(paths).throwIfError().update {
            it.copy(
                cardIdentity = identity.toLine(),
                trustedKeys = setOf(testKey.primaryFingerprint.hex),
                clipboardSeconds = clipboardSeconds,
            )
        }.throwIfError()
    }

    private fun encrypt(content: String): Ciphertext {
        val session = CardSession(sim, noPin)
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), session)
        return Plaintext(content.encodeToByteArray())
            .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
    }

    /** Starts a server with an empty repository in [directory], which knows the card. */
    fun serve(directory: Path): GitTestServer {
        val identity = runBlocking { CardSshIdentity.read(CardSession(sim, noPin)) }.throwIfError()
        return GitTestServer(directory, identity.publicKey).also { server = it }
    }

    /** Has another device push a commit. The store then has exactly [entries], from names to contents, and [files]. */
    fun push(entries: Map<String, String>, vararg files: RemoteFile): ObjectId =
        checkNotNull(server).repository.commitFiles(
            "main",
            file(".gpg-id", testKey.recipient + "\n"),
            file(".gpg-identities/test.asc", testKey.publicArmored().decodeToString()),
            *entries.map { [name, content] -> RemoteFile("$name.gpg", encrypt(content).bytes) }.toTypedArray(),
            *files,
        )

    /** What another device with the same key reads in the entry [name], once it has the last push. Null without one. */
    fun pushed(name: String): String? {
        val repository = checkNotNull(server).repository
        val file = repository.resolve("main:$name.gpg") ?: return null
        val provider = object : PinProvider {
            override suspend fun requestPin(request: PinRequest) = Pin(pin.toCharArray())
        }
        // A card of its own, so that nothing depends on what the app has done with the other.
        val session = CardSession(SimCardConnector(SoftwareOpenPgpCard(testKey, pin)), provider)
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), session)
        val content = Ciphertext(repository.open(file).bytes)
        return runBlocking { crypto.decrypt(content) }.throwIfError().use { it.bytes.decodeToString() }
    }

    /** Whether [commit] is in the history of the server. */
    fun isPushed(commit: ObjectId): Boolean {
        val repository = checkNotNull(server).repository
        return RevWalk(repository).use { walk ->
            walk.isMergedInto(walk.parseCommit(commit), walk.parseCommit(repository.resolve("main")))
        }
    }

    /**
     * Every object in the app's clone, one after another, as git compresses them in the files: all that are in a file of
     * their own, as those are that the app makes, also when nothing leads to them, and the whole history.
     */
    fun historyBytes(): ByteArray = Git.open(paths.store.toFile()).use { git ->
        val objects = ByteArrayOutputStream()
        ObjectWalk(git.repository).use { walk ->
            for (ref in git.repository.refDatabase.refs) walk.markStart(walk.parseAny(ref.objectId))
            generateSequence { walk.next() }.forEach { objects.writeBytes(walk.objectReader.open(it).bytes) }
            generateSequence { walk.nextObject() }.forEach { objects.writeBytes(walk.objectReader.open(it).bytes) }
        }
        val loose = Files.walk(git.repository.directory.toPath().resolve("objects")).use { paths ->
            paths.map { "${it.parent.fileName}${it.fileName}" }.filter(ObjectId::isId).toList()
        }
        for (id in loose) objects.writeBytes(git.repository.open(ObjectId.fromString(id)).bytes)
        objects.toByteArray()
    }

    /** Puts [content] in the app's clone as an object that nothing leads to. */
    fun insertObject(content: ByteArray) = Git.open(paths.store.toFile()).use { git ->
        git.repository.newObjectInserter().use {
            val _ = it.insert(Constants.OBJ_BLOB, content)
            it.flush()
        }
    }

    /**
     * Makes a store that is a clone from a new server, which the app only knows if it [isHostKnown]. Its entry
     * `personal/example.com` has [entry], or can't be decrypted when that is null.
     */
    fun setUpClone(isHostKnown: Boolean, entry: String? = null) {
        val identity = runBlocking { CardSshIdentity.read(CardSession(sim, noPin)) }.throwIfError()
        val server = GitTestServer(paths.root.resolve("remote.git"), identity.publicKey).also { this.server = it }
        val _ = server.repository.commitFiles(
            "main",
            file(".gpg-id", testKey.recipient + "\n"),
            file(".gpg-identities/test.asc", testKey.publicArmored().decodeToString()),
            if (entry == null) file("personal/example.com.gpg", "content")
            else RemoteFile("personal/example.com.gpg", encrypt(entry).bytes),
        )
        val key = server.hostKey("ssh-ed25519")
        val setupHosts = KnownHosts(paths.root.resolve("setup-hosts")).apply { trust(key).throwIfError() }
        if (isHostKnown) KnownHosts(paths.knownHosts).trust(key).throwIfError()
        val pin = object : PinProvider {
            override suspend fun requestPin(request: PinRequest) = Pin("123456".toCharArray())
        }
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) =
                listOf(CardSshSigner(CardSession(sim, pin), identity)).ok()
        }
        val access = GitAccess(credentials, setupHosts)
        runBlocking { GitStoreRepository.clone(server.remote, paths.store, SETUP, access) }.throwIfError().close()
        SettingsFile.open(paths).throwIfError().update {
            it.copy(cardIdentity = identity.toLine(), trustedKeys = setOf(testKey.primaryFingerprint.hex))
        }.throwIfError()
    }

    /** Keeps every change to the store waiting until the latch is let go. */
    fun holdChanges(): CountDownLatch = runBlocking {
        val store = (desktop.state as AppState.Ready).store
        // It is internal in `app`.
        val repository = store.javaClass.getMethod("getRepository\$app").invoke(store) as GitStoreRepository
        val held = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        val _ = desktop.scope.launch(Dispatchers.IO) {
            repository.exclusive {
                reached.complete(Unit)
                held.await()
            }
        }
        reached.await()
        held
    }

    fun start(
        copiesNeedFocus: Boolean = true,
        createTray: ((TrayAction) -> Unit) -> AppTray? = { null },
        onQuit: () -> Unit = {},
        createHotkey: (() -> Unit) -> GlobalHotkey? = { null },
        autostart: Autostart? = null,
        isSway: Boolean = false,
    ): DesktopApp {
        desktop = DesktopApp(
            paths, socket, connector, clipboard(), copiesNeedFocus, onQuit, createTray, HOTKEY, createHotkey,
            autostart, isSway,
        )
        return desktop
    }

    /**
     * Shows the windows as `main` does, in a session of `scripts/ui-session.sh`, and waits until the store is open, or
     * until setup has begun if it isn't [isSetUp].
     *
     * In a new session, any X11 program, `xev` too, misses the first key that `xdotool` sends. So that one is sent
     * here.
     */
    fun startWithWindows(isSetUp: Boolean = true, createTray: ((TrayAction) -> Unit) -> AppTray? = { null }) {
        key("Shift_L")
        prepareWindows()
        val desktop = start(createTray = createTray)
        windows = thread(name = "windows") { application(exitProcessOnExit = false) { DesktopWindows(desktop) } }
        until("the app is ready") {
            if (isSetUp) desktop.state is AppState.Ready else desktop.state is AppState.SettingUp
        }
    }

    fun send(command: Command) = assertTrue(sendCommand(socket, command))

    /**
     * Opens the popup and waits until it has been drawn, and has the focus for good. When a window is shown, it gets
     * the focus, loses it and gets it back. What is typed in between is lost before it gets to Java. That takes a few
     * milliseconds, but longer for the first window of a process, and over 100 when the computer is busy. So this waits
     * until the popup, too, has found that it gets keys. [ask] asks for it [times] times.
     */
    fun quick(times: Int = 1, ask: () -> Unit = { send(Command.QUICK) }) {
        val before = popup.showings
        ask()
        until("the popup is drawn") { popup.showings == before + times && popup.firstFrameAfter != null }
        untilFocused()
    }

    /** Asks for the popup with [request], on the UI thread, and waits until it has the focus for good. */
    fun ask(request: () -> Unit) {
        java.awt.EventQueue.invokeAndWait(request)
        untilFocused()
    }

    private fun untilFocused() {
        var since = System.nanoTime()
        until("the popup has the focus") {
            if (!popup.isVisible || popup.isPresenting || !hasFocus("passkmp-quick")) since = System.nanoTime()
            System.nanoTime() - since > 100_000_000
        }
    }

    val isWindowsGone: Boolean get() = windows?.isAlive == false

    override fun close() {
        opening.countDown()
        touch.countDown()
        server?.close()
        if (!::desktop.isInitialized) return
        java.awt.EventQueue.invokeAndWait { desktop.quit() }
        windows?.join(10_000)
        assertTrue(desktop.close(), "It takes too long to close")
    }

    companion object {
        private val noPin = object : PinProvider {
            override suspend fun requestPin(request: PinRequest) = error("No PIN is needed")
        }
        val HOTKEY = checkNotNull(Hotkey.parse("ctrl+alt+p"))
        private val SETUP = CommitIdentity("setup", "setup@example.invalid")
        val testKey = TestKeys.rsa()

        /** Not one that was closed, of which AWT may still say that it has the focus. */
        fun hasFocus(title: String): Boolean = java.awt.Window.getWindows()
            .any { (it as? java.awt.Frame)?.title == title && it.isDisplayable && it.isFocused }

        fun until(what: String, seconds: Long = 10, condition: () -> Boolean) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (!condition()) {
                assertTrue(System.nanoTime() < end, "Not in $seconds s: $what")
                Thread.sleep(5)
            }
        }

        /** What [command] prints. It gets 5 seconds. */
        fun run(vararg command: String): String {
            val process = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                val output = process.inputStream.readBytes().decodeToString()
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "${command.first()} takes too long")
                return output
            } finally {
                process.destroyForcibly()
            }
        }

        fun type(text: String) = assertEquals("", run("xdotool", "type", "--delay", "20", text))

        fun key(name: String) = assertEquals("", run("xdotool", "key", name))
    }
}
