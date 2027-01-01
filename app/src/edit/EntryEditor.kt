package no.rosbach.pass.app.edit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import no.rosbach.pass.app.GeneratorSettings
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.app.store.isRecorded
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.portabilityWarning
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.EntryVersion
import no.rosbach.pass.core.ExpiredRecipient
import no.rosbach.pass.core.OpenedEntry
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.EditorError
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.InvalidEntryName
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.fromInput
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.core.generator.PasswordGenerator
import no.rosbach.pass.core.ifError

/**
 * The one entry that the user is making or editing. The functions return at once, and can be called from any thread.
 *
 * The draft outlives the window, and stays until it is saved, discarded or the app ends. Then the password is wiped, as
 * it is when another one takes its place. It is only here, in arrays that nobody else has, and never in [state].
 *
 * An edit is made to the entry as it was opened, and only of what the user changed, so everything else keeps its bytes.
 * It is refused when the entry has changed since. A change that is recorded but isn't in the files yet counts as saved:
 * [StoreSync.changeNote] tells about it.
 *
 * Everything runs in [scope]. When that is cancelled, this closes itself.
 *
 * ## String exposure
 *
 * Everything but the password is a `String`, see [Draft] and [Entry].
 */
class EntryEditor(
    private val store: StoreSession,
    private val sync: StoreSync,
    private val settings: SettingsFile,
    private val scope: CoroutineScope,
    private val generator: PasswordGenerator,
) : AutoCloseable {
    /** What is being edited. Everything in it is guarded by [lock]. This owns [opened] and [password]. */
    private class Open(
        val number: Int,
        var editing: EntryName?,
        val opened: OpenedEntry?,
        val begun: Draft,
        var password: CharArray,
        var passwordNumber: Int,
    ) {
        var draft = begun
        var isPasswordShown = false
        var areOtherLinesShown = true
        var failedSaves = 0
        var phase: EditorPhase = EditorPhase.Editing

        /** How many saves were begun. */
        var saves = 0

        /** The version that a save may replace. */
        var replaces: EntryVersion? = opened?.version

        /** Compared with what was there, since a field that is filled with the password tells about that as well. */
        val isPasswordChanged: Boolean get() = !password.contentEquals(opened?.entry?.password ?: CharArray(0))

        /** What is saved as new isn't in the store any more. */
        val isDirty: Boolean
            get() = draft != begun || isPasswordChanged || opened != null && editing == null

        /** An old entry may be without a password, or have a strange one, as long as that isn't what is edited. */
        val passwordProblem: String? get() = if (isPasswordChanged) password.passwordProblem() else null
        val isPasswordMissing: Boolean get() = password.isEmpty() && (opened == null || isPasswordChanged)

        /** Those that have U+FFFD in the place of bytes that aren't text. */
        private val hasInexactLines = opened?.entry?.run { lines.indices.any { !isLineExact(it) } } == true

        /** Whether U+FFFD would be saved in the place of what it stands for. */
        val losesBytes: Boolean
            get() {
                val entry = opened?.entry ?: return false
                if (!hasInexactLines || draft == begun) return false
                val edited = draft.applyTo(entry, begun, newPassword = null).also { it.clear() }
                return (edited.replacedLines() - entry.replacedLines().toSet()).isNotEmpty()
            }

        /** The lines that really have U+FFFD in them. */
        private fun Entry.replacedLines(): List<String> =
            lines.filterIndexed { i, line -> '\uFFFD' in line && isLineExact(i) }

        fun toEntry(): Entry {
            val opened = opened ?: return draft.toNewEntry(password)
            return draft.applyTo(opened.entry, begun, password.takeIf { isPasswordChanged })
        }

        fun wipe() {
            password.fill('\u0000')
            opened?.entry?.clear()
        }
    }

    private val lock = Any()
    private var open: Open? = null
    private var isClosed = false

    /** Ends with this, so that [scope] doesn't keep an editor that is closed. */
    private var ending: Job? = null

    private var draftNumber = 0

    /** Goes on from one draft to the next, so that what was typed for the last one can't end up in this one. */
    private var passwordNumber = 0

    /** What to keep in the settings. Only the last one counts, whichever is written last. */
    private var lastOptions: GeneratorOptions? = null

    private val mutableState = MutableStateFlow<EditorState?>(null)

    /** Null when nothing is edited. */
    val state: StateFlow<EditorState?> = mutableState.asStateFlow()

    // Never full, so that telling about a save neither waits for a slow collector nor can be cancelled.
    private val mutableSaved = MutableSharedFlow<EntryName>(extraBufferCapacity = Int.MAX_VALUE)

    /** Emits the name of each entry that was saved, when [StoreSession.listing] has it, if the files do. */
    val saved: SharedFlow<EntryName> = mutableSaved.asSharedFlow()

    init {
        // Undispatched, so that this is also done when the scope has ended already.
        ending = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                close()
            }
        }
    }

    /** Only while holding [lock]. */
    private fun update() {
        mutableState.value = open?.let(::stateOf)
    }

    private fun stateOf(open: Open): EditorState {
        val name = if (open.editing == null) EntryName.fromInput(open.draft.name, emptyList()) else null
        val nameProblem = (name as? Outcome.Err<InvalidEntryName>)?.error?.message()
        val passwordProblem = open.passwordProblem
        return EditorState(
            draftNumber = open.number,
            editing = open.editing,
            draft = open.draft,
            isDirty = open.isDirty,
            isPasswordExact = open.opened?.entry?.isPasswordExact != false || open.isPasswordChanged,
            losesBytes = open.losesBytes,
            passwordNumber = open.passwordNumber,
            isPasswordShown = open.isPasswordShown,
            areOtherLinesShown = open.areOtherLinesShown,
            failedSaves = open.failedSaves,
            hasPassword = open.password.isNotEmpty(),
            nameProblem = nameProblem,
            nameWarning = (name as? Outcome.Ok)?.value?.portabilityWarning(),
            passwordProblem = passwordProblem,
            canSave = nameProblem == null && passwordProblem == null && !open.isPasswordMissing,
            phase = open.phase,
        )
    }

    /**
     * Begins a new entry, whose name starts as `<profile>/`. Returns false, and does nothing, while there is a changed
     * draft, and after [close].
     */
    fun create(profile: String?): Boolean = create(profile, name = "", login = "", url = "", password = null)

    /**
     * Begins a new entry [name] in [profile], with what is known about it. All of it is checked as what is typed, so it
     * can be from another app. A [password] counts as a change. It belongs to the editor from here on, whatever this
     * returns, and is wiped when the draft is gone. That is as for the other one.
     */
    fun create(profile: String?, name: String, login: String, url: String, password: CharArray?): Boolean =
        synchronized(lock) {
            if (!canBegin()) {
                password?.fill('\u0000')
                return false
            }
            val path = if (profile == null) name else "$profile/$name"
            val draft = Draft(path, "", "", "").changed { it.copy(login = login, url = url) }
            val number = ++passwordNumber
            begin(Open(++draftNumber, editing = null, opened = null, draft, password ?: CharArray(0), number))
            true
        }

    /**
     * Begins to edit [opened], which is the entry [name]. It belongs to the editor from here on, whatever this returns.
     * That is as for [create].
     */
    fun edit(opened: OpenedEntry, name: EntryName): Boolean = synchronized(lock) {
        if (!canBegin()) {
            opened.entry.clear()
            return false
        }
        val draft = Draft.of(name.path, opened.entry)
        begin(Open(++draftNumber, name, opened, draft, opened.entry.password.copyOf(), ++passwordNumber))
        true
    }

    private fun canBegin(): Boolean {
        val current = open ?: return !isClosed
        return !current.isDirty && current.phase != EditorPhase.Saving
    }

    private fun begin(next: Open) {
        open?.wipe()
        open = next
        update()
    }

    /** The draft, unless it is being saved, and nothing may change it. Only while holding [lock]. */
    private fun editable(): Open? = open?.takeIf { it.phase != EditorPhase.Saving }

    /**
     * Changes the draft. The name of an entry that exists stays as it is, and line breaks in the login and the URL
     * become spaces. Does nothing while saving.
     */
    fun change(change: (Draft) -> Draft): Unit = synchronized(lock) {
        val current = editable() ?: return
        val changed = current.draft.changed(change)
            .let { if (current.editing == null) it else it.copy(name = current.draft.name) }
        if (changed == current.draft) return
        current.draft = changed
        current.phase = EditorPhase.Editing
        update()
    }

    /** A copy, which the caller wipes. Empty when nothing is edited. */
    fun password(): CharArray = synchronized(lock) { open?.password?.copyOf() ?: CharArray(0) }

    /** Whether the password is to be seen. It is hidden at first, and a generated one is shown. */
    fun showPassword(isShown: Boolean): Unit = synchronized(lock) {
        val current = open ?: return
        current.isPasswordShown = isShown
        update()
    }

    /**
     * Hides the password and the other lines, which can hold recovery codes and the like. For when the user may be
     * leaving the computer. The draft stays.
     */
    fun hide(): Unit = synchronized(lock) {
        val current = open ?: return
        current.isPasswordShown = false
        current.areOtherLinesShown = false
        update()
    }

    /** Shows the other lines again after [hide]. */
    fun showOtherLines(): Unit = synchronized(lock) {
        val current = open ?: return
        current.areOtherLinesShown = true
        update()
    }

    /** Gets the copy that is being saved, for tests to see that it is wiped. */
    internal var onSave: (Entry) -> Unit = {}

    /** The array itself, for tests to see that it is wiped. */
    internal fun passwordInPlace(): CharArray? = synchronized(lock) { open?.password }

    /**
     * What was typed. Ignored when [number] isn't [EditorState.passwordNumber] any more, and while saving. Copies
     * [chars].
     */
    fun typePassword(chars: CharArray, number: Int): Unit = synchronized(lock) {
        val current = editable() ?: return
        if (number != current.passwordNumber || chars.contentEquals(current.password)) return
        replacePassword(current, chars.copyOf())
    }

    /** [new] belongs to the draft from here on. Only while holding [lock]. */
    private fun replacePassword(current: Open, new: CharArray) {
        val old = current.password
        current.password = new
        old.fill('\u0000')
        current.phase = EditorPhase.Editing
        update()
    }

    /**
     * Puts a new password in the draft, which is shown, and keeps the options in the settings. If those can't be
     * written, they are only forgotten. Does nothing while saving, or with options that have a problem.
     */
    fun generate(options: GeneratorOptions): Unit = synchronized(lock) {
        val current = editable() ?: return
        if (options.problem() != null) return
        current.passwordNumber = ++passwordNumber
        current.isPasswordShown = true
        replacePassword(current, generator.generate(options))
        lastOptions = options
        val _ = scope.launch(Dispatchers.IO) {
            val _ = settings.update { it.copy(generator = GeneratorSettings.of(lastOptions())) }
        }
    }

    private fun lastOptions(): GeneratorOptions = synchronized(lock) { checkNotNull(lastOptions) }

    /**
     * Saves the draft, and then syncs in the background if that needs no PIN. Does nothing while saving, or unless
     * [EditorState.canSave]. An entry that wasn't changed isn't saved again, and the editor just closes.
     */
    fun save(): Unit = synchronized(lock) {
        val current = editable() ?: return
        if (current.isDirty || current.editing == null) save(current) else end(current)
    }

    /**
     * Answers [EditorPhase.ConfirmExpired] with yes, for the keys in it and until the app ends, and saves. Otherwise it
     * does nothing, as do the two below.
     */
    fun confirmExpired(): Unit = synchronized(lock) {
        val current = open ?: return
        val question = current.phase as? EditorPhase.ConfirmExpired ?: return
        store.confirmExpired(question.keys.map { it.keyId }.toSet())
        save(current)
    }

    /** After [EntryChanged]: saves over the version that is there now, which stays in the git history. */
    fun replaceNewer(): Unit = synchronized(lock) {
        val current = open ?: return
        if (failure(current) is EntryChanged) save(current, replaceNewer = true)
    }

    /**
     * After [EntryNotFound]: saves it as a new entry, by the name that it had. If that fails, the name can be changed.
     */
    fun saveAsNew(): Unit = synchronized(lock) {
        val current = open ?: return
        if (failure(current) !is EntryNotFound) return
        current.editing = null
        current.phase = EditorPhase.Editing
        // The name may be one that can't be given to a new entry. Then this is as far as it gets.
        update()
        save(current)
    }

    private fun failure(current: Open): EditorError? = (current.phase as? EditorPhase.Failed)?.error

    /** Goes back to the draft from a question or an error. */
    fun dismiss(): Unit = synchronized(lock) {
        val current = editable() ?: return
        current.phase = EditorPhase.Editing
        update()
    }

    /** Ends and wipes the draft. Does nothing while saving, as it may be saved already. */
    fun discard(): Unit = synchronized(lock) { editable()?.let(::end) }

    /** Ends and wipes the draft, for good. What is being saved is saved all the same, if [scope] lets it. */
    override fun close(): Unit = synchronized(lock) {
        if (isClosed) return
        isClosed = true
        open?.let(::end)
        ending?.cancel()
    }

    /** Only while holding [lock]. */
    private fun end(current: Open) {
        open = null
        // First, so that nobody finds a password there that is wiped.
        update()
        current.wipe()
    }

    /** Only while holding [lock]. */
    private fun save(current: Open, replaceNewer: Boolean = false) {
        if (!stateOf(current).canSave) return
        val editing = current.editing
        val name = editing ?: EntryName.fromInput(current.draft.name, store.listing.value.names).ifError { return }
        // Its own copy, as the draft can be wiped while this is being saved.
        val entry = current.toEntry()
        onSave(entry)
        current.phase = EditorPhase.Saving
        val number = ++current.saves
        update()
        val job = scope.launch {
            val outcome = try {
                sync.change { passwords ->
                    if (editing == null) return@change passwords.create(name, entry, store.confirmedKeys)
                    if (replaceNewer) {
                        val newest = passwords.versionOf(name).ifError { return@change it.err() }
                        synchronized(lock) { current.replaces = newest }
                    }
                    val replaces = synchronized(lock) { checkNotNull(current.replaces) }
                    passwords.edit(name, entry, replaces, store.confirmedKeys)
                }
            } finally {
                // Not only at the end of the job, as the sync below can take long.
                entry.clear()
            }
            val error = (outcome as? Outcome.Err)?.error?.takeUnless { outcome.isRecorded() }
            val failed = error?.let { phaseAfter(it, name) }
            synchronized(lock) {
                if (open !== current) return@synchronized
                if (failed == null) return@synchronized end(current)
                current.phase = failed
                current.failedSaves++
                update()
            }
            if (failed != null) return@launch
            check(mutableSaved.tryEmit(name))
            sync.afterChange()
        }
        // However it ends, also when it never got to run.
        val _ = job.invokeOnCompletion {
            entry.clear()
            synchronized(lock) {
                // After a question, the next save may have begun before this one is over.
                if (open !== current || current.saves != number) return@synchronized
                if (current.phase != EditorPhase.Saving) return@synchronized
                // Something that nobody expected. The user can try again.
                current.phase = EditorPhase.Editing
                current.failedSaves++
                update()
            }
        }
    }

    /** Asks about all keys at once that have expired. */
    private suspend fun phaseAfter(error: EditorError, name: EntryName): EditorPhase =
        if (error is RecipientExpired) EditorPhase.ConfirmExpired(store.toConfirm(error, name))
        else EditorPhase.Failed(error)
}

/**
 * [draftNumber] goes up with each draft. [editing] is null for a new entry. [passwordNumber] goes up when the editor,
 * and not the user, sets the password, so it is time to get that from [EntryEditor.password]. Without
 * [isPasswordExact], the password has bytes that aren't text, and is kept as it is until another one is set.
 * [losesBytes] is whether another line that was changed had such bytes too, and still has U+FFFD for them, which would
 * be saved in their place. [areOtherLinesShown] is false after [EntryEditor.hide], until the user wants to see them.
 *
 * [nameProblem] and [passwordProblem] keep it from being saved, and [nameWarning] doesn't. [canSave] is whether there
 * is no problem, and the password isn't missing. That may only be missing in an entry that had none. [failedSaves] goes
 * up each time that a save ends with the draft still here, which [phase] doesn't tell when it ends as the last one did.
 */
data class EditorState(
    val draftNumber: Int,
    val editing: EntryName?,
    val draft: Draft,
    val isDirty: Boolean,
    val isPasswordExact: Boolean,
    val losesBytes: Boolean,
    val passwordNumber: Int,
    val isPasswordShown: Boolean,
    val areOtherLinesShown: Boolean,
    val failedSaves: Int,
    val hasPassword: Boolean,
    val nameProblem: String?,
    val nameWarning: String?,
    val passwordProblem: String?,
    val canSave: Boolean,
    val phase: EditorPhase,
) {
    /** Without what was typed, which the problems quote too. */
    override fun toString(): String = "EditorState"
}

sealed interface EditorPhase {
    data object Editing : EditorPhase

    data object Saving : EditorPhase

    /** Whether to encrypt to [keys] although they have expired. Answered by [EntryEditor.confirmExpired]. */
    data class ConfirmExpired(val keys: List<ExpiredRecipient>) : EditorPhase

    /** Nothing was changed. */
    data class Failed(val error: EditorError) : EditorPhase
}
