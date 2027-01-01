package no.rosbach.pass.app.health

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.delayEvenAsleep
import no.rosbach.pass.app.quick.EntryTask
import no.rosbach.pass.app.quick.EntryTasks
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.ConfirmedChanges
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.app.store.isRecorded
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.EntryVersion
import no.rosbach.pass.core.ExpiredRecipient
import no.rosbach.pass.core.IntegrityScan
import no.rosbach.pass.core.OpenedEntry
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.EditEntryError
import no.rosbach.pass.core.errors.IntegrityCheckFailed
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Finds the entries that need attention, and repairs those without integrity protection. The functions return at once,
 * and can be called from any thread.
 *
 * Anyone who can write to the store may have changed an entry without protection, and encrypting it again would hide
 * that. So this is the only place that opens one, and each is only repaired after the user has seen it and said yes to
 * that one, with [confirm]. An entry whose integrity check fails is never repaired.
 *
 * The [scan] only reads files, and needs no card. What a repair decrypts belongs to this class, which clears it on
 * [skip], [hide] and [stop], once it is saved, and after 60 seconds, which also pass while the computer sleeps.
 *
 * Everything runs in [scope]. Cancel and join it before closing [store], which also clears what is shown.
 *
 * ## String exposure
 *
 * The lines of an [Entry] after the password are `String`s, which clearing it doesn't wipe.
 */
class StoreHealth(
    private val store: StoreSession,
    private val sync: StoreSync,
    private val copier: EntryCopier,
    private val card: CardAccess,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
) {
    /** Guards everything below. */
    private val lock = Any()
    private var scanning: Job? = null
    private var scan: IntegrityScan? = null
    private var scanError: StoreIoFailure? = null

    /** With the version whose integrity check failed. */
    private var damaged: Map<EntryName, EntryVersion> = emptyMap()
    private var failed: Map<EntryName, EditEntryError> = emptyMap()
    private var repair: Repair? = null

    /** What [repair] shows, until it is cleared or being saved, and what clears it in time. */
    private var opened: OpenedEntry? = null
    private var clearing: Job? = null

    /** Whether something was repaired that no sync was asked for yet. */
    private var hasSaved = false

    /** The repairs that go on. When one ends, [HealthState.failed] and [HealthState.repair] have what came of it. */
    internal val confirmed = ConfirmedChanges()
    private val tasks: EntryTasks = EntryTasks(copier, card, scope, lock, onChange = ::update)

    private val mutableState = MutableStateFlow(currentState())
    val state: StateFlow<HealthState> = mutableState.asStateFlow()

    init {
        scope.launch {
            merge(card.prompt, card.wanted, copier.waitingFor, card.busySince, card.pinCached).collect { update() }
        }
    }

    /** Only while holding [lock]. */
    private fun currentState() =
        HealthState(scanning != null, scan, scanError, damaged.keys.toList(), repair, failed, tasks.phase)

    private fun update() = synchronized(lock) {
        tasks.followCard()
        mutableState.value = currentState()
    }

    /** Looks at every entry in the store. Does nothing while that goes on already, or during a repair. */
    fun scan(): Unit = synchronized(lock) {
        if (scanning != null || repair != null) return
        val job = scope.launch(Dispatchers.IO, CoroutineStart.LAZY) {
            val outcome = store.passwords.scanIntegrity()
            // The scan can't tell, as that takes the card. But it stays so while the file is the same.
            val stillDamaged = synchronized(lock) { damaged }
                .filter { [name, version] -> store.passwords.versionOf(name) == version.ok() }
            val self = coroutineContext[Job]
            synchronized(lock) {
                if (scanning !== self) return@launch
                scan = (outcome as? Outcome.Ok)?.value
                    ?.let { it.copy(unprotected = it.unprotected.filter { name -> name !in stillDamaged }) }
                scanError = (outcome as? Outcome.Err)?.error
                damaged = stillDamaged
            }
        }
        scanning = job
        update()
        // However it ends.
        val _ = job.invokeOnCompletion {
            synchronized(lock) {
                if (scanning !== job) return@synchronized
                scanning = null
                update()
            }
        }
        val _ = job.start()
    }

    /**
     * Opens the first of [names], which [HealthState.scan] must have found to be without protection. The next is opened
     * once that is repaired or skipped. It waits for the card, and asks for the PIN, as unlocking an entry does. Does
     * nothing during a scan or another repair, or while something else asks for the PIN.
     */
    fun repair(names: List<EntryName>): Unit = synchronized(lock) {
        val unprotected = scan?.unprotected.orEmpty().toSet()
        val found = names.distinct().filter { it in unprotected }
        if (scanning != null || repair != null || found.isEmpty() || tasks.isAskedElsewhere) return
        open(Repair(found, 0, RepairPhase.Closed))
    }

    /** Opens the entry again that isn't shown any more, or couldn't be opened, unless its integrity check failed. */
    fun openAgain(): Unit = synchronized(lock) {
        val current = repair ?: return
        if (current.phase == RepairPhase.Closed && tasks.isIdle && current.name !in damaged) open(current)
    }

    /** Only while holding [lock]. */
    private fun open(next: Repair) {
        tasks.forgetFailure()
        repair = next
        update()
        // Otherwise the user opens it when the other PIN prompt is gone.
        if (!tasks.isAskedElsewhere) tasks.start(Opening(next.name))
    }

    private inner class Opening(override val entry: EntryName) : EntryTask {
        private var isProtected = false

        override suspend fun run(): Outcome<Unit, CopyError> {
            val version = withContext(Dispatchers.IO) { store.passwords.versionOf(entry) }
            val outcome = copier.open(entry, allowUnprotected = true) { opened ->
                synchronized(lock) {
                    // It may have been stopped after the last look at that.
                    if (tasks.isRunning(this) && opened.lacksProtection) return@open show(opened, RepairPhase::Shown)
                    isProtected = !opened.lacksProtection
                    opened.entry.clear()
                }
            }
            if ((outcome as? Outcome.Err)?.error == IntegrityCheckFailed) synchronized(lock) {
                if (!tasks.isRunning(this)) return@synchronized
                isProtected(entry)
                // If a sync has replaced it since, the next scan finds that this is another version.
                damaged += entry to version.ifError { return@synchronized }
            }
            return outcome
        }

        /** Someone else has repaired it since the scan. */
        override fun onSuccess() {
            if (!isProtected) return
            isProtected(entry)
            next()
        }
    }

    /** Shows [opened], which belongs to this class from here on, in the [phase] made from it. */
    private fun show(opened: OpenedEntry, phase: (Entry) -> RepairPhase) {
        this.opened = opened
        repair = repair?.copy(phase = phase(opened.entry))
        val clearing = scope.launch(start = CoroutineStart.UNDISPATCHED) { clock.delayEvenAsleep(SHOWN_FOR) }
        this.clearing = clearing
        // Also when the scope is cancelled, even before that has begun. But not when this is shown again by then, as for
        // a question, which has a time limit of its own.
        val _ = clearing.invokeOnCompletion { synchronized(lock) { if (this.clearing === clearing) clear() } }
        update()
    }

    /** Takes what is shown out of the state. The caller clears it. Only while holding [lock]. */
    private fun take(phase: RepairPhase): OpenedEntry? {
        val taken = opened ?: return null
        opened = null
        clearing?.cancel()
        clearing = null
        repair = repair?.copy(phase = phase)
        update()
        return taken
    }

    /** Clears what is shown. Only while holding [lock]. */
    private fun clear() {
        // Only then, so that nobody finds a password there that is wiped.
        take(RepairPhase.Closed)?.entry?.clear()
    }

    /** Encrypts the entry that is shown again, as it is. Does nothing unless one is. */
    fun confirm(): Unit = synchronized(lock) { if (repair?.phase is RepairPhase.Shown) save() }

    /** Answers [RepairPhase.ConfirmExpired] with yes, for the keys in it and until the app ends, and goes on. */
    fun confirmExpired(): Unit = synchronized(lock) {
        val question = repair?.phase as? RepairPhase.ConfirmExpired ?: return
        store.confirmExpired(question.keys.map { it.keyId }.toSet())
        save()
    }

    /** Only while holding [lock]. */
    private fun save() {
        val taken = take(RepairPhase.Saving) ?: return
        val saving = checkNotNull(repair)
        val result = confirmed.begin()
        var isKept = false
        val job = scope.launch {
            val outcome = sync.change { it.repair(saving.name, taken.entry, taken.version, store.confirmedKeys) }
            val error = (outcome as? Outcome.Err)?.error?.takeUnless { outcome.isRecorded() }
            val keys = if (error is RecipientExpired) store.toConfirm(error, saving.name) else null
            synchronized(lock) {
                val isShown = repair === saving
                when {
                    error == null -> {
                        hasSaved = true
                        failed -= saving.name
                        isProtected(saving.name)
                        // It was encrypted to those in .gpg-id.
                        scan = scan?.let { it.copy(otherRecipients = it.otherRecipients - saving.name) }
                        if (isShown) next()
                    }
                    keys != null && isShown -> {
                        isKept = true
                        show(taken) { RepairPhase.ConfirmExpired(it, keys) }
                    }
                    else -> {
                        failed += saving.name to error
                        if (isShown) repair = saving.copy(phase = RepairPhase.Closed)
                    }
                }
                syncSaved()
                update()
            }
            val _ = result.complete(error == null)
        }
        // However it ends, also when it never got to run.
        val _ = job.invokeOnCompletion {
            synchronized(lock) {
                if (!isKept) taken.entry.clear()
                if (repair !== saving) return@synchronized
                repair = saving.copy(phase = RepairPhase.Closed)
                update()
            }
            val _ = result.complete(false)
        }
    }

    /** Takes [name] off the list of those without protection. Only while holding [lock]. */
    private fun isProtected(name: EntryName) {
        scan = scan?.let { it.copy(unprotected = it.unprotected - name) }
    }

    /** Leaves the entry as it is, and opens the next. Does nothing while it is being saved. */
    fun skip(): Unit = synchronized(lock) {
        if (repair == null || repair?.phase == RepairPhase.Saving) return
        clear()
        tasks.stop()
        next()
    }

    /** Only while holding [lock]. */
    private fun next() {
        val current = repair ?: return
        if (current.index == current.names.lastIndex) return hide()
        open(current.copy(index = current.index + 1, phase = RepairPhase.Closed))
    }

    /**
     * Clears what is shown, and ends the repair. What the user has said yes to is saved all the same, and
     * [HealthState.failed] tells if that fails. A scan goes on.
     */
    fun hide(): Unit = synchronized(lock) {
        clear()
        repair = null
        tasks.stop()
        tasks.forgetFailure()
        syncSaved()
        update()
    }

    /** As [hide], and ends a scan too. What the last one found stays. */
    fun stop(): Unit = synchronized(lock) {
        val stopped = scanning
        scanning = null
        stopped?.cancel()
        hide()
    }

    /** Syncs once nothing goes on, as it could keep the card from the next entry. Only while holding [lock]. */
    private fun syncSaved() {
        if (!hasSaved || repair != null) return
        hasSaved = false
        val _ = scope.launch { sync.afterChange() }
    }

    /**
     * Goes back one step and returns true, or returns false when there is nothing to go back from. That stops a PIN
     * prompt, whoever it is for, or opening the entry, then leaves the question about expired keys, and then ends the
     * repair. While something is being saved, it does nothing, as that can't be stopped.
     */
    fun back(): Boolean = synchronized(lock) {
        if (tasks.back(state.value.phase)) return true
        when (val phase = repair?.phase ?: return false) {
            RepairPhase.Saving -> {}
            is RepairPhase.ConfirmExpired -> {
                repair = repair?.copy(phase = RepairPhase.Shown(phase.entry))
                update()
            }
            is RepairPhase.Shown, RepairPhase.Closed -> hide()
        }
        true
    }

    /**
     * Stops a PIN prompt, whoever it is for, what waits for a tap, or opening the entry, and returns whether there was
     * something. The repair goes on.
     */
    fun stopOpening(): Boolean = synchronized(lock) { tasks.back(state.value.phase) }

    /** The user has read [HealthState.failed]. */
    fun dismissFailures(): Unit = synchronized(lock) {
        failed = emptyMap()
        update()
    }

    private companion object {
        val SHOWN_FOR = 60.seconds
    }
}

/**
 * [scan] is what the last scan found, without what was repaired since, or null when there was none, or [scanError] says
 * why it found nothing. [damaged] are those that failed the integrity check when they were opened, while the app runs
 * and as long as their files are the same, which each scan looks at. [failed] are the entries that the user wanted
 * repaired and that weren't, until the user has read it. [phase] is for opening the entry of [repair]. It is
 * [QuickPhase.Searching] when nothing goes on, and may be a [QuickPhase.Pin] for something else in the app.
 */
data class HealthState(
    val isScanning: Boolean,
    val scan: IntegrityScan?,
    val scanError: StoreIoFailure?,
    val damaged: List<EntryName>,
    val repair: Repair?,
    val failed: Map<EntryName, EditEntryError>,
    val phase: QuickPhase,
)

/** The entry at [index] of [names] is being looked at. */
data class Repair(val names: List<EntryName>, val index: Int, val phase: RepairPhase) {
    val name: EntryName get() = names[index]
}

sealed interface RepairPhase {
    /** Nothing is shown. It may be being opened, see [HealthState.phase], or can be with [StoreHealth.openAgain]. */
    data object Closed : RepairPhase

    /** The user decides whether [entry] is as it should be. */
    data class Shown(val entry: Entry) : RepairPhase

    /** Whether to encrypt to [keys] although they have expired. Answered by [StoreHealth.confirmExpired]. */
    data class ConfirmExpired(val entry: Entry, val keys: List<ExpiredRecipient>) : RepairPhase

    data object Saving : RepairPhase
}
