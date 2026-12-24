package no.rosbach.pass.app.browse

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.delayEvenAsleep
import no.rosbach.pass.app.quick.EntryTask
import no.rosbach.pass.app.quick.EntryTasks
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.quick.SearchAnswer
import no.rosbach.pass.app.quick.SearchRequest
import no.rosbach.pass.app.quick.answerLatest
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.search.SearchHit
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * The entries in the main window, and the one that is selected there. The functions return at once, and can be called
 * from any thread.
 *
 * Nothing is decrypted until [unlock], or [copy]. The decrypted entry belongs to this class, which clears it when
 * another entry is selected, on [hide], when something fails, when a sync has changed or deleted its file, and after 60
 * seconds, which also pass while the computer sleeps. What was going on for it is stopped then, and shows nothing
 * afterwards.
 *
 * Everything runs in [scope]. Cancel and join it before closing [store], which also clears the entry.
 *
 * ## String exposure
 *
 * The lines of an [Entry] after the password are `String`s, which clearing it doesn't wipe.
 */
class Browser(
    private val store: StoreSession,
    private val copier: EntryCopier,
    private val card: CardAccess,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
) {
    /** Guards everything below. */
    private val lock = Any()
    private val request = MutableStateFlow(SearchRequest("", store.listing.value.names, profile = null))
    private var answer: SearchAnswer? = null
    private var selected: EntryName? = null

    /** The decrypted entry of [selected], and what clears it in time. */
    private var entry: Entry? = null

    /** The [StoreSession.versionOf] the file that [entry] was decrypted from. */
    private var version: Any? = null
    private var clearing: Job? = null
    private val tasks: EntryTasks = EntryTasks(copier, card, scope, lock, onChange = ::update)

    private val mutableState = MutableStateFlow(currentState())
    val state: StateFlow<BrowserState> = mutableState.asStateFlow()

    // Never full, so that telling about a copy neither waits for a slow collector nor can be cancelled.
    private val mutableCopied = MutableSharedFlow<Copied>(extraBufferCapacity = Int.MAX_VALUE)

    /** Emits when something was copied. */
    val copied: SharedFlow<Copied> = mutableCopied.asSharedFlow()

    init {
        scope.launch {
            merge(card.prompt, copier.waitingFor, card.busySince, card.pinCached).collect { update() }
        }
        scope.launch {
            // Sorted by name, since the user looks for them by eye here.
            answerLatest(request, score = { 0.0 }) { newest ->
                synchronized(lock) {
                    if (newest.request === request.value) answer = newest
                    update()
                }
            }
        }
        scope.launch { store.listing.collect { follow(it.names) } }
        scope.launch { store.refreshes.collect { hideIfChanged() } }
    }

    /** Only while holding [lock]. */
    private fun currentState() =
        BrowserState(answer?.hits.orEmpty(), answer?.profile, selected, entry, tasks.phase)

    /** Everything that [state] is made of is read while holding [lock], so the last to write it has the newest. */
    private fun update() = synchronized(lock) {
        tasks.followCard()
        mutableState.value = currentState()
    }

    /** What a sync has deleted is no longer selected. */
    private fun follow(names: List<EntryName>): Unit = synchronized(lock) {
        val now = request.value
        if (names != now.names) request.value = SearchRequest(now.query, names, now.profile)
        val name = selected ?: return
        if (name !in names) change(selected = null)
    }

    /** Clears the decrypted entry if its file is another one by now, such as after a sync. */
    private suspend fun hideIfChanged() {
        val [name, shown, from] = synchronized(lock) {
            Triple(selected ?: return, entry ?: return, version)
        }
        val now = withContext(Dispatchers.IO) { store.versionOf(name) }
        synchronized(lock) {
            if (entry !== shown || now == from) return
            clear()
            update()
        }
    }

    /** Limits the hits to those that match [query]. The selected entry stays selected, whether or not it does. */
    fun search(query: String): Unit = synchronized(lock) {
        val now = request.value
        if (query != now.query) request.value = SearchRequest(query, now.names, now.profile)
    }

    /** Limits the hits to those in the profile [name]. Null shows those of all profiles. */
    fun showProfile(name: String?): Unit = synchronized(lock) {
        val now = request.value
        if (name != now.profile) request.value = SearchRequest(now.query, now.names, name)
    }

    /** Selects an entry, without decrypting it, or none. Does nothing when it is selected already. */
    fun select(name: EntryName?): Unit = synchronized(lock) {
        if (name != selected) change(selected = name)
    }

    /**
     * Decrypts the selected entry, and shows it. It waits for the card, and asks for the PIN, as a copy does: see
     * [EntryCopier.copy], and [EntryTasks] for the PIN. Does nothing while something else goes on.
     */
    fun unlock(): Unit = synchronized(lock) {
        val name = selected ?: return
        if (entry == null && canStart()) tasks.start(Unlock(name))
    }

    /**
     * Copies [field] of the selected entry. When that is unlocked, it needs no card, and is done on return. Does
     * nothing while something else goes on.
     */
    fun copy(field: EntryField): Unit = synchronized(lock) {
        val name = selected ?: return
        if (!canStart()) return
        val task = Copy(name, field)
        val opened = entry ?: return tasks.start(task)
        tasks.forgetFailure()
        task.copied = copier.copyFrom(opened, name, field).ifError { error ->
            clear()
            tasks.failed(task, error)
            return
        }
        task.onSuccess()
    }

    /**
     * Shows that [copy] failed after all, as another program took the clipboard before others could get the text. The
     * entry is locked then, as after any failed copy. While something else goes on, this does nothing.
     */
    fun notDelivered(copy: Copied): Unit = synchronized(lock) {
        if (!tasks.isIdle) return
        clear()
        tasks.failed(Copy(copy.entry, copy.field), ClipboardBusy)
    }

    private fun canStart() = tasks.isIdle && tasks.promptElsewhere() == null

    private inner class Unlock(override val entry: EntryName) : EntryTask {
        override suspend fun run() = copier.open(entry) { opened, version ->
            // It may have been stopped after the last look at that.
            synchronized(lock) { if (tasks.isRunning(this)) show(opened, version) else opened.clear() }
        }
    }

    private inner class Copy(override val entry: EntryName, val field: EntryField) : EntryTask {
        var copied: Copied? = null
        override suspend fun run() = copier.copy(entry, field).map { copied = it }
        override fun onSuccess() = check(mutableCopied.tryEmit(checkNotNull(copied)))
    }

    /** Only while holding [lock]. */
    private fun show(opened: Entry, version: Any?) {
        entry = opened
        this.version = version
        val clearing = scope.launch { clock.delayEvenAsleep(SHOWN_FOR) }
        this.clearing = clearing
        // Also when the scope is cancelled, even before that has begun.
        val _ = clearing.invokeOnCompletion {
            synchronized(lock) {
                if (entry !== opened) return@synchronized
                clear()
                update()
            }
        }
        update()
        // A sync may have changed it while it was being decrypted.
        val _ = scope.launch { hideIfChanged() }
    }

    /** Clears the decrypted entry. Call [update] afterwards. Only while holding [lock]. */
    private fun clear() {
        val cleared = entry ?: return
        entry = null
        clearing?.cancel()
        clearing = null
        // First, so that nobody finds a password there that is wiped.
        update()
        cleared.clear()
    }

    /** Only while holding [lock]. */
    private fun change(selected: EntryName?) {
        hide()
        this.selected = selected
        update()
    }

    /**
     * Clears the decrypted entry, and stops what goes on. For when the window is closed or minimised: what the user
     * can't see should neither ask for a PIN nor copy anything. The entry stays selected.
     */
    fun hide(): Unit = synchronized(lock) {
        clear()
        tasks.stop()
        tasks.forgetFailure()
    }

    /**
     * Stops what is going on and returns true, or returns false when there is nothing to stop. That is a PIN prompt,
     * whoever it is for, unlocking or copying, or an error that is showing. A decrypted entry stays.
     */
    fun back(): Boolean = synchronized(lock) { tasks.back(state.value.phase) }

    private companion object {
        val SHOWN_FOR = 60.seconds
    }
}

/**
 * [hits] are sorted by name, or best first when something is searched for, and [profile] is the one that they are
 * limited to, or null for all. [selected] needn't be among them. [entry] is there only while unlocked. In [phase],
 * [QuickPhase.Searching] is when nothing goes on.
 */
data class BrowserState(
    val hits: List<SearchHit>,
    val profile: String?,
    val selected: EntryName?,
    val entry: Entry?,
    val phase: QuickPhase,
)
