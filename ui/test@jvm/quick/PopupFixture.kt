package no.rosbach.pass.ui.quick

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.PhoneRules
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.copy.SystemClipboard
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.quick.QuickSearch
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.git.ssh.KnownHosts
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.zip.DeflaterOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * The models of the popup and of the main window, with a store of their own, and a simulated card with the PIN 123456.
 * Every entry holds [content]. The store isn't a clone, unless [isClone]. Then it is one of a server that isn't there.
 */
internal class PopupFixture(
    directory: Path,
    private val content: String = "secret\nlogin: me\nurl: example.com\n",
    private val isClone: Boolean = false,
    private val needsHandOver: Boolean = false,
    phone: PhoneRules? = null,
) : AutoCloseable {
    val scope = CoroutineScope(Dispatchers.Default)
    val paths = AppPaths(directory)
    val settings = SettingsFile.open(paths).throwIfError()
    private val sim = SimCardConnector(SoftwareOpenPgpCard(testKey))

    @Volatile
    var missing: CardUnavailableReason? = null

    @Volatile
    private var opening = CountDownLatch(0)

    /** The key that the entries are encrypted to. It isn't a trusted one in [settings]. */
    val recipient = testKey.recipient
    val publicKey = testKey.publicArmored()

    /** Keeps the card from being opened until the latch is let go. */
    fun slowCard(): CountDownLatch = CountDownLatch(1).also { opening = it }

    /** Whether something has its PIN and waits for [slowCard], so that whatever comes now is next. */
    @Volatile
    var isOpening: Boolean = false
        private set

    /** Called before the card decrypts. */
    @Volatile
    var onDecipher: () -> Unit = {}

    @Volatile
    var clipboard: String? = null
        private set

    lateinit var clipboardModel: SecretClipboard
        private set

    val copied = CopyOnWriteArrayList<String>()

    private val card = CardAccess(
        CardConnector {
            isOpening = true
            opening.await()
            isOpening = false
            missing?.let { return@CardConnector CardUnavailable(it).err() }
            sim.open().map { transport ->
                object : CardTransport by transport {
                    override fun transmit(apdu: ByteArray) = run {
                        if (apdu[1] == DECIPHER) onDecipher()
                        transport.transmit(apdu)
                    }
                }
            }
        },
        settings.current, scope, phone = phone,
    )

    val associations = Associations(paths)

    lateinit var model: QuickSearch
        private set

    lateinit var main: MainModel
        private set

    lateinit var store: StoreSession
        private set

    /** Makes the store with an entry for each of [names], and the model. */
    fun start(names: List<String>) = runBlocking {
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), card.session)
        val entry = Plaintext(content.encodeToByteArray())
            .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
        for (name in names) {
            paths.store.resolve("$name.gpg").apply { parent.createDirectories() }.writeBytes(entry.bytes)
        }
        if (isClone) makeClone(paths.store.resolve(".git"))
        val knownHosts = KnownHosts(paths.knownHosts)
        store = StoreSession.open(paths, settings, card, knownHosts).throwIfError()
        val system = object : SystemClipboard {
            override fun put(text: CharArray, secret: Boolean) = Unit.ok().also { clipboard = text.concatToString() }
            override fun clearOwn() = Unit.ok().also { clipboard = null }
        }
        val usage = UsageFile(paths)
        val secrets = SecretClipboard(system, settings.current, scope, needsHandOver = needsHandOver)
            .also { clipboardModel = it }
        val copier = EntryCopier(store, card, secrets, usage, scope)
        val sync = StoreSync(store, card, settings, knownHosts, associations)
        model = QuickSearch(store, sync, copier, card, usage, settings, scope)
        main = MainModel(
            store, sync, Browser(store, sync, copier, card, scope), copier, settings, card, secrets, scope,
            associations,
        )
        val _ = scope.launch(start = CoroutineStart.UNDISPATCHED) { model.copied.collect { copied += it.entry.path } }
    }

    /** By hand, so that nothing reads the git config of whoever runs this. It has one commit, with no files. */
    private fun makeClone(git: Path) {
        fun put(type: String, content: String): String {
            val bytes = "$type ${content.length}\u0000$content".encodeToByteArray()
            val id = MessageDigest.getInstance("SHA-1").digest(bytes).toHexString()
            val file = git.resolve("objects").resolve(id.take(2)).createDirectories().resolve(id.drop(2))
            DeflaterOutputStream(file.outputStream()).use { it.write(bytes) }
            return id
        }

        val author = "pass-kmp test <test@example.invalid> 0 +0000"
        val commit = put("commit", "tree ${put("tree", "")}\nauthor $author\ncommitter $author\n\nTest\n")
        git.resolve("refs/heads").createDirectories().resolve("main").writeText("$commit\n")
        git.resolve("HEAD").writeText("ref: refs/heads/main\n")
        git.resolve("config").writeText("[remote \"origin\"]\n\turl = ssh://git@127.0.0.1:1/store.git\n")
    }

    /** Gives the PIN, which is then cached. */
    fun unlock() = runBlocking {
        val use = async(Dispatchers.Default) {
            card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }
        }
        enterPinElsewhere()
        use.await().throwIfError()
    }

    /** Answers the prompt that the card waits for with the PIN, as another window does. */
    fun enterPinElsewhere() = runBlocking {
        card.prompt.filterNotNull().first().submit(Pin("123456".toCharArray()))
    }

    /** Uses the card as a sync does that was started in the main window. It is next for the card when this returns. */
    fun useCardElsewhere(): Deferred<*> = scope.async(start = CoroutineStart.UNDISPATCHED) {
        card.session.withUnlockedCard(emptySet(), PinPurpose.AUTHENTICATE) { _, _ -> }
    }

    /** Waits for what goes on, which may still write a file, so that the directory can be deleted after this. */
    override fun close() = runBlocking {
        opening.countDown()
        withTimeout(10.seconds) { scope.coroutineContext.job.cancelAndJoin() }
    }

    private companion object {
        const val DECIPHER: Byte = 0x2A
        val testKey = TestKeys.rsa(bits = 1024)
    }
}
