package no.rosbach.pass.app.setup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.store.CardCredentials
import no.rosbach.pass.app.store.LocalNetwork
import no.rosbach.pass.app.store.asGitIoFailure
import no.rosbach.pass.app.store.chooseCard
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.SetupError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.keys.KeyInspector
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.SubkeyUsage
import no.rosbach.pass.git.CommitIdentity
import no.rosbach.pass.git.GitStoreRepository
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlin.coroutines.CoroutineContext

/** [busy] while the step's work is going on. [error] is what the last try failed with. */
sealed interface SetupStep {
    data class Card(val busy: Boolean, val error: SetupError?) : SetupStep

    /** [publicKey] is the line to add at the git host. */
    data class Remote(val publicKey: String, val busy: Boolean, val error: SetupError?) : SetupStep

    /** The host isn't known. The user compares the fingerprint of its [key]. */
    data class HostKey(val key: UnknownHostKey) : SetupStep

    /**
     * [keys] are those of everyone that the store is encrypted to. [canStartOver] is whether [Setup.startOver] may
     * delete the store, which is only when setup has cloned it.
     */
    data class TrustKeys(val keys: List<RecipientKey>, val canStartOver: Boolean, val error: SetupError?) : SetupStep
}

/**
 * [fingerprint] is null when the store has no key for [spec]. [onThisCard] is whether the connected card can decrypt
 * with it. [spec] and [userId] are untrusted text.
 */
data class RecipientKey(val spec: String, val fingerprint: Fingerprint?, val userId: String?, val onThisCard: Boolean)

/**
 * The first run of the app: choosing the card, cloning the store, and trusting its keys. Each step is saved when it is
 * done, so a later run goes on where this one stopped:
 *
 * - [SetupStep.Card] until the settings have a card's SSH key. One that can't be read counts as missing, but not when
 *   the other steps are done: the store can be read without it, and `StoreSync.useConnectedCard` replaces it.
 * - [SetupStep.Remote], and maybe [SetupStep.HostKey], until there is something in [AppPaths.store]. Something that
 *   isn't a clone will do, as reading may still work, and it must not be replaced.
 * - [SetupStep.TrustKeys] until the settings have trusted keys.
 *
 * Each function belongs to the step it is described for. When that isn't the current one, or another call is working,
 * it does nothing. They return when their work is done, and how it went is in [step]. Cancelling one stops the work,
 * and the step can be tried again. Everything can be called from any thread.
 */
class Setup private constructor(private val context: Context) {
    /** What setup works with. For [onDone], see [resume]. */
    private class Context(
        val paths: AppPaths,
        val settings: SettingsFile,
        val card: CardAccess,
        val knownHosts: KnownHosts,
        val network: LocalNetwork?,
        val onDone: suspend () -> Unit,
    )

    // [resume] replaces it before anyone sees it.
    private val mutableStep = MutableStateFlow<SetupStep>(SetupStep.Card(busy = false, error = null))
    val step: StateFlow<SetupStep> = mutableStep.asStateFlow()

    /** Those that setup saves. */
    val settings: SettingsFile get() = context.settings

    /** Guards [working] and changes of [mutableStep], so that whoever sees a new step can act on it at once. */
    private val turn = Any()

    /** Whether a call is working. It stays true when setup is done. */
    private var working = false

    /** What to go back to from [SetupStep.HostKey], and what to clone once the host is trusted. */
    private class UnknownHost(val remote: RemoteUrl, val step: SetupStep.Remote)

    /** Set before each [SetupStep.HostKey]. */
    @Volatile
    private var unknownHost: UnknownHost? = null

    /**
     * Tells that setup made the clone, from when it is made until its keys are trusted. Git doesn't commit what is in
     * its own directory, and ignores files that it doesn't know there.
     */
    private val marker = context.paths.store.resolve(".git").resolve("passkmp-setup")

    private val store = PasswordStore(context.paths.store)
    private val credentials = CardCredentials(context.settings, context.card)
    private val access = GitAccess(credentials, context.knownHosts) { remote ->
        context.network?.permit(remote, mayAsk = true) ?: Unit.ok()
    }

    /**
     * From [SetupStep.Card], or from [SetupStep.Remote] to use another card than before: chooses the connected card.
     * It waits for one if the user brings it when it is asked for, see [CardAccess.wanted]. Needs no PIN, and forgets
     * the cached one when it is another card. When it fails, the card is the same as before.
     */
    suspend fun readCard() = work<SetupStep>({ it is SetupStep.Card || it is SetupStep.Remote }) { from ->
        mutableStep.value = from.with(busy = true, error = null)
        val identity = withContext(begun()) { CardSshIdentity.readWhenBrought(context.card.session) }
            .ifError { return@work from.with(busy = false, error = it) }
        // Not cancellable, or the step could show the key of the old card when the new one is saved.
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { chooseCard(identity, context.settings, context.card) }
                .ifError { return@withContext from.with(busy = false, error = it) }
            advance().ifError { from.with(busy = false, error = it) }
        }
    }

    /**
     * From [SetupStep.Remote]: clones the store at [url], which asks for the PIN through [CardAccess.prompt]. When the
     * host isn't known, nothing is cloned, and the next step is [SetupStep.HostKey]. When the host is on the local
     * network, the user may be asked to let the app reach that first.
     */
    suspend fun clone(url: String) = work<SetupStep.Remote> { from ->
        val remote = RemoteUrl.parse(url).ifError { return@work from.copy(error = it) }
        cloneFrom(remote, from.copy(error = null), begun())
    }

    /** From [SetupStep.HostKey]: trusts the key that is shown, and clones again. */
    suspend fun trustHost() = work<SetupStep.HostKey> { from ->
        val asked = checkNotNull(unknownHost) { "There is no host key without a clone" }
        val begun = begun()
        mutableStep.value = asked.step.copy(busy = true)
        withContext(Dispatchers.IO) { context.knownHosts.trust(from.key) }
            .ifError { return@work asked.step.copy(error = it) }
        cloneFrom(asked.remote, asked.step, begun)
    }

    /** From [SetupStep.HostKey]: back to [SetupStep.Remote], without trusting the key. */
    fun rejectHost() = work<SetupStep.HostKey> { checkNotNull(unknownHost).step }

    /**
     * From [SetupStep.TrustKeys]: trusts the keys that are shown, and no others, whatever the store has by now. When
     * none of the recipients has a key, nothing is trusted. The step is then made again, as the store may have changed.
     */
    suspend fun trustKeys() = work<SetupStep.TrustKeys> { from ->
        val shown = from.keys.mapNotNull { it.fingerprint?.hex }.toSet()
        if (shown.isEmpty()) return@work withContext(Dispatchers.IO) { keysToTrust() }
        // Not cancellable, or the step could still offer to start over when the keys are trusted.
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { context.settings.update { it.copy(trustedKeys = shown) } }
                .ifError { return@withContext from.copy(error = it) }
            advance().ifError { from.copy(error = it) }
        }
    }

    /**
     * From [SetupStep.TrustKeys]: deletes the clone, and goes back to [SetupStep.Remote]. The card and the known hosts
     * are kept. Only what setup has cloned itself is deleted, and only while the server has everything in it: a commit
     * that isn't pushed, or a file that isn't as committed, stops this with an error.
     */
    suspend fun startOver() = work<SetupStep.TrustKeys> { from ->
        // Not cancellable, or the step could still be about a clone that is gone.
        withContext(NonCancellable) {
            val aside = withContext(Dispatchers.IO) { setCloneAside() }
                .ifError { return@withContext from.copy(error = it) }
            val leftover = withContext(Dispatchers.IO) { deleteTree(aside) }
            val next = advance().ifError { return@withContext from.copy(error = it) }
            if (leftover is Outcome.Err && next is SetupStep.Remote) next.copy(error = leftover.error) else next
        }
    }

    /**
     * Runs [block] when the step is an [S] that [fits], and no other call is working. Its result is the next step, or
     * null when setup is done. When it is cancelled, the step that is showing stays, no longer busy.
     */
    private inline fun <reified S : SetupStep> work(fits: (S) -> Boolean = { true }, block: (S) -> SetupStep?) {
        val from = synchronized(turn) {
            (step.value as? S)?.takeIf { !working && fits(it) }?.also { working = true }
        } ?: return
        var isDone = false
        var next: SetupStep? = null
        try {
            next = block(from)
            isDone = next == null
        } finally {
            synchronized(turn) {
                working = isDone
                mutableStep.value = next ?: step.value.idle()
            }
        }
    }

    /** For the caller, which can be stopped with [CardAccess.stopUse] while it has the card, or waits for it. */
    private suspend fun begun(): CoroutineContext {
        val caller = currentCoroutineContext().job
        return context.card.begin(stop = { caller.cancel() })
    }

    /**
     * Clones from [remote]. [step] is the one to go back to when that fails. [begun] is [CardAccess.begin] from when
     * the user asked for it.
     */
    private suspend fun cloneFrom(remote: RemoteUrl, step: SetupStep.Remote, begun: CoroutineContext): SetupStep? {
        mutableStep.value = step.copy(busy = true)
        credentials.begun = begun
        GitStoreRepository.clone(remote, context.paths.store, NO_COMMITTER, access).ifError { error ->
            if (error !is UnknownHostKey) return step.copy(error = error)
            unknownHost = UnknownHost(remote, step)
            return SetupStep.HostKey(error)
        }.close()
        withContext(NonCancellable) { withContext(Dispatchers.IO) { markClone() } }
        return advance().ifError { step.copy(error = it) }
    }

    /**
     * The next step, from what has been saved. When there is none, it ends setup and is null. Not cancellable, or the
     * step could stay behind what has been done.
     */
    private suspend fun advance(): Outcome<SetupStep?, StoreIoFailure> = withContext(NonCancellable) {
        val next = withContext(Dispatchers.IO) { nextStep() }.ifError { return@withContext it.err() }
        if (next == null) context.onDone()
        next.ok()
    }

    private suspend fun nextStep(): Outcome<SetupStep?, StoreIoFailure> {
        val settings = context.settings.current.value
        val hasStore = hasStore().ifError { return it.err() }
        val hasTrusted = settings.trustedKeys.isNotEmpty()
        val identity = settings.cardIdentity?.let(CardSshIdentity::parse)
        val canDoWithout = settings.cardIdentity != null && hasStore && hasTrusted
        return when {
            identity == null && !canDoWithout -> SetupStep.Card(busy = false, error = null)
            identity != null && !hasStore -> SetupStep.Remote(identity.toLine(), busy = false, error = null)
            !hasTrusted -> keysToTrust()
            else -> {
                // Also at a later start, in case it was left behind.
                unmarkClone()
                null
            }
        }.ok()
    }

    /** Whether there is anything in [AppPaths.store]. */
    private fun hasStore(): Outcome<Boolean, StoreIoFailure> = io("open the store") {
        val directory = context.paths.store
        if (Files.isDirectory(directory)) Files.newDirectoryStream(directory).use { it.iterator().hasNext() }
        else !Files.notExists(directory)
    }

    /** Everyone that the store is encrypted to, once for each key. The error says why none of them can be trusted. */
    private suspend fun keysToTrust(): SetupStep.TrustKeys {
        val canStartOver = isMarkedClone()
        fun none(error: SetupError) = SetupStep.TrustKeys(emptyList(), canStartOver, error)
        val specs = store.allRecipientSets().ifError { return none(it) }.flatten().distinct()
        if (specs.isEmpty()) return none(NoGpgId(""))
        val files = store.publicKeyFiles().ifError { return none(it) }
        val keyring = PublicKeyring.load(files)
        // Without a card, nothing is marked. It isn't needed for this step.
        val onCard = context.card.session.withCard { _, info -> info.decryptionFingerprint }.ifError { null }
        val keys = specs.map { spec -> recipientKey(spec, keyring, onCard) }.distinctBy { it.fingerprint ?: it.spec }
        val error = if (keys.all { it.fingerprint == null }) RecipientNotFound(keys.first().spec) else null
        return SetupStep.TrustKeys(keys, canStartOver, error)
    }

    private fun recipientKey(spec: String, keyring: PublicKeyring, onCard: Fingerprint?): RecipientKey {
        val ring = keyring.resolve(spec)
            ?: return RecipientKey(spec, fingerprint = null, userId = null, onThisCard = false)
        return RecipientKey(
            spec,
            Fingerprint.of(ring.publicKey.fingerprint),
            KeyInspector.primaryUserId(ring),
            onThisCard = KeyInspector.subkeys(ring, SubkeyUsage.ENCRYPTION)
                .any { Fingerprint.of(it.key.fingerprint) == onCard },
        )
    }

    /** Whether setup made what is in [AppPaths.store], and it hasn't been put to use. False when in doubt. */
    private fun isMarkedClone(): Boolean =
        Files.isDirectory(context.paths.store, LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(marker.parent, LinkOption.NOFOLLOW_LINKS) &&
            Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)

    /** Best effort: without the marker the clone works, but can't be started over. */
    private fun markClone() {
        val _ = io("mark the clone") { Files.createFile(marker) }
    }

    /** Best effort: setup is done either way, and the next start tries again. */
    private fun unmarkClone() {
        if (isMarkedClone()) {
            val _ = io("unmark the clone") { Files.deleteIfExists(marker) }
        }
    }

    /** Renames the clone in one step, so that a crash can't leave half of it, and returns where it is. */
    private fun setCloneAside(): Outcome<Path, SetupError> {
        val directory = context.paths.store
        if (!isMarkedClone()) return StoreIoFailure(START_OVER, "setup didn't make this store").err()
        GitStoreRepository.open(directory, NO_COMMITTER, access).ifError { return it.asGitIoFailure().err() }
            .use { clone ->
                clone.unfinished?.let { return it.why.err() }
                val unpushed = clone.unpushedCommits().ifError { return it.err() }
                if (unpushed > 0 || clone.hasUncommittedFiles().ifError { return it.err() }) {
                    return GitIoFailure(START_OVER, "the store has changes that the server doesn't have").err()
                }
            }
        return io(START_OVER) {
            // Named as the temporary directory of a clone.
            val aside = directory.resolveSibling(".${directory.fileName}.tmp-${UUID.randomUUID()}")
            Files.move(directory, aside, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    /** Deletes [root] and what is in it. A symbolic link is deleted, and never followed. */
    private fun deleteTree(root: Path): Outcome<Unit, StoreIoFailure> = io(START_OVER) {
        val _ = Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                try {
                    Files.delete(file)
                } catch (e: AccessDeniedException) {
                    // Git's objects are read-only, which Windows doesn't delete.
                    if (!attrs.isRegularFile || !file.toFile().setWritable(true)) throw e
                    Files.delete(file)
                }
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private inline fun <T> io(operation: String, block: () -> T): Outcome<T, StoreIoFailure> {
        val e = try {
            return block().ok()
        } catch (e: IOException) {
            e
        } catch (e: DirectoryIteratorException) {
            e.cause ?: IOException(e)
        }
        return StoreIoFailure(operation, listOfNotNull(e::class.simpleName, e.message).joinToString(": ")).err()
    }

    private fun SetupStep.idle(): SetupStep = when (this) {
        is SetupStep.Card -> copy(busy = false)
        is SetupStep.Remote -> copy(busy = false)
        is SetupStep.HostKey, is SetupStep.TrustKeys -> this
    }

    /** For the two steps that [readCard] is for. */
    private fun SetupStep.with(busy: Boolean, error: SetupError?): SetupStep = when (this) {
        is SetupStep.Card -> copy(busy = busy, error = error)
        is SetupStep.Remote -> copy(busy = busy, error = error)
        is SetupStep.HostKey, is SetupStep.TrustKeys -> this
    }

    companion object {
        private const val START_OVER = "start over"

        /** For the clone while it is only setup that has it open. Nothing is committed then. */
        private val NO_COMMITTER = CommitIdentity("passkmp", "passkmp@localhost")

        /**
         * Setup at the first step that isn't done, or null when all are. [onDone] is called once, when the last step is
         * done, but not when the result is null. It can't be cancelled.
         */
        internal suspend fun resume(
            paths: AppPaths,
            settings: SettingsFile,
            card: CardAccess,
            knownHosts: KnownHosts,
            network: LocalNetwork? = null,
            onDone: suspend () -> Unit,
        ): Outcome<Setup?, StoreIoFailure> {
            val setup = Setup(Context(paths, settings, card, knownHosts, network, onDone))
            val first = withContext(Dispatchers.IO) { setup.nextStep() }.ifError { return it.err() }
                ?: return null.ok()
            setup.mutableStep.value = first
            return setup.ok()
        }
    }
}
