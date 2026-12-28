package no.rosbach.pass.app.conflict

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.delayEvenAsleep
import no.rosbach.pass.app.quick.EntryTask
import no.rosbach.pass.app.quick.EntryTasks
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.IntegrityCheckFailed
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.NotIntegrityProtected
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinKdfUnsupported
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.StoreAccessError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.UnsupportedMessage
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * What the user chooses for the files that were changed both here and on another device. It follows the conflicts that
 * the last sync has found. The functions return at once, and can be called from any thread.
 *
 * A choice is for the versions that were there when it was made. When one of them is another by now, that choice is
 * gone, [ConflictState.changed] has the conflict, and the other choices stay. Nothing is ever chosen for the user.
 *
 * A version is only decrypted by [show]. It belongs to this class, which clears it when another is shown, on [hide],
 * when its conflict changes, and after 60 seconds, which also pass while the computer sleeps. It is only shown if it is
 * protected against tampering, as any entry, but it can be chosen all the same.
 *
 * Everything runs in [scope]. Cancel and join it before closing [store], which also clears what is shown.
 *
 * ## String exposure
 *
 * The lines of an [Entry] after the password are `String`s, which clearing it doesn't wipe.
 */
class ConflictResolver(
    private val store: StoreSession,
    private val sync: StoreSync,
    private val copier: EntryCopier,
    private val card: CardAccess,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
) {
    /** Guards everything below. */
    private val lock = Any()
    private var conflicts: List<Conflict> = emptyList()
    private val choices = mutableMapOf<Conflict, ConflictSide>()
    private var changed: Set<Conflict> = emptySet()
    private var texts: Map<ConflictedFile, ConflictTexts> = emptyMap()
    private var shown: ShownVersion? = null
    private var clearing: Job? = null
    private var isResolving = false

    /** What was started by [show] last and goes on, or has failed. */
    private var running: Showing? = null
    private val tasks: EntryTasks = EntryTasks(copier, card, scope, lock, onChange = ::update)

    private val mutableState = MutableStateFlow(currentState())
    val state: StateFlow<ConflictState> = mutableState.asStateFlow()

    init {
        follow()
        scope.launch {
            merge(card.prompt, card.wanted, copier.waitingFor, card.busySince, card.pinCached).collect { update() }
        }
        val found = store.sync?.state?.map { it.conflicts }?.distinctUntilChanged()
        if (found != null) scope.launch { found.collect { follow() } }
    }

    /** Only while holding [lock]. */
    private fun currentState() =
        ConflictState(
            conflicts, choices.toMap(), changed, texts, shown,
            working = running?.let { find(it.conflict) }, isResolving = isResolving, phase = tasks.phase,
        )

    private fun update() = synchronized(lock) {
        tasks.followCard()
        mutableState.value = currentState()
    }

    /** Takes over what is in conflict now, and keeps what still fits. */
    private fun follow(): Unit = synchronized(lock) {
        val old = conflicts
        val now = Conflict.of(store.sync?.state?.value?.conflicts.orEmpty())
        if (now == old) return
        // When a version was changed doesn't matter, only which one it is.
        val same = now.associateWith { new -> old.find { it.versions == new.versions } }
        val seen = old.filter { it in choices || it in changed || it == shown?.conflict }
        changed = now.filterTo(HashSet()) { new -> same[new]?.let { it in changed } ?: seen.any { it.overlaps(new) } }
        val kept = now.mapNotNull { new -> choices[same[new]]?.let { new to it } }
        conflicts = now
        choices.clear()
        choices += kept
        texts = texts.filterKeys { file -> now.any { file in it.files } }

        shown?.let { version ->
            val current = find(version.conflict)
            if (current == null) clear() else shown = version.copy(conflict = current)
        }
        if (running?.let { find(it.conflict) == null } == true) hide()
        update()
        val unread = now.flatMap { it.files }.filter { !it.isEncrypted && it !in texts }
        if (unread.isNotEmpty()) scope.launch { readTexts(unread) }
    }

    private suspend fun readTexts(files: List<ConflictedFile>) {
        for (file in files) {
            val [local, remote] = withContext(Dispatchers.IO) { ConflictSide.entries.map { textOf(file, it) } }
            synchronized(lock) {
                if (conflicts.any { file in it.files }) texts += file to ConflictTexts(local, remote)
                update()
            }
        }
    }

    private fun textOf(file: ConflictedFile, side: ConflictSide): Outcome<ConflictText?, StoreIoFailure> =
        store.conflictVersion(file, side).map { content ->
            content?.bytes?.let { bytes ->
                val shown = minOf(bytes.size, if (file.isGpgId) MAX_GPG_ID else MAX_TEXT)
                ConflictText(bytes.decodeToString(endIndex = shown), notShown = bytes.size - shown)
            }
        }

    /** Keeps the version of [side]. Does nothing when [conflict] is another by now, or while choices are applied. */
    fun choose(conflict: Conflict, side: ConflictSide): Unit = synchronized(lock) {
        val current = find(conflict) ?: return
        if (isResolving) return
        choices[current] = side
        changed -= current
        update()
    }

    private fun find(conflict: Conflict): Conflict? = conflicts.find { it.versions == conflict.versions }

    /**
     * Decrypts the entries that [side] has in [conflict], and shows them in place of what was shown. It waits for the
     * card, and asks for the PIN, as unlocking an entry does. While something else asks for the PIN or the
     * card, it does nothing.
     */
    fun show(conflict: Conflict, side: ConflictSide): Unit = synchronized(lock) {
        val current = find(conflict) ?: return
        if (tasks.isAskedElsewhere || current.encryptedIn(side).isEmpty()) return
        hide()
        val task = Showing(current, side)
        running = task
        tasks.start(task)
    }

    private inner class Showing(val conflict: Conflict, val side: ConflictSide) : EntryTask {
        private val files = conflict.encryptedIn(side)
        override val entry: EntryName? get() = files.first().entry

        override suspend fun run(): Outcome<Unit, CopyError> {
            val opened = mutableListOf<OpenedVersion>()
            val failed = mutableListOf<FailedVersion>()
            var isShown = false
            try {
                for (file in files) {
                    copier.openConflict(file, side) { opened += OpenedVersion(file, it) }.ifError { error ->
                        // With one file, it is clear which one that is about.
                        if (conflict.files.size == 1 || !error.isAboutEntry()) return error.err()
                        failed += FailedVersion(file, error)
                    }
                }
                synchronized(lock) {
                    // It may have been stopped after the last look at that.
                    if (tasks.isRunning(this)) {
                        display(ShownVersion(conflict, side, opened, failed))
                        isShown = true
                    }
                }
                return Unit.ok()
            } finally {
                if (!isShown) opened.forEach { it.entry.clear() }
            }
        }
    }

    /** Only while holding [lock]. */
    private fun display(version: ShownVersion) {
        // It may be newer than the task, but for the same versions, or that would have been stopped.
        shown = version.copy(conflict = find(version.conflict) ?: version.conflict)
        running = null
        val clearing = scope.launch(start = CoroutineStart.UNDISPATCHED) { clock.delayEvenAsleep(SHOWN_FOR) }
        this.clearing = clearing
        // Also when the scope is cancelled, even before that has begun.
        val _ = clearing.invokeOnCompletion {
            synchronized(lock) {
                if (this.clearing !== clearing) return@synchronized
                clear()
                update()
            }
        }
        update()
    }

    /** Clears what is shown. Only while holding [lock]. */
    private fun clear() {
        val cleared = shown ?: return
        shown = null
        val timer = clearing
        clearing = null
        timer?.cancel()
        // First, so that nobody finds a password there that is wiped.
        update()
        cleared.opened.forEach { it.entry.clear() }
    }

    /** Clears what is shown, and stops what goes on for it. The choices stay. */
    fun hide(): Unit = synchronized(lock) {
        running = null
        clear()
        tasks.stop()
        tasks.forgetFailure()
    }

    /**
     * Stops what is going on and returns true, or returns false when there is nothing to stop. That is a PIN prompt,
     * whoever it is for, decrypting, or an error that is showing. What is shown stays.
     */
    fun back(): Boolean = synchronized(lock) { tasks.back(state.value.phase) }

    /**
     * Applies the choices with a sync, when each conflict has one. The other versions stay in the history. When it
     * fails, that is in the state of the sync. When there are other conflicts by then, nothing was applied, and they
     * are in [state], with the choices that still fit.
     */
    fun resolve(): Unit = synchronized(lock) {
        if (isResolving || conflicts.isEmpty() || conflicts.any { it !in choices }) return
        val chosen = conflicts.flatMap { conflict -> conflict.files.map { it to choices.getValue(conflict) } }.toMap()
        isResolving = true
        hide()
        update()
        lateinit var job: Job
        val begun = card.begin(stop = { job.cancel() })
        job = scope.launch(begun, CoroutineStart.LAZY) { val _ = sync.resolve(chosen) }
        // Also when it was cancelled, or failed in a way that nobody expected.
        val _ = job.invokeOnCompletion {
            synchronized(lock) {
                isResolving = false
                follow()
                update()
            }
        }
        val _ = job.start()
    }

    private companion object {
        val SHOWN_FOR = 60.seconds

        /** More is no use for comparing two of them by eye. */
        const val MAX_TEXT = 8 * 1024

        /** Over a thousand keys. Everyone in it can read the passwords, so it is only cut to keep the app usable. */
        const val MAX_GPG_ID = 64 * 1024
    }
}

/**
 * Files that must be decided together: usually one. When one side has a file where the other has a directory of the same
 * name, it is that file, which comes first, and all that is in the directory.
 */
data class Conflict(val files: List<ConflictedFile>) {
    /** Which versions the files are, without when they were changed. */
    internal val versions: Set<Triple<String, String?, String?>> =
        files.mapTo(HashSet()) { Triple(it.path, it.local.id, it.remote.id) }

    /** Whether that side has none of the files. */
    fun isDeleted(side: ConflictSide): Boolean = files.all { it.version(side).deleted }

    /** What these were renamed to on [side], as far as known. Empty when it still has any of them. */
    fun renamedTo(side: ConflictSide): List<String> =
        if (isDeleted(side)) files.mapNotNull { it.version(side).renamedTo } else emptyList()

    fun changedAt(side: ConflictSide): Instant = files.maxOf { it.version(side).changedAt }

    /** The encrypted ones that [side] has. */
    fun encryptedIn(side: ConflictSide): List<ConflictedFile> =
        files.filter { it.isEncrypted && !it.version(side).deleted }

    /** Whether both have a file in common, or one has a file where the other has a directory. */
    internal fun overlaps(other: Conflict): Boolean =
        files.any { mine -> other.files.any { mine.path == it.path || mine.isIn(it) || it.isIn(mine) } }

    internal companion object {
        /** [files], with those together that are in a directory that another one has the name of. In the same order. */
        fun of(files: List<ConflictedFile>): List<Conflict> =
            files.groupBy { file -> files.filter { file.isIn(it) }.minByOrNull { it.path.length } ?: file }
                .map { [top, all] -> Conflict(listOf(top) + (all - top)) }

        private fun ConflictedFile.isIn(directory: ConflictedFile) = path.startsWith("${directory.path}/")
    }
}

fun ConflictedFile.version(side: ConflictSide): ConflictVersion = when (side) {
    ConflictSide.LOCAL -> local
    ConflictSide.REMOTE -> remote
}

/** Whether it is an entry, also one with a name that the app can't have. Any other file is plain text. */
val ConflictedFile.isEncrypted: Boolean get() = path.endsWith(".gpg")

/** Whether it says who can read the entries in its folder. */
val ConflictedFile.isGpgId: Boolean get() = path == ".gpg-id" || path.endsWith("/.gpg-id")

/** Whether other entries may be decrypted all the same. If not, it is about the card or the PIN. */
private fun CopyError.isAboutEntry(): Boolean = when (this) {
    is StoreAccessError,
    IntegrityCheckFailed,
    NotIntegrityProtected,
    is UnsupportedMessage,
    is MalformedMessage,
    is NoMatchingKey,
    -> true
    is CardIoError,
    is WrongPin,
    PinBlocked,
    PinTooLong,
    PinKdfUnsupported,
    PinEntryCancelled,
    is FieldMissing,
    ClipboardBusy,
    -> false
}

/** What each side has in a file that isn't encrypted, or null when it was deleted there. */
data class ConflictTexts(
    val local: Outcome<ConflictText?, StoreIoFailure>,
    val remote: Outcome<ConflictText?, StoreIoFailure>,
)

/** The start of a file: all of it, unless there are bytes that are [notShown]. */
data class ConflictText(val text: String, val notShown: Int)

/**
 * What [side] has in [conflict], decrypted: usually one entry. Of several, those that couldn't be are in [failed], and
 * the others are shown all the same.
 */
data class ShownVersion(
    val conflict: Conflict,
    val side: ConflictSide,
    val opened: List<OpenedVersion>,
    val failed: List<FailedVersion>,
)

data class OpenedVersion(val file: ConflictedFile, val entry: Entry)

data class FailedVersion(val file: ConflictedFile, val error: CopyError)

/**
 * [conflicts] are as of the last sync. [choices] has those that the user has chosen for. [changed] are those that became
 * something else after the user chose or looked, and hasn't chosen for again. [texts] has the files that aren't
 * encrypted, once they are read. While [isResolving], the choices are being applied. [phase] is for [working], one of
 * whose versions is being decrypted, or couldn't be. It is [QuickPhase.Searching] when nothing goes on, and may be a
 * [QuickPhase.Pin] for something else in the app.
 */
data class ConflictState(
    val conflicts: List<Conflict>,
    val choices: Map<Conflict, ConflictSide>,
    val changed: Set<Conflict>,
    val texts: Map<ConflictedFile, ConflictTexts>,
    val shown: ShownVersion?,
    val working: Conflict?,
    val isResolving: Boolean,
    val phase: QuickPhase,
) {
    val canResolve: Boolean get() = !isResolving && conflicts.isNotEmpty() && conflicts.all { it in choices }
}
