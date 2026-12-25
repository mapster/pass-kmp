package no.rosbach.pass

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowExceptionHandler
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.Hotkey
import no.rosbach.pass.app.HotkeyAnswer
import no.rosbach.pass.app.HotkeyStatus
import no.rosbach.pass.app.PassApp
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.hotkey
import no.rosbach.pass.app.quick.QuickCopy
import no.rosbach.pass.app.quick.QuickSearch
import no.rosbach.pass.app.text.message
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.hotkey.GlobalHotkey
import no.rosbach.pass.ipc.Command
import no.rosbach.pass.ipc.CommandServer
import no.rosbach.pass.tray.AppTray
import no.rosbach.pass.tray.Notices
import no.rosbach.pass.tray.TrayAction
import no.rosbach.pass.tray.copiedNotice
import no.rosbach.pass.tray.notSynced
import no.rosbach.pass.tray.trayStatus
import no.rosbach.pass.ui.AppScreen
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.StartAtLogin
import no.rosbach.pass.ui.components.isShortcut
import org.slf4j.LoggerFactory
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.io.IOException
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.math.ceil
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * The app while it runs, with or without a window: the store and the card in [app], the models of both windows, and the
 * socket that other processes send a [Command] to. The windows are in [DesktopWindows].
 *
 * It must be the only one for [paths] and [socket], see `SingleInstance`. When it can't listen on [socket], it runs
 * without, and only the log says so. With [copiesNeedFocus], as under Sway, see [HandOver]. [onQuit] is called on the
 * UI thread when the user quits. The windows are gone soon after, and then someone must call [close].
 *
 * [createTray] makes the tray, which gives what the user chooses there to the function that it gets, on any thread. It
 * is called once, and may return null. So does [createHotkey] with the hotkey for the popup, which is [defaultHotkey]
 * unless the settings have another. The settings show a switch for [autostart], if there is one, or with [isSway] the
 * line for its config.
 *
 * An exception that nobody expected ends what threw it, or closes its window, and is logged. The rest goes on.
 */
class DesktopApp(
    paths: AppPaths,
    socket: Path,
    connector: CardConnector,
    private val clipboard: DesktopClipboard,
    private val copiesNeedFocus: Boolean,
    private val onQuit: () -> Unit = {},
    createTray: (onAction: (TrayAction) -> Unit) -> AppTray? = { null },
    private val defaultHotkey: Hotkey? = null,
    createHotkey: (onPressed: () -> Unit) -> GlobalHotkey? = { null },
    autostart: Autostart? = null,
    isSway: Boolean = false,
) {
    private val onUncaught = CoroutineExceptionHandler { _, e -> LOG.error("A task failed: {}", e.withoutMessage()) }

    /** For [app], which needs it until it has been closed. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onUncaught)

    /** For everything that uses [app]. It ends before that is closed. */
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onUncaught)

    /** The part of [scope] that runs on the UI thread, as do all changes of what the windows show. */
    private val ui =
        CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job) + Dispatchers.Main)

    val app = PassApp(paths, connector, appScope)

    /** Follows the state of [app], once the models for it are there. */
    var state: AppState by mutableStateOf(AppState.Starting)
        private set

    /** The one clipboard with a timer, for both windows and the setup. Null until the settings have been read. */
    @Volatile
    var secrets: SecretClipboard? = null
        private set

    /** Null until the state is [AppState.Ready]. */
    var main: MainModel? by mutableStateOf(null)
        private set

    /** For the main window. Null until the state is [AppState.Ready]. */
    internal var mainCopies: MainCopies? by mutableStateOf(null)
        private set

    /** The one for both windows. */
    @Volatile
    private var copier: EntryCopier? = null

    /** Null until the state is [AppState.Ready]. */
    var popup: Popup? by mutableStateOf(null)
        private set

    var isMainOpen: Boolean by mutableStateOf(false)
        private set

    /** How many times the main window was asked for. */
    internal var mainRequests: Int by mutableStateOf(0)
        private set

    /** After a failure in it, until the popup is asked for again. */
    internal var isPopupBroken: Boolean by mutableStateOf(false)
        private set

    var isQuitting: Boolean by mutableStateOf(false)
        private set

    /** Whether the user is asked in the main window about a draft that quitting would lose. */
    internal var isQuitWanted: Boolean by mutableStateOf(false)
        private set

    /** Whether the main window failed when it was to ask that, and hasn't worked since. */
    private var hasFailedToAsk = false

    /** Waits for a change to the store that the user has said yes to, and then quits. */
    private var quittingLater: Job? = null

    /** Whether the popup was asked for before it was known whether there is a store. */
    private var isPopupWanted = false

    private val server: CommandServer? = try {
        CommandServer(socket, ::handle)
    } catch (e: IOException) {
        LOG.error("Other processes can't open the windows, as this can't listen on {}: {}", socket, e.toString())
        null
    }

    /** What there is to tell in [tray]. Only used on the UI thread. */
    private val notices = Notices()

    /** Follows a sync from the tray, and tells how it went. */
    private var followingSync: Job? = null

    private val tray: AppTray? = createTray(::handle)

    private val globalHotkey: GlobalHotkey? = createHotkey { handle(Command.QUICK) }

    /** Null where there is no hotkey. */
    internal var hotkey: HotkeyStatus? by mutableStateOf(
        defaultHotkey?.takeIf { globalHotkey != null }?.let { HotkeyStatus(it, wanted = null, HotkeyAnswer.DONE) },
    )
        private set

    /** Null where the app can't do that. */
    internal val startAtLogin: StartAtLogin? = when {
        isSway -> StartAtLogin.InSwayConfig
        autostart != null -> {
            val mutex = Mutex()
            StartAtLogin.Switch(
                isOn = { scope.async(Dispatchers.IO) { mutex.withLock { autostart.isOn() } }.await() },
                set = { on -> scope.async(Dispatchers.IO) { mutex.withLock { autostart.set(on) } }.await() },
            )
        }
        else -> null
    }

    private val closing = lazy { thread(name = "closing", isDaemon = true) { closeAll() } }

    init {
        ui.launch { app.state.collect(::follow) }
        if (tray != null) ui.launch { feed(tray) }
    }

    /** Keeps [tray] up to date, and sends the notifications that come from the store. */
    private suspend fun feed(tray: AppTray) {
        val pin = app.card.pinCached
        val ready = app.state.combine(pin) { state, isCached ->
            tray.show(trayStatus(state, isCached))
            state as? AppState.Ready
        }.filterNotNull().first()
        val store = ready.store
        combine(store.sync?.state ?: flowOf(null), store.keyWarnings, pin) { sync, warnings, isCached ->
            tray.show(trayStatus(sync, warnings, isCached))
            for (notice in listOfNotNull(notices.forKeys(warnings), sync?.let(notices::forSync))) tray.notify(notice)
        }.collect()
    }

    /** Has the hotkey that the settings ask for, from now on. A newer one doesn't wait for the answer to one before. */
    private suspend fun followHotkey(global: GlobalHotkey, default: Hotkey) =
        app.settings.current.map { it.hotkey(default) }.distinctUntilChanged().collectLatest { wanted ->
            val answer = withContext(Dispatchers.IO) { global.register(wanted) }
            val isThere = withTimeoutOrNull(ANSWER_TIME) { answer.await() } ?: run {
                LOG.info("The system hasn't answered about the hotkey yet")
                hotkey = HotkeyStatus(default, wanted, HotkeyAnswer.WAITING)
                answer.await()
            }
            hotkey = HotkeyStatus(default, wanted, if (isThere) HotkeyAnswer.DONE else HotkeyAnswer.REFUSED)
        }

    /**
     * Tells the user that other programs can get [copy], and whether it [may be old][QuickCopy.mayBeOld], unless
     * something else was copied since.
     */
    private fun tellCopied(copy: Copied, mayBeOld: Boolean = false) {
        val secrets = secrets ?: return
        val left = (secrets.clearsAt.value ?: return) - Clock.System.now()
        if (!secrets.isCurrent(copy.number)) return
        tray?.notify(copiedNotice(copy.entry, ceil(left / 1.seconds).toLong().coerceAtLeast(1), mayBeOld))
    }

    /** Opens the window that [command] asks for. Returns at once, and can be called from any thread. */
    fun handle(command: Command) {
        ui.launch {
            when (command) {
                Command.OPEN -> openMain()
                Command.QUICK -> openPopup()
            }
        }
    }

    /** Does what was chosen in the tray. Returns at once, and can be called from any thread. */
    private fun handle(action: TrayAction) {
        when (action) {
            TrayAction.QUICK -> handle(Command.QUICK)
            TrayAction.OPEN -> handle(Command.OPEN)
            TrayAction.SYNC -> ui.launch { syncFromTray() }
            TrayAction.FORGET_PIN -> app.card.clearPin()
            TrayAction.QUIT -> ui.launch { askToQuit() }
        }
    }

    private fun syncFromTray() {
        // It says what is wrong, or what is left to do.
        val main = main ?: return openMain()
        main.syncProblem?.let { problem ->
            tray?.notify(notSynced(problem.message()))
            return openMain()
        }
        followingSync?.cancel()
        followingSync = ui.launch {
            val showing = launch { showCardHints() }
            val notice = try {
                notices.forOutcome(main.syncNow().await())
            } catch (e: Exception) {
                // When this is what was cancelled, nobody waits for the answer.
                ensureActive()
                LOG.error("A sync from the tray failed: {}", e.withoutMessage())
                notSynced("Something went wrong that the app didn't expect.")
            } finally {
                showing.cancel()
            }
            tray?.notify(notice)
        }
    }

    /** Opens the main window when the PIN is asked for or the card seems to wait for a touch, as it says so there. */
    private suspend fun showCardHints() {
        app.card.prompt.combine(app.card.busySince) { prompt, since -> prompt to since.takeIf { prompt == null } }
            .distinctUntilChanged()
            .collectLatest { [prompt, busySince] ->
                if (prompt == null && busySince == null) return@collectLatest
                if (prompt == null) delay(TOUCH_AFTER)
                // The popup says the same.
                if (popup?.isVisible != true) openMain()
            }
    }

    /**
     * Ends whatever is going on, as the user may be leaving the computer: prompts, copies and unlocks are stopped, the
     * popup is hidden, and so is what is decrypted, the PIN is forgotten, and what the app copied is cleared. Nothing
     * that began before this copies or shows anything after it, or has a PIN remembered. A sync goes on until it needs
     * the PIN. A public key that was copied to be pasted elsewhere stays, as it is no secret. So does a draft, with its
     * password and other lines hidden.
     *
     * It doesn't wait for the UI thread, which only hides the popup, nor for the card, which is locked in the
     * background, maybe after the computer has slept. Can be called from any thread.
     */
    fun onAway() {
        step("Stopping the popup") { popup?.search?.stop() }
        step("Hiding the entry") { hideSecrets() }
        step("Stopping the prompts") { app.card.stopAsking() }
        ui.launch { popup?.hide() }
        step("Forgetting the PIN") { app.card.clearPin() }
        // Last, as something may have been about to copy.
        step("Stopping the copies") { copier?.stopCopies() }
        step("Clearing the clipboard") { secrets?.clearNow() }
    }

    /**
     * Locks the entry in the main window, a version of one in conflict, and one that is being repaired. Hides the
     * password and the other lines of the draft, which stays.
     */
    internal fun hideSecrets() {
        val main = main ?: return
        main.browser.hide()
        main.conflicts.hide()
        main.health.hide()
        main.editor.hide()
    }

    private fun openMain() {
        isMainOpen = true
        mainRequests++
    }

    private fun openPopup() {
        when (state) {
            AppState.Starting -> isPopupWanted = true
            is AppState.Ready -> {
                isPopupBroken = false
                popup?.show()
            }
            // The main window says what is wrong, or what is left to do.
            is AppState.SettingUp, is AppState.Broken -> openMain()
        }
    }

    private suspend fun follow(next: AppState) {
        if (next is AppState.SettingUp || next is AppState.Ready) {
            if (secrets == null) {
                secrets = SecretClipboard(clipboard, app.settings.current, scope, needsHandOver = copiesNeedFocus)
                if (globalHotkey != null && defaultHotkey != null) {
                    ui.launch { followHotkey(globalHotkey, defaultHotkey) }
                }
            }
        }
        if (next is AppState.Ready) makeModels(next, checkNotNull(secrets))
        state = next
        if (next is AppState.Broken) LOG.warn("The app can't start: {}", next.error::class.simpleName)
        else LOG.debug("The app is {}", next::class.simpleName)
        if (next != AppState.Starting && isPopupWanted) {
            isPopupWanted = false
            openPopup()
        }
    }

    private suspend fun makeModels(ready: AppState.Ready, secrets: SecretClipboard) {
        val usage = withContext(Dispatchers.IO) { UsageFile(app.paths) }
        val copier = EntryCopier(ready.store, app.card, secrets, usage, scope).also { copier = it }
        val browser = Browser(ready.store, ready.sync, copier, app.card, scope)
        val main = MainModel(ready.store, ready.sync, browser, copier, app.settings, app.card, secrets, scope)
            .also { this.main = it }
        val search = QuickSearch(ready.store, ready.sync, copier, app.card, usage, app.settings, scope)
        val handOver = if (copiesNeedFocus) HandOver(secrets, clipboard, ui) else null
        popup = Popup(search, handOver, ui) { tellCopied(it.copied, it.mayBeOld) }
        val copies = MainCopies(main, handOver) { tellCopied(it) }.also { mainCopies = it }
        // At once, or a copy could be missed.
        ui.launch(start = CoroutineStart.UNDISPATCHED) { browser.copied.collect(copies::onCopied) }
        ui.launch(start = CoroutineStart.UNDISPATCHED) { main.draftCopied.collect(copies::onCopied) }
    }

    /** Closes the main window. The app goes on, and so does what is going on in the background. */
    internal fun closeMain() {
        hideSecrets()
        mainCopies?.onClosed()
        isMainOpen = false
        isQuitWanted = false
        hasFailedToAsk = false
    }

    /** The main window can't be used any more after a failure in it. A new one can. */
    internal fun onMainFailed(e: Throwable) {
        LOG.error("The main window failed: {}", e.withoutMessage())
        ui.launch {
            // It may have failed before this too.
            val hasFailed = hasFailedToAsk || isQuitWanted
            closeMain()
            hasFailedToAsk = hasFailed
        }
    }

    internal fun onPopupFailed(e: Throwable) {
        LOG.error("The popup failed: {}", e.withoutMessage())
        ui.launch {
            popup?.hide()
            isPopupBroken = true
        }
    }

    /**
     * As the user chooses it: ends the app, but when that would lose a draft, the main window asks first. If it can't
     * be shown, the second time ends the app. Returns whether the app goes on for now, also when that is only until a
     * change has been made, see [quit].
     */
    @IgnorableReturnValue
    internal fun askToQuit(): Boolean {
        val draft = main?.editor?.state?.value
        // The fields of an open window may have changes that the draft hasn't got yet.
        val mayLoseDraft = draft != null && (draft.isDirty || isMainOpen)
        if (!mayLoseDraft || hasFailedToAsk && !isMainOpen) {
            quit()
            return !isQuitting
        }
        isQuitWanted = true
        openMain()
        return true
    }

    /** The user keeps the draft, and so the app goes on. */
    internal fun stay() {
        isQuitWanted = false
    }

    /**
     * Ends the app. A rename, a deletion or a repair that the user has said yes to is waited for first, as a save is.
     * When that fails, the app goes on, and the main window says why.
     */
    internal fun quit() {
        if (isQuitting || quittingLater?.isActive == true) return
        val main = main
        if (main != null && main.isChanging) {
            quittingLater = ui.launch {
                val areMade = main.awaitChanges()
                quittingLater = null
                // There may be another one by now, or a draft.
                if (areMade) {
                    askToQuit()
                } else {
                    stay()
                    openMain()
                }
            }
            return
        }
        isQuitting = true
        onQuit()
    }

    /**
     * Stops everything, clears the clipboard, forgets the PIN and locks the card if it was unlocked here. Close the
     * windows first. It blocks for at most [CLOSING_TIME], so don't call it on the UI thread. Returns whether it was
     * done in time. Calling it again waits for the same.
     */
    fun close(): Boolean {
        closing.value.join(CLOSING_TIME.inWholeMilliseconds)
        return !closing.value.isAlive
    }

    /**
     * As [close], for when the process is about to end anyway, and maybe soon: what is secret goes first, while the
     * windows may still be there.
     */
    fun closeInHurry(): Boolean {
        // Each on its own, since one that has to wait, such as for the UI thread, must not keep the other.
        val clearing = thread(isDaemon = true) { step("Clearing the clipboard") { secrets?.close() } }
        val forgetting = thread(isDaemon = true) { step("Forgetting the PIN") { app.card.clearPinAtEnd() } }
        clearing.join(HURRY_MILLIS)
        forgetting.join(HURRY_MILLIS)
        return close()
    }

    private fun closeAll() {
        step("Wiping the draft") { main?.editor?.close() }
        step("Closing the socket") { server?.close() }
        step("Closing the tray") { tray?.close() }
        step("Giving up the hotkey") { globalHotkey?.close() }
        step("Closing the coroutines") {
            runBlocking {
                // Something that waits for a touch of the card can't be stopped.
                withTimeoutOrNull(JOIN_TIME) { scope.coroutineContext.job.cancelAndJoin() }
                    ?: LOG.warn("Something is still going on, and is left behind")
            }
        }
        step("Clearing the clipboard") { clearClipboard() }
        step("Closing the app") { app.close() }
        appScope.cancel()
    }

    /** Tries again when another program is using it, since the timer that does so otherwise has ended. */
    private fun clearClipboard() {
        val secrets = secrets ?: return
        repeat(CLEARING_TRIES) {
            secrets.close()
            if (secrets.clearsAt.value == null) return
            Thread.sleep(CLEARING_PAUSE_MILLIS)
        }
        LOG.warn("The clipboard couldn't be cleared")
    }

    /** Does one of several things that don't depend on each other. When it fails, the others are still done. */
    private inline fun step(name: String, block: () -> Unit) = try {
        block()
    } catch (e: Exception) {
        LOG.error("{} failed: {}", name, e.withoutMessage())
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(DesktopApp::class.java)

        /**
         * More than all steps take: 1 second for the tray, 1 for the hotkey, [JOIN_TIME], what the clipboard takes, and
         * 2 for the card.
         */
        internal val CLOSING_TIME = 8.seconds
        private val JOIN_TIME = 3.seconds
        /** A card that takes longer probably waits for a touch. It doesn't say so. */
        private val TOUCH_AFTER = 1.5.seconds
        /** After this, the settings say that there is no answer about the hotkey yet. */
        private val ANSWER_TIME = 1.seconds
        private const val HURRY_MILLIS = 500L
        private const val CLEARING_TRIES = 5
        private const val CLEARING_PAUSE_MILLIS = 100L
    }
}

/** The windows of [desktop], until the user quits. The popup is there as soon as it can be used, but hidden. */
@Composable
internal fun ApplicationScope.DesktopWindows(desktop: DesktopApp) {
    if (desktop.isQuitting) {
        SideEffect(::exitApplication)
        return
    }
    // Compose ends an application without windows when nothing goes on in it.
    LaunchedEffect(Unit) { awaitCancellation() }
    val popup = desktop.popup
    if (popup != null && !desktop.isPopupBroken) FailingTo(desktop::onPopupFailed) { PopupWindow(popup) }
    if (desktop.isMainOpen) FailingTo(desktop::onMainFailed) { MainWindow(desktop) }
}

/** Gives what is thrown in a window in [content] to [onFailure], where Compose would show it in a dialog. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun FailingTo(onFailure: (Throwable) -> Unit, content: @Composable () -> Unit) = CompositionLocalProvider(
    LocalWindowExceptionHandlerFactory provides WindowExceptionHandlerFactory { WindowExceptionHandler(onFailure) },
    content = content,
)

/**
 * The main window. It is made anew when it is opened after it was closed, so nothing that it showed before that can
 * come back. While it is open, asking for it again brings the same one to the front, as it is. When it is minimised,
 * the password in it is cleared at once, and what is secret in a draft is hidden.
 */
@Composable
private fun MainWindow(desktop: DesktopApp) {
    val state = rememberWindowState(position = WindowPosition.PlatformDefault, size = DpSize(960.dp, 640.dp))
    Window(
        onCloseRequest = desktop::closeMain,
        state = state,
        title = "pass",
        onPreviewKeyEvent = { event -> event.isShortcut(Key.Q).also { if (it) desktop.askToQuit() } },
    ) {
        DisposableEffect(Unit) {
            window.minimumSize = Dimension(720, 480)
            val listener = object : WindowAdapter() {
                override fun windowIconified(e: WindowEvent) {
                    desktop.hideSecrets()
                }
            }
            window.addWindowListener(listener)
            onDispose { window.removeWindowListener(listener) }
        }
        val copies = desktop.mainCopies
        if (copies != null) DisposableEffect(copies) {
            val listener = object : WindowFocusListener {
                override fun windowGainedFocus(e: WindowEvent) = copies.onFocusGained()
                override fun windowLostFocus(e: WindowEvent) = copies.onFocusLost()
            }
            window.addWindowFocusListener(listener)
            copies.onOpened(window.isFocused)
            onDispose {
                window.removeWindowFocusListener(listener)
                copies.onClosed()
            }
        }
        LaunchedEffect(desktop.mainRequests) {
            state.isMinimized = false
            window.toFront()
        }
        AppTheme {
            AppScreen(
                app = desktop.state,
                main = desktop.main,
                card = desktop.app.card,
                clipboard = desktop.secrets,
                scope = desktop.scope,
                waitingCopy = copies?.waiting,
                isQuitWanted = desktop.isQuitWanted,
                onStay = desktop::stay,
                chooseFile = { chooseKeyFile(window) },
                hotkey = desktop.hotkey,
                startAtLogin = desktop.startAtLogin,
                onQuit = desktop::quit,
            )
        }
    }
}
