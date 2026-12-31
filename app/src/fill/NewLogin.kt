package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.card.CardUse
import no.rosbach.pass.app.edit.Draft
import no.rosbach.pass.app.edit.EditorPhase
import no.rosbach.pass.app.edit.EditorState
import no.rosbach.pass.app.edit.EntryEditor
import no.rosbach.pass.app.quick.EntryTask
import no.rosbach.pass.app.quick.EntryTasks
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.ExpiredRecipient
import no.rosbach.pass.core.OpenedEntry
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.EditorError
import no.rosbach.pass.core.generator.PasswordGenerator
import no.rosbach.pass.core.site.FillTarget
import kotlin.time.Instant

/** What a [NewLogin] shows, and in the end what came of it. */
sealed interface NewLoginState {
    /**
     * The user sees the draft. It is to be saved as a new entry, or as the password of the entry [updates]. [problem]
     * is why it isn't saved. While it [isBusy], it is being saved, or the entry decrypted for that.
     *
     * [old] is which password the form gets as the old one, when the user can choose, see [NewLogin.chooseOld].
     * Otherwise it is null, and the form gets the one that the entry has now. From [NewLogin.update] until that is
     * over, also while it asks a question, it is what that change uses, whatever is wiped meanwhile.
     */
    data class Open(
        val updates: EntryName?,
        val problem: SaveProblem?,
        val isBusy: Boolean,
        val old: OldPassword? = null,
    ) : NewLoginState

    /** It is saved in [entry]. The key is still there, and that is used to push it. */
    data class Sending(val entry: EntryName) : NewLoginState

    /** The end: it is saved. This has what a form gets. */
    class Saved(val filled: Filled) : NewLoginState

    /** The end: the user doesn't want it. */
    data object Discarded : NewLoginState
}

/** Which password a form gets as the old one, soon after another change there. */
enum class OldPassword {
    /** The one that the entry had before that change, see [JustReplaced]. It is right when the site refused that. */
    BEFORE,

    /** The one that the entry has now. It is right when the site took that change. */
    NOW,
}

/** Why a draft isn't saved. It is as it was. */
sealed interface SaveProblem {
    /** The user hasn't said yet whether to encrypt to [keys]. Answered by [NewLogin.confirmExpired]. */
    data class Expired(val keys: List<ExpiredRecipient>) : SaveProblem

    data class NotSaved(val error: EditorError) : SaveProblem

    /** The entry that was to be updated couldn't be decrypted. */
    data class NotOpened(val error: CopyError) : SaveProblem

    /**
     * The entry that was to be updated has the login [theirs], or none when that is null, and the password is for
     * [ours]. [NewLogin.updateAnyway] goes on, and [NewLogin.choose] with null makes a new entry of it instead.
     */
    data class OtherUser(val theirs: String?, val ours: String) : SaveProblem

    /** The entry that was to be updated may be another one, as for a fill. Answered by [NewLogin.confirmGuess]. */
    data class Unsure(val question: FillQuestion) : SaveProblem

    /** [OldPassword.BEFORE] was chosen, but that is wiped by now. The entry is as it was. */
    data object OldPasswordGone : SaveProblem
}

/**
 * A login for a site or an app that isn't in the store: with a password that was made here, or that the user typed in
 * that app. The draft is in [editor], which isn't the one of the main screen. It outlives the window, as the site may
 * have the password already, and stays until it is saved or this is [closed][close].
 *
 * **[save]** makes a new entry, which needs neither the PIN nor the card. **[update]** changes only the password of an
 * entry. That is decrypted first, so that it is the version that the user has now, and all else in it stays as it is.
 * So that needs both. When any of it fails, the draft is still here, and nothing has been replaced.
 *
 * The password of one user never gets into the entry of another by itself. When [knownUsername] tells whom it is for,
 * and the decrypted entry has another login or none, [SaveProblem.OtherUser] asks first. Without a login line, the user
 * in the name of the entry counts as its login. What was decrypted for a question is wiped with every way out of that,
 * also when the user goes to something else.
 *
 * An entry that is only a guess is never chosen beforehand. When the user chooses it, [SaveProblem.Unsure] asks as for
 * a fill, before anything is decrypted, filled in or remembered.
 *
 * **When a site refuses the new password,** it still wants the one that the update has just replaced. So that is kept
 * for the next change of the same entry there, see [JustReplaced] and [chooseOld].
 *
 * What is saved is remembered for [target], as the user saw that. It is pushed right away when the card is there, see
 * [Sending], and otherwise with the next use of it. A change that is recorded but isn't in the files yet is saved.
 *
 * Everything here can be called on any thread. What was saved goes on when this is closed.
 */
class NewLogin private constructor(
    private val filling: Filling,
    private val matcher: EntryMatcher,
    val target: FillTarget,
    suggested: SuggestedLogin,
    /** The entries that it may be an update of, best first. */
    val existing: List<EntryName>,
    /** Those of them that may be for something else. */
    private var guesses: Set<EntryName>,
    updates: EntryName?,
    /** Whether the form wants the password that is used until now too. */
    private val isChange: Boolean,
    /** Whether the user has typed the password in the other app. */
    val isTyped: Boolean,
    /** Whether that was to log in, see [TypedLogin.isLogin]. */
    private val isTypedToLogIn: Boolean,
    private val isUsernameTyped: Boolean,
    password: CharArray,
) : AutoCloseable {
    private val card = filling.card
    private val replaced = filling.kept.justReplaced
    private val scope =
        CoroutineScope(filling.scope.coroutineContext + SupervisorJob(filling.scope.coroutineContext.job))
    private val generator = PasswordGenerator()
    private fun editor() = EntryEditor(filling.store, filling.sync, filling.settings, filling.scope, generator)

    /** The draft of the new entry. For an [update], only its password counts. */
    val editor: EntryEditor = editor()

    /** Has the entry that is being updated, for as long as that takes. */
    private val updater = editor()

    /** Whether what is saved will be remembered. It isn't for an app that can't be told from others. */
    val isRemembered: Boolean = filling.associations.canRemember(target)

    /** What a form gets once it is saved. */
    private class Values(val username: String?, val password: CharArray, val oldPassword: CharArray?) {
        fun clear() {
            password.fill('\u0000')
            oldPassword?.fill('\u0000')
        }
    }

    /** Guards everything below. The editors have locks of their own, and never wait for this one. */
    private val lock = Any()
    private var updates: EntryName? = updates
    private var problem: SaveProblem? = null

    /** What the user wants as the old password when there is a choice, for the entry [updates]. */
    private var oldFrom = OldPassword.BEFORE

    /** What [old] was when the change that goes on, or asks a question, began. It only says which, and has none. */
    private var oldOfChange: OldPassword? = null

    /** What is being saved. */
    private var values: Values? = null

    /** What is to be decrypted once nothing else in the app asks the user for something. */
    private var waiting: Reading? = null
    private var saved: Filled? = null
    private var isClosed = false

    /** Whether the password may be somewhere else than here, so that it must not just go away. */
    private var isOut = isTyped

    /** A copy of the password that was made here last. */
    private var made = CharArray(0)
    private val tasks: EntryTasks = EntryTasks(filling.copier, card, scope, lock, onChange = ::refresh)
    private val sending: Sending = Sending(filling, scope, lock, onChange = ::refresh)

    private val mutableState = MutableStateFlow(currentState())
    val state: StateFlow<NewLoginState> = mutableState.asStateFlow()

    private val mutablePhase = MutableStateFlow(tasks.phase)

    /** What the user is asked for now, whoever in the app wants it. It covers what [state] says. */
    val phase: StateFlow<QuickPhase> = mutablePhase.asStateFlow()

    private val mutableIsCardNeeded = MutableStateFlow(false)

    /** Whether the card should stay at the phone, see [NewLoginState.Sending]. */
    val isCardNeeded: StateFlow<Boolean> = mutableIsCardNeeded.asStateFlow()

    private val mutableCopyError = MutableStateFlow<ClipboardBusy?>(null)

    /** Why the password couldn't be copied the last time, or null. */
    val copyError: StateFlow<ClipboardBusy?> = mutableCopyError.asStateFlow()

    private val mutableWindow = MutableStateFlow<Any?>(null)

    /** The window that shows this. Another one that takes its place ends it, or both could change the same draft. */
    val window: StateFlow<Any?> = mutableWindow.asStateFlow()

    /** See [no.rosbach.pass.app.card.CardAccess]. */
    val cardBusySince: StateFlow<Instant?> get() = card.busySince
    val cardUse: StateFlow<CardUse?> get() = card.use
    val settings: StateFlow<Settings> get() = filling.settings.current

    /** See [Settings.pinKeyboard]. When it can't be saved, it stays as it was. */
    fun choosePinKeyboard(isChosen: Boolean) {
        filling.scope.launch(Dispatchers.IO) { val _ = filling.settings.update { it.copy(pinKeyboard = isChosen) } }
    }

    /** The draft as it was at first. */
    private val begun: Draft

    init {
        check(editor.create(null, suggested.name, suggested.username, suggested.url, password))
        begun = checkNotNull(editor.state.value).draft
        rememberMade()
        // Undispatched, as what is saved before they listen is told to nobody.
        for (saving in listOf(editor, updater)) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { saving.saved.collect(::savedAs) }
        }
        scope.launch {
            merge(
                editor.state, updater.state, card.prompt, card.wanted, filling.copier.waitingFor, card.busySince,
                card.pinCached, replaced.changes,
            ).collect { refresh() }
        }
    }

    /** That [window] shows this from now on. */
    fun showIn(window: Any) {
        mutableWindow.value = window
    }

    /**
     * Whether the user should be asked before the draft goes away: they have seen, copied or typed the password, or
     * changed something else.
     */
    val mayBeInUse: Boolean
        get() = synchronized(lock) {
            val draft = editor.state.value ?: return@synchronized isOut
            isOut || draft.draft != begun || !isAsMade()
        }

    /**
     * Whom the password in [draft] is for, as the user has said, in the other app or here. Null when nobody has: a
     * name that was only suggested says nothing.
     */
    fun knownUsername(draft: EditorState): String? =
        draft.username.takeIf { isUsernameTyped || draft.draft.login != begun.login }

    /** Whether the password is the one that was made here, and not one that the user has typed over it. */
    private fun isAsMade(): Boolean {
        val password = editor.password()
        return password.contentEquals(made).also { password.fill('\u0000') }
    }

    fun showPassword(isShown: Boolean) {
        if (isShown) synchronized(lock) { isOut = true }
        editor.showPassword(isShown)
    }

    fun copyPassword() {
        val password = editor.password()
        try {
            if (password.isEmpty()) return
            val outcome = filling.copier.copyDraft(password)
            mutableCopyError.value = (outcome as? Outcome.Err)?.error
            if (outcome is Outcome.Ok) synchronized(lock) { isOut = true }
        } finally {
            password.fill('\u0000')
        }
    }

    /** Makes another password, like the last one that was generated anywhere. It is hidden if this one is. */
    fun generateAgain() {
        val isShown = editor.state.value?.isPasswordShown ?: return
        editor.generate(filling.settings.current.value.generator.toOptions())
        editor.showPassword(isShown)
        rememberMade()
    }

    private fun rememberMade() = synchronized(lock) {
        made.fill('\u0000')
        if (!isClosed) made = editor.password()
    }

    /** Whether to save it as the password of [entry], or as a new one when that is null. Saves nothing yet. */
    fun choose(entry: EntryName?): Unit = synchronized(lock) {
        if (isClosed || isBusy()) return
        turnTo(entry)
        forgetProblem()
        refresh()
    }

    /** Only while holding [lock]. */
    private fun turnTo(entry: EntryName?) {
        if (entry != updates) oldFrom = OldPassword.BEFORE
        updates = entry
    }

    /** Saves the draft as a new entry. Does nothing while something is being saved, or unless it can be. */
    fun save(): Unit = synchronized(lock) {
        val draft = editor.state.value ?: return
        if (isClosed || isBusy() || !draft.canSave) return
        turnTo(null)
        forgetProblem()
        oldOfChange = null
        hold(Values(draft.username, editor.password(), oldPassword = null))
        editor.save()
        refresh()
    }

    /**
     * Has the password of [entry] replaced by the one in the draft, for which it is decrypted. As [save] otherwise. One
     * that is only a guess is asked about first.
     */
    fun update(entry: EntryName): Unit = synchronized(lock) {
        if (isClosed || isBusy() || editor.state.value?.canUpdate != true) return
        turnTo(entry)
        forgetProblem()
        if (entry in guesses) {
            // The sheet always says when the page isn't encrypted.
            val question = FillQuestion(target, entry, FormKind.NEW_PASSWORD, isGuess = true, isInsecure = false)
            problem = SaveProblem.Unsure(question)
        } else {
            // Only looked at once, as its time may be over right after that.
            val from = oldFrom.takeIf { replaced.has(target, entry) }
            oldOfChange = from.takeIf { isChange }
            waiting = Reading(entry, isOldFromBefore = from == OldPassword.BEFORE)
        }
        refresh()
    }

    /** Answers [SaveProblem.Expired] with yes, for as long as the app runs, and saves. */
    fun confirmExpired(): Unit = synchronized(lock) {
        val question = currentProblem() as? SaveProblem.Expired ?: return
        if (isClosed || isBusy()) return
        if (updater.state.value == null) {
            editor.confirmExpired()
        } else {
            // The password may have been changed since.
            filling.store.confirmExpired(question.keys.map { it.keyId }.toSet())
            saveUpdate()
        }
        refresh()
    }

    /** Answers [SaveProblem.OtherUser] with yes, and saves the password as it is in the draft now. */
    fun updateAnyway(): Unit = synchronized(lock) {
        if (isClosed || isBusy() || problem !is SaveProblem.OtherUser) return
        if (editor.state.value?.canUpdate != true) return
        problem = null
        saveUpdate()
        refresh()
    }

    /** Which password the form gets as the old one, when [NewLoginState.Open.old] says that there is a choice. */
    fun chooseOld(from: OldPassword): Unit = synchronized(lock) {
        if (isClosed || isBusy()) return
        oldFrom = from
        // What a question has was opened for the other choice.
        forgetProblem()
        refresh()
    }

    /** Answers [SaveProblem.Unsure] with yes, and goes on with the update. */
    fun confirmGuess(): Unit = synchronized(lock) {
        val entry = (problem as? SaveProblem.Unsure)?.question?.entry ?: return
        guesses -= entry
        update(entry)
    }

    /** Goes back to the draft from a question or an error. */
    fun dismiss(): Unit = synchronized(lock) {
        if (isClosed || isBusy()) return
        forgetProblem()
        refresh()
    }

    /** Only while holding [lock], as all below that aren't public. */
    private fun forgetProblem() {
        problem = null
        editor.dismiss()
        updater.discard()
        tasks.forgetFailure()
        hold(null)
    }

    private fun currentProblem(): SaveProblem? = problem
        ?: updater.state.value?.phase?.problem()
        ?: editor.state.value?.phase?.problem()
        ?: tasks.failure?.takeIf { it.retry == null }?.let { SaveProblem.NotOpened(it.error) }

    private fun EditorPhase.problem(): SaveProblem? = when (this) {
        is EditorPhase.ConfirmExpired -> SaveProblem.Expired(keys)
        is EditorPhase.Failed -> SaveProblem.NotSaved(error)
        EditorPhase.Editing, EditorPhase.Saving -> null
    }

    private fun isBusy(): Boolean = waiting != null || !tasks.isIdle || saved != null ||
        editor.state.value?.phase == EditorPhase.Saving || updater.state.value?.phase == EditorPhase.Saving

    private fun hold(next: Values?) {
        values?.clear()
        values = next
    }

    /** With [isOldFromBefore], the form gets the old password from [JustReplaced]. */
    private inner class Reading(override val entry: EntryName, private val isOldFromBefore: Boolean) : EntryTask {
        override suspend fun run(): Outcome<*, CopyError> = filling.copier.open(entry) { opened ->
            synchronized(lock) {
                // It may have been stopped after the last look at that.
                if (tasks.isRunning(this)) replaceIn(opened, entry, isOldFromBefore) else opened.entry.clear()
            }
        }

        override fun onSuccess() = refresh()
    }

    /** Takes over [opened], and saves it unless that is for someone else. */
    private fun replaceIn(opened: OpenedEntry, entry: EntryName, isOldFromBefore: Boolean) {
        val before = if (isOldFromBefore) replaced.copy(target, entry) else null
        if (isOldFromBefore && isChange && before == null) {
            opened.entry.clear()
            problem = SaveProblem.OldPasswordGone
            return
        }
        val login = opened.entry.login?.trim()?.ifEmpty { null }
        val theirs = login ?: matcher.loginOf(entry)
        hold(Values(login, CharArray(0), before ?: opened.entry.password.copyOf()))
        updater.discard()
        check(updater.edit(opened, entry))
        val ours = editor.state.value?.let(::knownUsername)
        if (ours == null || ours.equals(theirs, ignoreCase = true)) saveUpdate()
        else problem = SaveProblem.OtherUser(theirs, ours)
    }

    /** Saves what [updater] has, with the password as it is in the draft now. */
    private fun saveUpdate() {
        val password = editor.password()
        val before = checkNotNull(values)
        // The array goes on in the next one.
        values = Values(before.username, password, before.oldPassword)
        before.password.fill('\u0000')
        updater.typePassword(password, checkNotNull(updater.state.value).passwordNumber)
        val state = checkNotNull(updater.state.value)
        // It has this password already.
        if (!state.isDirty) savedAs(checkNotNull(state.editing)) else updater.save()
    }

    /** That the store has it, in [entry]. */
    private fun savedAs(entry: EntryName) {
        synchronized(lock) {
            if (saved != null) return
            val values = values ?: return
            this.values = null
            if (isClosed) return values.clear()
            keepReplaced(entry, values)
            filling.filled(target, entry)
            saved = Filled(
                entry, values.username, values.password, isRemembered, isNew = true, oldPassword = values.oldPassword,
            )
            updater.discard()
            editor.discard()
            // It may have the old password.
            filling.justFilled.clear()
            // Before anyone hears that the card isn't in use any more.
            sending.begin()
            refresh()
        }
        // These outlive the window.
        filling.scope.launch(Dispatchers.IO) {
            filling.usage.record(entry)
            // When it can't be saved, the user is asked again, and the settings say why.
            val _ = filling.associations.remember(target, entry)
        }
    }

    /**
     * Keeps the old password that the form gets, in case the site refuses the new one. So after another change with the
     * one from before the first, it is still that. What was typed to log in replaces one that the site doesn't take.
     */
    private fun keepReplaced(entry: EntryName, values: Values) {
        val old = values.oldPassword ?: return
        if (isTypedToLogIn || old.contentEquals(values.password)) return
        replaced.keep(target, entry, old.copyOf())
        // It may have been forgotten since the card had it.
        if (!card.isPinCached()) filling.kept.clear()
    }

    /**
     * Everything that [state] is made of is read while holding [lock], so the last to write it has the newest. It also
     * goes on when what was waited for is over.
     */
    private fun refresh(): Unit = synchronized(lock) {
        if (isClosed) return
        val next = waiting
        if (next != null && tasks.isIdle && !tasks.isAskedElsewhere) {
            waiting = null
            // This comes back here.
            return tasks.start(next)
        }
        tasks.followCard()
        // That needs the user, and the card, which must not be held up by this.
        if (tasks.isAskedElsewhere) sending.drop()
        val failure = updater.state.value?.phase as? EditorPhase.Failed
        if (failure != null) {
            // The next try takes what is there then, and the old password has no place here until that.
            problem = SaveProblem.NotSaved(failure.error)
            updater.discard()
            hold(null)
        }
        mutablePhase.value = tasks.phase
        mutableIsCardNeeded.value = sending.state != null
        mutableState.value = currentState()
    }

    private fun currentState(): NewLoginState {
        val saved = saved
        return when {
            // While it goes on, there is nothing to answer yet.
            saved == null -> isBusy().let { NewLoginState.Open(updates, if (it) null else currentProblem(), it, old) }
            sending.state == Sending.State.LOOKING -> NewLoginState.Open(updates, problem = null, isBusy = true, old)
            sending.state == Sending.State.SHOWN -> NewLoginState.Sending(saved.entry)
            else -> NewLoginState.Saved(saved)
        }
    }

    /** What the change that goes on or asks a question uses, and otherwise what the next [update] would. */
    private val old: OldPassword?
        get() = if (isBusy() || currentProblem().isAskedInChange()) oldOfChange
        else updates?.let { entry -> oldFrom.takeIf { isChange && replaced.has(target, entry) } }

    /** Whether the change goes on from there with a yes. After any other problem, it begins anew. */
    private fun SaveProblem?.isAskedInChange(): Boolean = when (this) {
        is SaveProblem.Expired, is SaveProblem.OtherUser -> true
        is SaveProblem.NotSaved, is SaveProblem.NotOpened, is SaveProblem.Unsure, SaveProblem.OldPasswordGone, null ->
            false
    }

    /** Doesn't wait for the change to be sent any more, and returns whether it did. */
    @IgnorableReturnValue
    fun stopSending(): Boolean = synchronized(lock) { sending.stop() }

    /** Stops what the user is asked for, or goes back from a problem. Returns false when there is neither. */
    fun back(): Boolean = synchronized(lock) {
        if (sending.stop()) return true
        if (waiting != null) {
            waiting = null
            refresh()
            return true
        }
        if (tasks.back(phase.value)) return true
        // What is being saved may be saved already.
        if (isBusy()) return true
        if (currentProblem() == null) return false
        forgetProblem()
        refresh()
        true
    }

    /** Stops only what the user is asked for the PIN or the card for, or what uses that. */
    fun stopAsked() {
        if (stopSending()) return
        val phase = phase.value
        if (phase !is QuickPhase.Pin && phase !is QuickPhase.Tap) {
            // One that is shown may only be waiting behind something else.
            if (card.stopUse() || phase == QuickPhase.Searching || phase is QuickPhase.Failed) return
        }
        val _ = back()
    }

    /**
     * To be called when the user goes to something else, and this can't be seen any more. It asks for nothing then, and
     * the password is hidden. The draft stays, but not a question about an update, as that has the decrypted entry.
     * What only waits for the change to be sent is done.
     */
    fun leave(): Unit = synchronized(lock) {
        editor.hide()
        if (isClosed || sending.stop()) return
        waiting = null
        tasks.stop()
        // Otherwise it is being saved already.
        if (updater.state.value.let { it != null && it.phase != EditorPhase.Saving }) forgetProblem()
        refresh()
    }

    /**
     * Ends this, and wipes the draft, or what [NewLoginState.Saved] has. What is being saved is saved all the same, but
     * nobody is told.
     */
    override fun close() {
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            waiting = null
            tasks.stop()
            tasks.forgetFailure()
            // The form never gets the new one.
            updater.state.value?.takeIf { it.phase == EditorPhase.Saving }?.editing?.let { entry ->
                values?.let { keepReplaced(entry, it) }
            }
            editor.close()
            updater.close()
            values?.clear()
            saved?.clear()
            made.fill('\u0000')
            if (saved == null) mutableState.value = NewLoginState.Discarded
        }
        scope.cancel()
    }

    companion object {
        /**
         * For a form in an app that calls itself [appName]. With [isChange], it wants the password that is used until
         * now too. [typed] is what the user typed there, and belongs to this from here on. Without it, a password is
         * made as the last one was.
         *
         * An update is chosen beforehand for what was typed only when the name of an entry has that very user, and for
         * an [isChange] without that only when there is no other entry for the site. When there are several, it is the
         * one that [target] got last, or the only one that is remembered for it. A guess never is.
         *
         * Waits for the list of sites. When this is cancelled, [typed] is wiped.
         */
        suspend fun begin(
            filling: Filling,
            target: FillTarget,
            appName: String,
            isChange: Boolean,
            typed: TypedLogin?,
        ): NewLogin {
            var isTaken = false
            try {
                val matcher = filling.matcher()
                val matches = filling.matches(target)
                val username = typed?.username?.trim()?.ifEmpty { null }

                /** Whether the name of [match] says that it is the very login. */
                fun isVery(match: FillMatch) =
                    username != null && matcher.loginOf(match.entry).equals(username, ignoreCase = true)

                /** Whether it may be. A name doesn't always tell. */
                fun isSame(match: FillMatch) =
                    username == null || matcher.loginOf(match.entry) == null || isVery(match)
                val [guesses, certain] = matches.partition { it.why == FillMatch.Why.GUESS }
                val same = certain.filter(::isSame).sortedByDescending(::isVery)

                /** The one of these that the user most likely means, or null when nobody can tell. */
                fun List<FillMatch>.clearest(): FillMatch? {
                    val last = filling.lastFilled(target)
                    return find { it.entry == last } ?: filter { it.why == FillMatch.Why.REMEMBERED }.singleOrNull()
                }
                val updates = when {
                    typed != null -> certain.filter(::isVery).run { clearest() ?: singleOrNull() }
                    isChange -> certain.run { clearest() ?: singleOrNull()?.takeIf { guesses.isEmpty() } }
                    else -> null
                }
                val suggested = matcher.suggest(
                    target, appName, username, filling.store.listing.value.names,
                    filling.settings.current.value.activeProfile,
                )
                val password = typed?.password
                    ?: PasswordGenerator().generate(filling.settings.current.value.generator.toOptions())
                isTaken = true
                return NewLogin(
                    filling, matcher, target, suggested,
                    existing = (same + (matches - same.toSet())).map { it.entry },
                    guesses = guesses.map { it.entry }.toSet(),
                    updates = updates?.entry,
                    isChange,
                    isTyped = typed != null,
                    isTypedToLogIn = typed?.isLogin == true,
                    isUsernameTyped = username != null,
                    password,
                )
            } finally {
                if (!isTaken) typed?.clear()
            }
        }

        /** Whether an entry can get the password of this draft. */
        private val EditorState.canUpdate: Boolean get() = hasPassword && passwordProblem == null
    }
}

/** The user name in the draft, or null when it has none. */
private val EditorState.username: String? get() = draft.login.trim().ifEmpty { null }

/**
 * All drafts for sites and apps that are neither saved nor discarded, the latest last. They outlive their windows. What
 * is over goes away by itself, in [scope].
 */
class NewLogins(private val scope: CoroutineScope) {
    private val mutableAll = MutableStateFlow(emptyList<NewLogin>())
    val all: StateFlow<List<NewLogin>> = mutableAll.asStateFlow()

    /** The one to go back to, or null when there is none. */
    val latest: NewLogin? get() = open.lastOrNull()

    /**
     * The latest one that the user should be asked about before it goes away, see [NewLogin.mayBeInUse], or null. It
     * may be behind a newer one that nobody has seen. Whoever quits asks again until there is none.
     */
    val inUse: NewLogin? get() = open.lastOrNull { it.mayBeInUse }

    private val open: List<NewLogin> get() = all.value.filter { it.state.value.isOpen }

    fun add(login: NewLogin) {
        mutableAll.update { it + login }
        val watching = scope.launch { val _ = login.state.first { !it.isOpen } }
        val _ = watching.invokeOnCompletion { mutableAll.update { it - login } }
    }

    /** At the end of the app. */
    fun closeAll() {
        for (login in all.value) login.close()
    }

    private val NewLoginState.isOpen: Boolean
        get() = when (this) {
            is NewLoginState.Open -> true
            is NewLoginState.Sending, is NewLoginState.Saved, NewLoginState.Discarded -> false
        }
}
