package no.rosbach.pass.app.browse

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.PhoneRules
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.CardUse
import no.rosbach.pass.app.conflict.ConflictResolver
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.edit.EntryEditor
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.fill.RememberedChoice
import no.rosbach.pass.app.health.StoreHealth
import no.rosbach.pass.app.store.ImportedKey
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.app.store.TrustedKey
import no.rosbach.pass.app.store.UntrustedKey
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.StoreListing
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.ImportKeyError
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.TrustKeyError
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UseCardError
import no.rosbach.pass.core.generator.PasswordGenerator
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.git.SetAside
import java.nio.file.Path
import kotlin.time.Instant

/**
 * What the main window works with while the app is ready. It outlives the window: a sync goes on when that is closed.
 *
 * Everything runs in [scope]. Cancel and join it before closing [store], see [StoreSync].
 */
class MainModel(
    private val store: StoreSession,
    private val sync: StoreSync,
    val browser: Browser,
    copier: EntryCopier,
    private val settingsFile: SettingsFile,
    private val card: CardAccess,
    val clipboard: SecretClipboard,
    private val scope: CoroutineScope,
    /** Which entries the user has chosen to fill in elsewhere, or null where nothing is filled in. */
    private val associations: Associations? = null,
) {
    val listing: StateFlow<StoreListing> get() = store.listing
    val profiles: StateFlow<List<String>> get() = store.profiles
    val keyWarnings: StateFlow<List<KeyWarning>> get() = store.keyWarnings

    /** See [StoreSession.untrustedKeys] and [StoreSession.brokenKeys]. */
    val untrustedKeys: StateFlow<List<UntrustedKey>> get() = store.untrustedKeys
    val brokenKeys: StateFlow<List<AppFileUnusable>> get() = store.brokenKeys
    val settings: StateFlow<Settings> get() = settingsFile.current
    val pinCached: StateFlow<Boolean> get() = card.pinCached

    /** See [CardAccess.busySince]. */
    val cardBusySince: StateFlow<Instant?> get() = card.busySince

    /** See [CardAccess.use] and [CardAccess.stopUse]. */
    val cardUse: StateFlow<CardUse?> get() = card.use

    /** What is remembered for filling, and what is wrong with the file. Null where nothing is filled in. */
    val fillChoices: StateFlow<List<RememberedChoice>>? get() = associations?.choices
    val fillProblem: StateFlow<AppFileUnusable?>? get() = associations?.problem

    /** Has [fillChoices] be what there is. */
    suspend fun lookAtFillChoices() = withContext(Dispatchers.IO) { associations?.look() ?: Unit }

    /** The user is asked again, or finds the entry by its name, from now on. */
    fun forgetFillChoice(choice: RememberedChoice) {
        scope.launch(Dispatchers.IO) { associations?.forget(choice) }
    }

    @IgnorableReturnValue
    fun stopCardUse(): Boolean = card.stopUse()

    /** How the sync is going, or null when [syncProblem] says why the store can't be synced. */
    val syncState: StateFlow<SyncState>? get() = store.sync?.state
    val syncProblem: OpenError? get() = store.syncProblem

    /** What the user started, while it goes on. Guarded by [starting], with [mutableIsSyncing]. */
    private var going: Deferred<Outcome<SyncResult, UseCardError>>? = null
    private val starting = Any()

    private val mutableIsSyncing = MutableStateFlow(false)

    /** Whether something that the user started here is going on, from before [syncState] says so. */
    val isSyncing: StateFlow<Boolean> = mutableIsSyncing.asStateFlow()

    private val mutableSyncError = MutableStateFlow<UseCardError?>(null)

    /** What kept the last thing that the user started here from getting as far as a sync, or null. */
    val syncError: StateFlow<UseCardError?> = mutableSyncError.asStateFlow()

    /** A new entry, or a change to one. The draft in it outlives the window too. */
    val editor: EntryEditor = EntryEditor(store, sync, settingsFile, scope, PasswordGenerator())

    /** The entries that were changed on two devices, until the user has chosen. */
    val conflicts: ConflictResolver = ConflictResolver(store, sync, copier, card, scope)

    /** Finds the entries that need attention, and repairs those that lack integrity protection. */
    val health: StoreHealth = StoreHealth(store, sync, copier, card, scope)

    /** Where [putFilesBack] makes a directory for what it moves. */
    val setAsideFolder: Path get() = store.setAside

    private val mutableSetAside = MutableStateFlow<List<Outcome<SetAside, GitIoFailure>>>(emptyList())

    /** What came of each [putFilesBack], newest first, until the user has read it, as it says where their files are. */
    val setAside: StateFlow<List<Outcome<SetAside, GitIoFailure>>> = mutableSetAside.asStateFlow()

    // Never full, as in the browser.
    private val mutableDraftCopied = MutableSharedFlow<Copied>(extraBufferCapacity = Int.MAX_VALUE)

    /** Emits when the password of the draft was copied. */
    val draftCopied: SharedFlow<Copied> = mutableDraftCopied.asSharedFlow()

    private val mutableDraftCopyError = MutableStateFlow<ClipboardBusy?>(null)

    /** Why the password of this draft couldn't be copied the last time, or null. */
    val draftCopyError: StateFlow<ClipboardBusy?> = mutableDraftCopyError.asStateFlow()

    /** The last copy from a draft, and the number of that. */
    @Volatile
    private var draftCopy: Pair<Copied, Int>? = null

    /** The number of the draft that [draftCopyError] is about. That and this are guarded by [draftErrors]. */
    private var draftWithError: Int? = null
    private val draftErrors = Any()

    /** Whether entries can be made, edited, renamed and deleted. When not, [syncProblem] says why. */
    val canChange: Boolean get() = store.sync != null

    /** See [StoreSync.changeNote]. */
    val changeNote: StateFlow<GitIoFailure?> get() = sync.changeNote

    init {
        scope.launch {
            // It is outdated when there is another sync, such as one in the background.
            syncState?.map { it.running }?.distinctUntilChanged()?.collect { if (it) mutableSyncError.value = null }
        }
        if (card.hasTap) {
            // The key is at the phone now, and may be gone when the next sync is due. With a reader, it stays there.
            val before = card.uses.value
            scope.launch { card.uses.collect { if (it != before) sync.inBackground() } }
        }
        scope.launch {
            editor.state.map { it?.draftNumber }.distinctUntilChanged().collect {
                synchronized(draftErrors) {
                    // This may come late, when a copy from the newest draft has failed already.
                    if (draftWithError != editor.state.value?.draftNumber) mutableDraftCopyError.value = null
                }
            }
        }
    }

    /** Copies the password of the draft, as a site may want it before it is saved. Without one, it does nothing. */
    fun copyDraftPassword() {
        val state = editor.state.value ?: return
        val password = editor.password()
        val number = try {
            if (password.isEmpty()) return
            clipboard.copy(password, secret = true).ifError { error ->
                draftCopyFailed(state.draftNumber, error)
                return
            }
        } finally {
            password.fill('\u0000')
        }
        synchronized(draftErrors) { mutableDraftCopyError.value = null }
        // Not the name of a new entry, as this ends up in a notification, and a draft is told to nobody.
        val copy = Copied(state.editing, EntryField.PASSWORD, number)
        draftCopy = copy to state.draftNumber
        check(mutableDraftCopied.tryEmit(copy))
    }

    /** As [Browser.notDelivered], for a copy from the entry or from the draft. */
    fun notDelivered(copy: Copied) {
        val [last, draft] = draftCopy ?: return browser.notDelivered(copy)
        if (copy == last) draftCopyFailed(draft, ClipboardBusy) else browser.notDelivered(copy)
    }

    private fun draftCopyFailed(draft: Int, error: ClipboardBusy) = synchronized(draftErrors) {
        draftWithError = draft
        mutableDraftCopyError.value = error
    }

    /** Whether a rename, a deletion or a repair goes on that the user has said yes to. */
    val isChanging: Boolean get() = !browser.confirmed.isEmpty || !health.confirmed.isEmpty

    /**
     * Waits for those that go on now, and returns whether all of them were made. When not, the main window says what is
     * wrong.
     */
    suspend fun awaitChanges(): Boolean {
        val isDone = browser.confirmed.await()
        return health.confirmed.await() && isDone
    }

    /**
     * These do as in [StoreSync], and nothing while another of them goes on. They return at once, with how the
     * one that goes on will go. That is cancelled when [scope] is.
     */
    @IgnorableReturnValue
    fun syncNow() = start { sync.now() }

    @IgnorableReturnValue
    fun trustHost(key: UnknownHostKey) = start { sync.trustHost(key) }

    @IgnorableReturnValue
    fun useConnectedCard() = start { sync.useConnectedCard() }

    /** Does [StoreSync.undoOutsideChanges], and then syncs. [setAside] says what was done, whatever the sync does. */
    @IgnorableReturnValue
    fun putFilesBack() = start {
        val outcome = sync.undoOutsideChanges()
        // An earlier one may be all that says where some files are. The same failure isn't told twice.
        mutableSetAside.update { listOf(outcome) + (it - outcome) }
        val _ = outcome.ifError { return@start it.err() }
        sync.now()
    }

    /** The user has read these of [setAside]. One that came since stays. */
    fun dismissSetAside(read: List<Outcome<SetAside, GitIoFailure>>) = mutableSetAside.update { it - read.toSet() }

    @IgnorableReturnValue
    private fun start(
        action: suspend () -> Outcome<SyncResult, UseCardError>,
    ): Deferred<Outcome<SyncResult, UseCardError>> {
        val result = CompletableDeferred<Outcome<SyncResult, UseCardError>>()
        synchronized(starting) {
            going?.let { return it }
            going = result
            mutableIsSyncing.value = true
        }
        mutableSyncError.value = null
        lateinit var job: Job
        // The card is only used to choose it, or to log in, so there is nothing yet that would be left half done.
        val begun = card.begin(stop = { job.cancel() })
        // Not `async`, which would keep an unexpected exception to itself.
        job = scope.launch(begun, CoroutineStart.LAZY) {
            val outcome = action()
            // What the sync itself failed with is in its state, and what putting the files back did in [setAside].
            val toldElsewhere: List<UseCardError?> =
                setAside.value.map { (it as? Outcome.Err)?.error } + syncState?.value?.lastError
            mutableSyncError.value = (outcome as? Outcome.Err)?.error
                ?.takeUnless { it == PinEntryCancelled || it in toldElsewhere }
            end()
            val _ = result.complete(outcome)
        }
        // Also when it was cancelled before it began.
        val _ = job.invokeOnCompletion {
            if (result.isCompleted) return@invokeOnCompletion
            end()
            result.cancel()
        }
        val _ = job.start()
        return result
    }

    private fun end() = synchronized(starting) {
        going = null
        mutableIsSyncing.value = false
    }

    /** Saves the settings as [SettingsFile.update] does. The key warnings follow them. */
    suspend fun save(change: (Settings) -> Settings): Outcome<Unit, AppFileUnusable> = scope.async {
        val before = settings.value.expiryWarningDays
        withContext(Dispatchers.IO) { settingsFile.update(change) }.ifError { return@async it.err() }
        if (settings.value.expiryWarningDays != before) {
            // When the store can't be read now, the warnings stay as they were.
            val _ = store.refresh()
        }
        Unit.ok()
    }.await()

    /** Keeps the key in [file] for [recipient], as [StoreSession.importKey] does. Trusting it is another question. */
    suspend fun importKey(file: Path, recipient: String): Outcome<ImportedKey, ImportKeyError> =
        scope.async { store.importKey(file, recipient) }.await()

    /** Trusts [key], which is as the user was shown it, as [StoreSession.trustKey] does. */
    suspend fun trustKey(key: UntrustedKey): Outcome<TrustedKey, TrustKeyError> =
        scope.async { store.trustKey(key) }.await()

    /**
     * Locks the entry that is shown, a version of one in conflict, and one that is being repaired. Hides the password
     * and the other lines of the draft, which stays.
     */
    fun hideSecrets() {
        browser.hide()
        conflicts.hide()
        health.hide()
        editor.hide()
    }

    /** See [PhoneRules]. Null on a computer. */
    val phone: PhoneRules? get() = card.phone

    /** Forgets the PIN, and locks the card in the background. */
    fun forgetPin() {
        card.clearPin()
    }
}
