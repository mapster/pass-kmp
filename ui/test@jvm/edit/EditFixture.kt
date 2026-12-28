package no.rosbach.pass.ui.edit

import androidx.compose.runtime.key
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.copy.SystemClipboard
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.fill.Filling
import no.rosbach.pass.app.fill.KeptSecrets
import no.rosbach.pass.app.quick.QuickSearch
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.site.PublicSuffixes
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
import no.rosbach.pass.ui.components.now
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The models of the main window, with a clone of a store from a real SSH server, and a simulated card whose PIN is
 * remembered from the start. The entries are for [recipients], who are trusted. With a [phone], [simulated] is held to
 * that at first.
 */
internal class EditFixture(
    private val directory: Path,
    private val recipients: List<TestKey> = listOf(testKey),
    private val phone: ManualTap? = null,
) : AutoCloseable {
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val paths = AppPaths(directory)
    val settings = SettingsFile.open(paths).throwIfError()
    private val knownHosts = KnownHosts(paths.knownHosts)
    val simulated = SoftwareOpenPgpCard(testKey)
    val card = CardAccess(phone ?: SimCardConnector(simulated), settings.current, scope)
    private lateinit var server: GitTestServer
    lateinit var store: StoreSession
        private set
    private lateinit var sync: StoreSync
    lateinit var main: MainModel
        private set
    lateinit var quick: QuickSearch
        private set

    /** For filling in other apps. */
    lateinit var filling: Filling
        private set
    private lateinit var kept: KeptSecrets
    val associations = Associations(paths)

    @Volatile
    var clipboard: String? = null
        private set

    /** What the server has, by path. */
    private val files = sortedMapOf<String, ByteArray>()

    fun start(vararg entries: Pair<String, String>) = runBlocking {
        phone?.hold(simulated)
        val answering = scope.launch { card.prompt.collect { it?.submit(Pin("123456".toCharArray())) } }
        val identity = CardSshIdentity.read(card.session).throwIfError()
        settings.update { settings ->
            settings.copy(cardIdentity = identity.toLine(), trustedKeys = recipients.map { it.recipient }.toSet())
        }.throwIfError()
        server = GitTestServer(directory.resolve("remote.git"), identity.publicKey)
        files[".gpg-id"] = recipients.joinToString("") { it.recipient + "\n" }.encodeToByteArray()
        recipients.forEachIndexed { i, key -> files[".gpg-identities/$i.asc"] = key.publicArmored() }
        commit(*entries)
        knownHosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(card.session, identity)).ok()
        }
        val setup = CommitIdentity("setup", "setup@example.invalid")
        GitStoreRepository.clone(server.remote, paths.store, setup, GitAccess(credentials, knownHosts))
            .throwIfError().close()
        answering.cancelAndJoin()
        open()
    }

    /** As when its time is over. */
    fun forgetReplaced() = kept.justReplaced.clear()

    private suspend fun open() {
        store = StoreSession.open(paths, settings, card, knownHosts).throwIfError()
        sync = StoreSync(store, card, settings, knownHosts, associations)
        val system = object : SystemClipboard {
            override fun put(text: CharArray, secret: Boolean) = Unit.ok().also { clipboard = text.concatToString() }
            override fun clearOwn() = Unit.ok().also { clipboard = null }
        }
        val secrets = SecretClipboard(system, settings.current, scope)
        val usage = UsageFile(paths)
        val copier = EntryCopier(store, card, secrets, usage, scope)
        quick = QuickSearch(store, sync, copier, card, usage, settings, scope)
        main = MainModel(
            store, sync, Browser(store, sync, copier, card, scope), copier, settings, card, secrets, scope,
            associations,
        )
        val suffixes = CompletableDeferred(PublicSuffixes.parse(sequenceOf("com", "example")))
        kept = KeptSecrets(Clock.System, scope)
        filling = Filling(
            store, sync, copier, card, usage, settings, associations, kept, suffixes, scope,
        )
    }

    /** Commits [entries] on the server, as another device does. A null content deletes one. */
    private fun commit(vararg entries: Pair<String, String?>) {
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), card.session)
        for ([name, content] in entries) {
            // Each char is one byte, so that there can be some that aren't UTF-8.
            if (content == null) files -= "$name.gpg"
            else files["$name.gpg"] = Plaintext(content.toByteArray(Charsets.ISO_8859_1))
                .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError().bytes
        }
        val _ = server.repository
            .commitFiles("main", *files.map { [path, bytes] -> RemoteFile(path, bytes) }.toTypedArray())
    }

    /** Has another device change [entries], and syncs. What was saved here is pushed first, so there is no conflict. */
    fun changeElsewhere(vararg entries: Pair<String, String?>) = runBlocking {
        val _ = sync.now().throwIfError()
        commit(*entries)
        val _ = sync.now().throwIfError()
    }

    /** Has another device add files as they are, and syncs. */
    fun addFiles(vararg added: Pair<String, ByteArray>) = runBlocking {
        files += added
        commit()
        val _ = sync.now().throwIfError()
    }

    /** Changes [entries] here, and to something else on another device, and has a sync find that. Null deletes. */
    fun changeOnBoth(vararg entries: Triple<String, String?, String?>) = runBlocking {
        for ([path, mine, _] in entries) {
            val name = EntryName.parse(path).throwIfError()
            val opened = store.passwords.open(name).throwIfError()
            if (mine == null) store.passwords.delete(name, opened.version).throwIfError()
            else store.passwords.edit(name, Entry.parse(Plaintext(mine.encodeToByteArray())), opened.version)
                .throwIfError()
        }
        commit(*entries.map { it.first to it.third }.toTypedArray())
        val _ = sync.now().throwIfError()
    }

    /** Renames [from] to [to] here, or [there] on another device, and changes it to [content] on the other side. */
    fun renameAndChange(from: String, to: String, content: String, there: Boolean) = runBlocking {
        val name = EntryName.parse(from).throwIfError()
        if (there) {
            val opened = store.passwords.open(name).throwIfError()
            val changed = Entry.parse(Plaintext(content.encodeToByteArray()))
            store.passwords.edit(name, changed, opened.version).throwIfError()
            files["$to.gpg"] = files.getValue("$from.gpg")
            commit(from to null)
        } else {
            store.passwords.move(name, EntryName.parse(to).throwIfError()).throwIfError()
            commit(from to content)
        }
        val _ = sync.now().throwIfError()
    }

    /** Changes `.gpg-id` here and on another device, which each add a line, and has a sync find that. */
    fun changeRecipientsOnBoth(mine: String, theirs: String) = runBlocking {
        val old = files.getValue(".gpg-id")
        val changed = FileChange(".gpg-id", Ciphertext(old + "$mine\n".encodeToByteArray()))
        repository.exclusive { change("Change it", listOf(changed)) }.throwIfError()
        files[".gpg-id"] = old + "$theirs\n".encodeToByteArray()
        commit()
        val _ = sync.now().throwIfError()
    }

    /** Adds the entry [name] here, and a folder with its file's name on another device, and has a sync find that. */
    fun addEntryAndFolder(name: String, vararg inFolder: Pair<String, ByteArray>) = runBlocking {
        val entry = FileChange("$name.gpg", Ciphertext(files.values.last()))
        repository.exclusive { change("Add it", listOf(entry)) }.throwIfError()
        files += inFolder.map { [path, content] -> "$name.gpg/$path" to content }
        commit()
        val _ = sync.now().throwIfError()
    }

    /** Makes a commit that the server doesn't have. Until the latch is let go, that answers nobody. */
    fun changeAndHang(from: String, to: String): CountDownLatch = runBlocking {
        store.passwords.move(EntryName.parse(from).throwIfError(), EntryName.parse(to).throwIfError()).throwIfError()
        store.refresh().throwIfError()
        checkNotNull(store.sync).refresh()
        CountDownLatch(1).also { held -> server.beforeCommand = { held.await() } }
    }

    val unpushed: Int? get() = store.sync?.state?.value?.unpushed

    /** Syncs, but not from the main window, which is what it sees of a sync in the background. */
    fun syncBehind(): Job = scope.launch { val _ = sync.now() }

    /** It is internal in `app`. */
    private val repository: GitStoreRepository
        get() = StoreSession::class.java.getMethod("getRepository\$app").invoke(store) as GitStoreRepository

    /** What the entry has now. */
    fun content(path: String): String = runBlocking {
        val entry = store.passwords.read(EntryName.parse(path).throwIfError()).throwIfError()
        entry.toBytes().use { it.bytes.toString(Charsets.ISO_8859_1) }.also { entry.clear() }
    }

    /** Opens the store again, after something has damaged its repository. */
    fun breakClone() = runBlocking {
        store.close()
        paths.store.resolve(".git/HEAD").deleteExisting()
        open()
    }

    val listed: List<String> get() = store.listing.value.names.map { it.path }

    /** From here on, a change is recorded, but the files don't get it. */
    fun blockFiles() {
        val _ = paths.store.resolve(".git/index.lock").createFile()
    }

    /** Keeps every change waiting until the latch is let go. */
    fun holdChanges(): CountDownLatch = runBlocking {
        val held = CountDownLatch(1)
        val reached = CompletableDeferred<Unit>()
        scope.launch(Dispatchers.IO) {
            repository.exclusive {
                reached.complete(Unit)
                held.await()
            }
        }
        reached.await()
        held
    }

    /** Keeps every save waiting before it has read anything, until the latch is let go. */
    fun holdSaves(): CountDownLatch {
        val held = CountDownLatch(1)
        // All that `Dispatchers.IO` has.
        val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
        val busy = CountDownLatch(threads)
        repeat(threads) {
            scope.launch(Dispatchers.IO) {
                busy.countDown()
                held.await()
            }
        }
        busy.await()
        return held
    }

    fun forgetPin() = runBlocking { card.clearPin().join() }

    /** With the card there, as after the user has typed it. */
    fun rememberPin() = runBlocking {
        val answering = scope.launch { card.prompt.filterNotNull().first().submit(Pin("123456".toCharArray())) }
        card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }.throwIfError()
        answering.cancelAndJoin()
    }

    /** Has the PIN asked for, as a sync does. */
    fun askForPin(): Job {
        runBlocking { card.clearPin().join() }
        val asking = scope.launch {
            val _ = card.session.withUnlockedCard(emptySet(), PinPurpose.AUTHENTICATE) { _, _ -> }
        }
        runBlocking { card.prompt.filterNotNull().first() }
        return asking
    }

    override fun close() {
        runBlocking { withTimeout(10.seconds) { scope.coroutineContext.job.cancelAndJoin() } }
        if (::store.isInitialized) store.close()
        if (::server.isInitialized) server.close()
    }

    companion object {
        val testKey = TestKeys.rsa()

        /** Its encryption subkey has expired. */
        val expiredKey by lazy { TestKeys.rsa(bits = 1024, encryptionExpiresAfter = 1.hours) }
        val revokedKey by lazy { TestKeys.rsa(bits = 1024, revokeEncryption = true) }
    }
}
