package no.rosbach.pass.ui.main

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.BrowserState
import no.rosbach.pass.app.browse.ChangeState
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.edit.EditorPhase
import no.rosbach.pass.app.edit.EditorState
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.ui.components.AskedFor
import no.rosbach.pass.ui.components.isShortcut
import no.rosbach.pass.ui.edit.DraftFields
import no.rosbach.pass.ui.edit.EditActions
import java.nio.file.Path
import java.security.MessageDigest

/** What takes the place of the entry, when there is no form. */
internal enum class Panel { ENTRY, SETTINGS, CONFLICTS, HEALTH, LICENCES }

/**
 * What the main window shows, and what its keys and buttons do, without how it is laid out. [draftState],
 * [browserState] and [changing] follow the draft in the editor of [model] and its browser. [onStay] is called when the
 * user goes on with something else than quitting. To be made by [rememberMainState], and used on the UI thread.
 */
internal class MainState(
    val model: MainModel,
    val keys: KeyActions,
    private val place: MainPlace,
    draftState: State<EditorState?>,
    browserState: State<BrowserState>,
    changing: State<ChangeState?>,
    private val onStay: () -> Unit,
) {
    private val browser = model.browser
    private val editor = model.editor
    private val conflicts = model.conflicts
    private val health = model.health

    val panel: Panel get() = place.panel

    /** What is typed in the search field, which goes to the browser. */
    val query = TextFieldState()

    /** Follows the browser. */
    val entries: BrowserState by browserState
    private val change: ChangeState? by changing

    /**
     * Whether there is only room for one thing at a time: for the list, or for what is on the right otherwise. Then the
     * selected entry only shows once it is [opened][isEntryOpen], and [back] goes to the list from there.
     */
    var isNarrow: Boolean by mutableStateOf(false)

    /** Whether the user has chosen to see the selected entry, or the one that is being edited. */
    val isEntryOpen: Boolean get() = place.isEntryOpen && entries.selected != null

    /** Whether all about the sync shows in the place of the list. Only when it [isNarrow]. */
    val isSyncOpen: Boolean get() = place.isSyncOpen

    /** Whether the list shows, when it [isNarrow]. */
    val isListShown: Boolean get() = panel == Panel.ENTRY && draft == null && !isEntryOpen && !isSyncOpen

    /** Whether the user is asked if files should be put back. */
    var isPuttingBack: Boolean by mutableStateOf(false)
        private set

    val draft: EditorState? by draftState

    /** The form for the draft with that number. */
    private var form: Pair<Int, DraftFields>? = null

    /** The fields of the form for [draft], which are made with it. */
    val fields: DraftFields?
        get() {
            val begun = draft ?: return null
            form?.let { [number, fields] -> if (number == begun.draftNumber) return fields }
            return DraftFields(editor, begun).also { form = begun.draftNumber to it }
        }

    /** What to do once the draft is gone. While there is one, the user is asked about it, or it is being saved. */
    private var leaving: (() -> Unit)? by mutableStateOf(null)

    /** Whether the user is asked if the draft should be discarded, or will be. */
    val isLeavingForm: Boolean get() = leaving != null

    /** The [phase], whenever that or [panel] changes. */
    val phases: Flow<QuickPhase> =
        combine(snapshotFlow { panel }, browser.state, conflicts.state, health.state) { shown, entry, versions, repair ->
            when (shown) {
                Panel.CONFLICTS -> versions.phase
                Panel.HEALTH -> repair.phase
                Panel.ENTRY, Panel.SETTINGS, Panel.LICENCES -> entry.phase
            }
        }

    /** What goes on for the entry, for the versions of one, or for a repair, whichever is shown. */
    fun phase(): QuickPhase = when (panel) {
        Panel.CONFLICTS -> conflicts.state.value.phase
        Panel.HEALTH -> health.state.value.phase
        Panel.ENTRY, Panel.SETTINGS, Panel.LICENCES -> browser.state.value.phase
    }

    /**
     * Does [then], which puts something else in the place of the form. When that has changes, the user is asked first.
     * When it is being saved, that is waited for. Everything that takes the place of the form goes through here.
     */
    fun leaveForm(then: () -> Unit) {
        fields?.push()
        val state = editor.state.value
        if (state != null && (state.isDirty || state.phase == EditorPhase.Saving)) {
            leaving = then
            return
        }
        leaving = null
        editor.discard()
        then()
    }

    /** As the user does it. It takes the place of quitting, if that was asked about. */
    private fun goTo(then: () -> Unit) {
        onStay()
        leaveForm(then)
    }

    private fun show(panel: Panel, isEntryOpen: Boolean = false) {
        place.panel = panel
        place.isEntryOpen = isEntryOpen
        place.isSyncOpen = false
    }

    fun create() = goTo {
        show(Panel.ENTRY)
        // An entry that isn't shown shouldn't stay open.
        browser.hide()
        val _ = editor.create(browser.state.value.profile)
    }

    /** Edits the entry that is unlocked, if one is. */
    fun edit() = goTo {
        val [name, opened] = browser.takeForEditing() ?: return@goTo
        val _ = editor.edit(opened, name)
    }

    fun select(name: EntryName) {
        if (draft == null || draft?.editing != name) goTo {
            show(Panel.ENTRY, isEntryOpen = true)
            browser.select(name)
        }
    }

    /** Copies the password of [name] without opening it, from the list. */
    fun copyPassword(name: EntryName) {
        place.isEntryOpen = false
        browser.select(name)
        browser.copy(EntryField.PASSWORD)
    }

    fun openSync() {
        place.isSyncOpen = true
    }

    /** Opens the settings, or closes them. */
    fun toggleSettings() = goTo {
        browser.hide()
        show(if (panel == Panel.SETTINGS) Panel.ENTRY else Panel.SETTINGS)
    }

    fun showHealth() = goTo { show(Panel.HEALTH) }

    fun showLicences() = goTo { show(Panel.LICENCES) }

    fun showConflicts() = goTo {
        browser.hide()
        show(Panel.CONFLICTS)
    }

    /** Once they are settled, or the other device agrees by now, there is nothing to choose. */
    fun closeConflicts() {
        if (panel == Panel.CONFLICTS) show(Panel.ENTRY)
    }

    /** Asks whether to put files back, or ends that question. */
    val onPutBack: (isAsking: Boolean) -> Unit = { isPuttingBack = it }

    /** Does what waited for the draft to be gone. Returns whether there was something. */
    private fun goOn(): Boolean {
        val then = leaving ?: return false
        leaving = null
        then()
        return true
    }

    /** The draft is saved, as the entry [name]. */
    fun saved(name: EntryName) {
        // The files may not have it yet.
        if (goOn() || name !in model.listing.value.names) return
        browser.select(name)
        place.isEntryOpen = true
    }

    /** What was chosen during a save that failed isn't done, so that the user sees why it did, and loses nothing. */
    fun followSaves() {
        if (leaving != null && draft.let { it != null && it.failedSaves > 0 }) actions.keepEditing()
    }

    val actions = object : EditActions {
        override fun save() {
            fields?.push()
            val state = editor.state.value ?: return
            editor.save()
            // Without changes, it isn't saved again, and nothing tells that it is done.
            if (!state.isDirty && editor.state.value == null) goOn()
        }

        override fun cancel() = goTo {}

        override fun keepEditing() {
            leaving = null
            onStay()
        }

        override fun discard() {
            editor.discard()
            goOn()
        }
    }

    /** Whether [back] has something to go back from. */
    val canGoBack: Boolean
        get() = keys.asked != null || isPuttingBack || panel != Panel.ENTRY || entries.phase != QuickPhase.Searching ||
            draft != null || change != null || isNarrow && !isListShown

    /**
     * Stops what the user is asked for the PIN or the card for, or what uses that, and nothing else: whatever is shown
     * under the question stays. See [AskedFor].
     */
    fun stopAsked() {
        val phase = phase()
        if (phase !is QuickPhase.Pin && phase !is QuickPhase.Tap) {
            // One that is shown may only be waiting behind something else.
            if (model.stopCardUse() || phase.isResting) return
        }
        val _ = when (panel) {
            Panel.CONFLICTS -> conflicts.back()
            Panel.HEALTH -> health.stopOpening()
            Panel.ENTRY, Panel.SETTINGS, Panel.LICENCES -> browser.back()
        }
    }

    /** Goes back from what is going on, then from a question, the form and the others. False when there is nothing. */
    fun back(): Boolean {
        val editing = draft?.phase
        when {
            keys.asked != null && phase().isResting -> keys.cancel()
            isPuttingBack && phase().isResting -> isPuttingBack = false
            panel == Panel.CONFLICTS && conflicts.back() -> {}
            panel == Panel.HEALTH && health.back() -> {}
            browser.back() -> {}
            // It can't be stopped.
            editing == EditorPhase.Saving -> {}
            draft != null && leaving != null -> actions.keepEditing()
            editing != null && editing != EditorPhase.Editing -> editor.dismiss()
            draft != null -> actions.cancel()
            browser.changing.value != null -> browser.cancelChange()
            // There, one comes from the other.
            isNarrow && (panel == Panel.HEALTH || panel == Panel.LICENCES) -> show(Panel.SETTINGS)
            panel != Panel.ENTRY -> show(Panel.ENTRY)
            isNarrow && isSyncOpen -> place.isSyncOpen = false
            isNarrow && isEntryOpen -> {
                place.isEntryOpen = false
                browser.hide()
            }
            else -> return false
        }
        return true
    }

    fun onKey(event: KeyEvent): Boolean {
        // Not while a PIN is typed, or may be asked for.
        if (!phase().isResting) return false
        when {
            event.isShortcut(Key.N) -> if (model.canChange) create()
            event.isShortcut(Key.S) -> actions.save()
            else -> return false
        }
        return true
    }
}

/**
 * Where the user is, which comes back when Android has ended the process in the background. So nothing here may be a
 * secret, nor tell the name of an entry, as Android keeps it on the disk: [lastEntry] is only a hash of that.
 */
internal class MainPlace(
    panel: Panel = Panel.ENTRY,
    isEntryOpen: Boolean = false,
    isSyncOpen: Boolean = false,
    val lastEntry: String? = null,
) {
    var panel: Panel by mutableStateOf(panel)
    var isEntryOpen: Boolean by mutableStateOf(isEntryOpen)
    var isSyncOpen: Boolean by mutableStateOf(isSyncOpen)

    class PlaceSaver(private val browser: Browser) : Saver<MainPlace, ArrayList<String?>> {
        override fun SaverScope.save(value: MainPlace): ArrayList<String?> = arrayListOf(
            value.panel.name, value.isEntryOpen.toString(), value.isSyncOpen.toString(),
            browser.state.value.selected?.let(::hashOf),
        )

        override fun restore(value: ArrayList<String?>): MainPlace? {
            val [panel, isEntryOpen, isSyncOpen, lastEntry] = value.takeIf { it.size == 4 } ?: return null
            return MainPlace(
                Panel.entries.find { it.name == panel } ?: Panel.ENTRY, isEntryOpen.toBoolean(), isSyncOpen.toBoolean(),
                lastEntry,
            )
        }
    }
}

private fun hashOf(name: EntryName): String =
    MessageDigest.getInstance("SHA-256").digest(name.path.encodeToByteArray()).toHexString()

/** Whether nothing goes on, although the last thing may have failed. */
private val QuickPhase.isResting: Boolean get() = this == QuickPhase.Searching || this is QuickPhase.Failed

/** The state of the main window for [model], which follows that. For the others, see [MainScreen]. */
@Composable
internal fun rememberMainState(
    model: MainModel,
    isQuitWanted: Boolean,
    onStay: () -> Unit,
    chooseFile: (suspend () -> Path?)?,
    discardFile: (suspend (Path) -> Unit)?,
    onQuit: () -> Unit,
): MainState {
    val scope = rememberCoroutineScope()
    val currentOnStay by rememberUpdatedState(onStay)
    val currentChooseFile by rememberUpdatedState(chooseFile)
    val canChoose = chooseFile != null
    val draft = model.editor.state.collectAsState()
    val entries = model.browser.state.collectAsState()
    val changing = model.browser.changing.collectAsState()
    val place = rememberSaveable(model, saver = MainPlace.PlaceSaver(model.browser)) { MainPlace() }
    val state = remember(model, canChoose) {
        val keys = KeyActions(
            model, scope, if (canChoose) suspend { currentChooseFile?.invoke() } else null, discardFile,
        )
        MainState(model, keys, place, draft, entries, changing, onStay = { currentOnStay() })
    }
    LaunchedEffect(state) {
        // After the process has ended, nothing is selected. It is as it was otherwise.
        if (place.lastEntry == null || model.browser.state.value.selected != null) return@LaunchedEffect
        model.browser.select(model.listing.value.names.find { hashOf(it) == place.lastEntry })
    }
    LaunchedEffect(state) { snapshotFlow { state.query.text.toString() }.collect(model.browser::search) }
    val fields = state.fields
    if (fields != null) DisposableEffect(fields) { onDispose { fields.leave() } }
    LaunchedEffect(state.draft?.draftNumber, state.draft?.failedSaves) { state.followSaves() }
    LaunchedEffect(isQuitWanted) { if (isQuitWanted) state.leaveForm(onQuit) }
    LaunchedEffect(state) { model.editor.saved.collect(state::saved) }
    val hasConflicts = model.conflicts.state.collectAsState().value.conflicts.isNotEmpty()
    LaunchedEffect(hasConflicts) { if (!hasConflicts) state.closeConflicts() }
    return state
}
