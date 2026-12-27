package no.rosbach.pass.app.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.app.card.PromptSource
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.ExpiredRecipient
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.StoreListing
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.ImportKeyError
import no.rosbach.pass.core.errors.KeyChanged
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinKdfUnsupported
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.ReadEntryError
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.TrustKeyError
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.NoChanges
import no.rosbach.pass.core.sync.SyncService
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.KeyInspector
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.SubkeyUsage
import no.rosbach.pass.git.CommitIdentity
import no.rosbach.pass.git.GitCredentialProvider
import no.rosbach.pass.git.GitStoreRepository
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.ssh.SshSignatureAlgorithm
import no.rosbach.pass.git.ssh.SshSigner
import no.rosbach.pass.git.transport.GitAccess
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaInstant

/**
 * The user's store while the app runs: its entries, its keys, and the sync of it. Can be used from several threads.
 *
 * Reading passwords needs no git. When the store can't be opened as a repository, [sync] is null, [syncProblem] says
 * why, and [passwords] refuses every change, for the same reason. The first of the trusted keys that has a usable user
 * ID makes the commits, but the key on the card goes before the others. That is decided when the store is opened.
 *
 * What the app saves is a commit before it is in the files, and a commit has nothing but that. So a file that differs
 * from the last commit was changed by something else. It is never committed, and so never pushed: a sync does nothing
 * then, and ends with `FilesChangedOutside`.
 */
class StoreSession private constructor(
    private val store: PasswordStore,
    private val settings: SettingsFile,
    private val session: CardSession,
    private val credentials: CardCredentials,
    private val localKeys: LocalKeys,
    opened: Outcome<GitStoreRepository, OpenError>,
    /** See [AppPaths.setAside]. */
    val setAside: Path,
    private val clock: Clock,
) : AutoCloseable {
    /** The clone, or null as [sync] is. */
    internal val repository: GitStoreRepository? = opened.valueOrNull()

    /** The one that [crypto] has. This and [inStore] are only used while the keys are loaded. */
    private var keyring = PublicKeyring.of()

    /** The keys in [keyring] that the store has. */
    private var inStore = emptySet<Fingerprint>()

    // Without keys until they are loaded. That is enough for reading, which takes the card's key.
    private val crypto = ReloadingCrypto(passCrypto(keyring, settings.current.value.trusted()))

    val syncProblem: OpenError? = opened.errorOrNull()

    val passwords: PassService = PassService(
        store, crypto, repository ?: NoChanges(checkNotNull(syncProblem).asGitIoFailure().detail), clock,
    )

    /** Null when [syncProblem] says why. */
    val sync: SyncService? = repository?.let {
        SyncService(it, clock, unfinished = it.unfinished?.takeUnless { left -> left.isChange }?.why)
    }

    private val mutableListing = MutableStateFlow(StoreListing(emptyList(), emptyList()))
    private val mutableProfiles = MutableStateFlow(emptyList<String>())
    private val mutableKeyWarnings = MutableStateFlow(emptyList<KeyWarning>())

    /** The entries as of the last [refresh]. */
    val listing: StateFlow<StoreListing> = mutableListing.asStateFlow()

    /** The top-level folders with entries in them, sorted by name, whatever the case. */
    val profiles: StateFlow<List<String>> = mutableProfiles.asStateFlow()

    /** What is wrong with the keys of the recipients in the store, as of the last [refresh]. Most urgent first. */
    val keyWarnings: StateFlow<List<KeyWarning>> = mutableKeyWarnings.asStateFlow()

    private val mutableUntrustedKeys = MutableStateFlow(emptyList<UntrustedKey>())
    private val mutableBrokenKeys = MutableStateFlow(emptyList<AppFileUnusable>())

    /** The keys in [keyWarnings] that aren't trusted, once each, as of the last [refresh]. */
    val untrustedKeys: StateFlow<List<UntrustedKey>> = mutableUntrustedKeys.asStateFlow()

    /** The files in [AppPaths.keys] that can't be used, and so are left out, as of the last [refresh]. */
    val brokenKeys: StateFlow<List<AppFileUnusable>> = mutableBrokenKeys.asStateFlow()

    /**
     * Whether logging in to the remote may ask the user for the PIN. When not, and none is cached, a sync that needs it
     * ends with `PinEntryCancelled`. It is looked at when the server wants the signature, so it is for every sync that
     * runs then: whoever changes it must see to that there is only one.
     */
    internal var syncMayPrompt: Boolean by credentials::mayPrompt

    /** What the PIN is asked for in the context of: [CardAccess.begin], from when the sync began that runs now. */
    internal var syncBegun: CoroutineContext by credentials::begun

    /**
     * One in [setAside] that isn't there yet, as far as can be told, named by the time. Only while no other call is
     * about to make one. When [setAside] can't be used, making this one says why.
     */
    internal fun newSetAside(): Outcome<Path, GitIoFailure> {
        val now = clock.now().toJavaInstant().atZone(ZoneId.systemDefault())
        // Without a colon, which Windows doesn't allow.
        val name = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(now)
        // Not `notExists`, which is also false when it can't be told, and then it is for every name.
        val free = (1..MAX_SAME_NAMES).map { setAside.resolve(if (it == 1) name else "$name ($it)") }
            .firstOrNull { !Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
        return free?.ok()
            ?: GitIoFailure("put the files back", "The folder $setAside has too many folders named $name").err()
    }

    /**
     * Decrypts what [side] has in [file], as [PassService.read] does for an entry. The caller clears it. When that side
     * deleted it, that is [EntryNotFound].
     */
    internal suspend fun readConflict(file: ConflictedFile, side: ConflictSide): Outcome<Entry, ReadEntryError> {
        val ciphertext = conflictVersion(file, side).ifError { return it.err() } ?: return EntryNotFound(file.path).err()
        return crypto.decrypt(ciphertext).ifError { return it.err() }.use { Entry.parse(it).ok() }
    }

    /** What [side] has in [file], or null when it deleted that. This reads files. */
    internal fun conflictVersion(file: ConflictedFile, side: ConflictSide): Outcome<Ciphertext?, StoreIoFailure> =
        checkNotNull(repository).conflictVersion(file, side)
            .ifError { return StoreIoFailure(it.operation, it.detail).err() }.ok()

    /** The IDs of the expired keys that the user said yes to. */
    private val confirmed = ConcurrentHashMap.newKeySet<String>()

    /** What [PassService.create], [PassService.edit] and [PassService.repair] may encrypt to although it has expired. */
    internal val confirmedKeys: Set<String> get() = confirmed.toSet()

    /** The user has seen that the keys with these IDs have expired, and wants to encrypt to them until the app ends. */
    fun confirmExpired(keyIds: Set<String>) {
        confirmed += keyIds
    }

    /** Those of [keys] that the user must be asked about first. */
    fun unconfirmed(keys: List<ExpiredRecipient>): List<ExpiredRecipient> = keys.filter { it.keyId !in confirmed }

    /** All keys to ask about when [name] can't be encrypted because of [error], which has only the first of them. */
    internal suspend fun toConfirm(error: RecipientExpired, name: EntryName): List<ExpiredRecipient> {
        val expired = withContext(Dispatchers.IO) { passwords.expiredRecipients(name) }.ifError { emptyList() }
        val unconfirmed = unconfirmed(expired)
        if (unconfirmed.any { it.keyId == error.keyId }) return unconfirmed
        return unconfirmed + ExpiredRecipient(error.spec, error.keyId, error.expiredAt)
    }

    private val mutableRefreshes = MutableStateFlow(0)

    /** How many times the entries were listed again. Their files may have changed also when [listing] hasn't. */
    internal val refreshes: StateFlow<Int> = mutableRefreshes.asStateFlow()

    /** Held by a [refresh], so that an older one can't replace what a newer one found. */
    private val refreshing = Mutex()
    private val closed = AtomicBoolean()

    /**
     * Lists the entries again, and reads the key files again, those of [LocalKeys] too. [Settings.trustedKeys]
     * and [Settings.expiryWarningDays] count from here on. Call it after a sync, after changing those settings, and now
     * and then, as keys expire.
     *
     * A key file that is damaged is left out. When the store can't be listed, nothing changes. When only the key files
     * can't be read, the result is an error too, but just the keys stay as they were.
     */
    suspend fun refresh(): Outcome<Unit, StoreIoFailure> = refreshing.withLock {
        withContext(Dispatchers.IO) {
            list().ifError { return@withContext it.err() }
            mutableRefreshes.update { it + 1 }
            loadKeys()
        }
    }

    /**
     * Keeps the key in [file] that is for [recipient], see [LocalKeys.find]. It isn't trusted by this, so it is among
     * the [untrustedKeys] afterwards, unless the user has trusted it before. An error means that nothing was kept.
     */
    suspend fun importKey(file: Path, recipient: String): Outcome<ImportedKey, ImportKeyError> {
        val imported = withContext(Dispatchers.IO) {
            val found = localKeys.find(file, recipient).ifError { return@withContext it.err() }
            localKeys.keep(found).map { found.fingerprint }
        }.ifError { return it.err() }
        refresh().ifError { return ImportedKey(isUsed = false, hasOther = false, unread = it).ok() }
        val used = refreshing.withLock { keyring }.resolve(recipient)?.publicKey?.fingerprint?.let(Fingerprint::of)
        return ImportedKey(isUsed = used == imported, hasOther = used != null && used != imported, unread = null).ok()
    }

    /**
     * Has new passwords encrypted to [key], which the user was shown as it is here, one of [untrustedKeys]. The key
     * files are read again first. When another key is there for one of its recipients by now, or it is for others too,
     * that is [KeyChanged]. An error means that nothing was trusted.
     */
    suspend fun trustKey(key: UntrustedKey): Outcome<TrustedKey, TrustKeyError> {
        val unread = refresh().errorOrNull()
        if (key.fingerprint in settings.current.value.trusted()) return TrustedKey(unread).ok()
        if (unread != null) return unread.err()
        val now = untrustedKeys.value.find { it.fingerprint == key.fingerprint }
        if (now?.recipients != key.recipients) return KeyChanged.err()
        withContext(Dispatchers.IO) {
            settings.update { it.copy(trustedKeys = it.trustedKeys + key.fingerprint.hex) }
        }.ifError { return it.err() }
        return TrustedKey(unread = refresh().errorOrNull()).ok()
    }

    private fun list(): Outcome<Unit, StoreIoFailure> {
        val found = store.list().ifError { return it.err() }
        mutableListing.value = found
        mutableProfiles.value = found.names.filter { it.parent != null }.map { it.segments.first() }.distinct()
            // The names come sorted by their whole paths, where `work-old/a` is before `work/a`.
            .sortedWith(String.CASE_INSENSITIVE_ORDER.thenBy { it })
        return Unit.ok()
    }

    /** Loads the keys if it can, and looks at the health of those it has in any case. Call it after [list]. */
    private fun loadKeys(): Outcome<Unit, StoreIoFailure> {
        val now = settings.current.value
        val trusted = now.trusted()
        val local = localKeys.load(trusted)
        mutableBrokenKeys.value = local.broken
        val loaded = store.publicKeyFiles().map { files ->
            inStore = PublicKeyring.load(files).fingerprints()
            // The store's first, so that a key that it gets for a recipient goes before the one that was imported.
            keyring = PublicKeyring.load(files + local.files)
            crypto.current = passCrypto(keyring, trusted)
        }
        val health = crypto.keyHealth(recipients(), clock.now(), now.expiryWarningDays.days)
        val warnings = keyWarnings(health, trusted)
        // Before the warnings, which are what leads to them.
        mutableUntrustedKeys.value = untrusted(warnings)
        mutableKeyWarnings.value = warnings
        return loaded
    }

    private fun untrusted(warnings: List<KeyWarning>): List<UntrustedKey> =
        warnings.filterIsInstance<KeyWarning.Untrusted>().groupBy { it.fingerprint }.map { [fingerprint, same] ->
            UntrustedKey(
                fingerprint,
                userId = keyring.resolve(fingerprint.hex)?.let(KeyInspector::primaryUserId),
                recipients = same.map { it.recipient }.toSet(),
                isLocal = fingerprint !in inStore,
            )
        }

    private fun PublicKeyring.fingerprints(): Set<Fingerprint> =
        rings.map { Fingerprint.of(it.publicKey.fingerprint) }.toSet()

    /**
     * Everyone in the `.gpg-id` files. When one of those, or any folder, can't be read, it is everyone that the entries
     * we know of are for, so that one bad folder doesn't hide that a key has expired.
     */
    private fun recipients(): List<String> = store.allRecipientSets()
        .ifError { listing.value.names.mapNotNull { name -> store.recipientsFor(name).valueOrNull() } }
        .flatten().distinct()

    private fun passCrypto(keyring: PublicKeyring, trusted: Set<Fingerprint>) =
        PassCrypto(keyring, trusted, session, clock)

    /**
     * Closes the repository. Stop what uses this first, such as a running sync: nothing may use it after that. Closing
     * it again does nothing.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) repository?.close()
    }

    companion object {
        private val NO_USER_ID = CommitIdentity("passkmp", "passkmp@localhost")

        /** How many folders in [AppPaths.setAside] may have the same time. */
        private const val MAX_SAME_NAMES = 1000

        /**
         * Opens the clone in [AppPaths.store]. Reading works even when it can't be opened as a repository, or its key
         * files can't be read. It is only an error when the directory can't be read.
         *
         * [knownHosts] is the one instance for [AppPaths.knownHosts] in the app. The card's SSH key is taken from
         * [settings] each time a sync connects, so it can be changed, and a sync without a valid one is `GitIoFailure`.
         * With a [network], a sync that [may ask][syncMayPrompt] asks for that too, if the server is at home.
         */
        suspend fun open(
            paths: AppPaths,
            settings: SettingsFile,
            card: CardAccess,
            knownHosts: KnownHosts,
            clock: Clock = Clock.System,
            network: LocalNetwork? = null,
        ): Outcome<StoreSession, StoreIoFailure> =
            // Not cancellable, or a repository could be left open without anyone having been given it.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    val store = PasswordStore(paths.store)
                    val credentials = CardCredentials(settings, card)
                    val access = GitAccess(credentials, knownHosts) { remote ->
                        network?.permit(remote, mayAsk = credentials.mayPrompt) ?: Unit.ok()
                    }
                    val opened = GitStoreRepository.open(
                        paths.store, committer(store, settings.current.value), access,
                    )
                    val session = StoreSession(
                        store, settings, card.session, credentials, LocalKeys(paths), opened, paths.setAside, clock,
                    )
                    session.list().ifError {
                        session.close()
                        return@withContext it.err()
                    }
                    // Without its key files, a store can still be read. The warnings say that the keys are missing.
                    val _ = session.loadKeys()
                    session.ok()
                }
            }

        /** Who makes the commits, see the class. */
        private fun committer(store: PasswordStore, settings: Settings): CommitIdentity {
            val keyring = PublicKeyring.load(store.publicKeyFiles().ifError { emptyList() })
            val onCard = settings.cardIdentity?.let(CardSshIdentity::parse)?.fingerprint
            return settings.trustedKeys.mapNotNull(keyring::resolve)
                .sortedByDescending { ring ->
                    KeyInspector.subkeys(ring, SubkeyUsage.AUTHENTICATION)
                        .any { Fingerprint.of(it.key.fingerprint) == onCard }
                }
                .firstNotNullOfOrNull { KeyInspector.primaryUserId(it)?.let(CommitIdentity::fromUserId) }
                ?: NO_USER_ID
        }
    }
}

/**
 * A key that there is for [recipients], but that the user hasn't trusted. [userId] is null when it has no valid one.
 * [isLocal] is whether the store doesn't have it, so that it is from [LocalKeys].
 */
data class UntrustedKey(
    val fingerprint: Fingerprint,
    val userId: String?,
    val recipients: Set<String>,
    val isLocal: Boolean,
)

/**
 * A key that was imported, which means that it is kept. [isUsed] is whether it is the one that there is now for the
 * recipient that it was imported for. [hasOther] is whether another key goes before it. When neither is so, there is no
 * key for the recipient after all. Nothing is known when [unread] says why the store couldn't be read afterwards.
 */
data class ImportedKey(val isUsed: Boolean, val hasOther: Boolean, val unread: StoreIoFailure?)

/**
 * A key that is trusted from now on. When [unread] says why the store couldn't be read afterwards, new passwords are
 * only encrypted to it once that works.
 */
data class TrustedKey(val unread: StoreIoFailure?)

/**
 * Logs in with the card's key that is in the settings at that moment. On a phone, the user is asked again after a wrong
 * PIN, as they would have to begin anew otherwise, and hold the card there again. On a computer, that ends the login.
 */
internal class CardCredentials(private val settings: SettingsFile, private val card: CardAccess) :
    GitCredentialProvider {
    /** See [StoreSession.syncMayPrompt]. */
    @Volatile
    var mayPrompt: Boolean = true

    /** What a signature runs in the context of, as git's own coroutine isn't that of the one who wants it. */
    @Volatile
    var begun: CoroutineContext = EmptyCoroutineContext

    override fun sshSigners(remote: RemoteUrl): Outcome<List<SshSigner>, GitIoFailure> {
        val line = settings.current.value.cardIdentity
            ?: return GitIoFailure("log in", "no card has been chosen in the settings").err()
        val identity = CardSshIdentity.parse(line)
            ?: return GitIoFailure("log in", "the card's SSH key in the settings is not valid").err()
        val signer = CardSshSigner(card.session, identity) { mayPrompt }
        return listOf(Signer(signer, begun, asksAgain = { card.hasTap && mayPrompt })).ok()
    }
}

/** Signs in [context]. While [asksAgain], a PIN that didn't do is asked for again, for as long as there may be one. */
private class Signer(
    private val signer: SshSigner,
    private val context: CoroutineContext,
    private val asksAgain: () -> Boolean,
) : SshSigner by signer {
    override suspend fun sign(data: ByteArray, algorithm: SshSignatureAlgorithm): Outcome<ByteArray, CardFailure> {
        var outcome = withContext(context) { signer.sign(data, algorithm) }
        while (true) {
            val error = (outcome as? Outcome.Err)?.error ?: return outcome
            val mayTryAnother = when (error) {
                is WrongPin -> error.retriesLeft > 0
                PinTooLong -> true
                PinBlocked, PinEntryCancelled, PinKdfUnsupported, is NoMatchingKey, is CardIoError -> false
            }
            if (!mayTryAnother || !asksAgain()) return outcome
            // The session has forgotten the PIN that was wrong, so it needs another from the user.
            val asking = PromptSource { request -> PinPrompt(request, error = error) }
            outcome = withContext(context + asking) { signer.sign(data, algorithm) }
        }
    }
}

private fun Settings.trusted(): Set<Fingerprint> = trustedKeys.map(::Fingerprint).toSet()

private fun <T : Any> Outcome<T, *>.valueOrNull(): T? = (this as? Outcome.Ok)?.value

private fun <E : Any> Outcome<*, E>.errorOrNull(): E? = (this as? Outcome.Err)?.error
