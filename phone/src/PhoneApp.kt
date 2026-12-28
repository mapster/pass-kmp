package no.rosbach.pass.phone

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.util.Log
import android.view.autofill.AutofillId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.KeepAlive
import no.rosbach.pass.app.KeepAliveControl
import no.rosbach.pass.app.PassApp
import no.rosbach.pass.app.PhoneRules
import no.rosbach.pass.app.Quitting
import no.rosbach.pass.app.QuittingApp
import no.rosbach.pass.app.StoreModels
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.cancelAtEnd
import no.rosbach.pass.app.closeAtEnd
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.fill.AwayInSettings
import no.rosbach.pass.app.fill.FillOffer
import no.rosbach.pass.app.fill.Filling
import no.rosbach.pass.app.fill.KeptSecrets
import no.rosbach.pass.app.fill.NewLogin
import no.rosbach.pass.app.fill.NewLogins
import no.rosbach.pass.app.fill.Offers
import no.rosbach.pass.app.fill.TypedLogin
import no.rosbach.pass.app.fill.clearDecrypted
import no.rosbach.pass.app.fill.packageName
import no.rosbach.pass.app.isPinHidden
import no.rosbach.pass.app.keepAlive
import no.rosbach.pass.app.notices.Notices
import no.rosbach.pass.app.store.CopiedKeys
import no.rosbach.pass.app.store.LocalNetwork
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.phone.card.KeyListener
import no.rosbach.pass.phone.fill.FillSettings
import no.rosbach.pass.phone.fill.Handover
import no.rosbach.pass.phone.fill.SaveActivity
import no.rosbach.pass.phone.fill.SheetActivity
import no.rosbach.pass.phone.fill.loadPublicSuffixes
import no.rosbach.pass.phone.fill.nameOf
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * As `DesktopApp`: the store and the card in [app], and the models for the screens. Outlives every activity.
 *
 * It is only closed by [quit], as Android ends the process without a word. An exception that nobody expected in [scope]
 * ends what threw it, and is logged. The rest goes on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneApp(private val context: Context, connector: CardConnector) {
    private val onUncaught = CoroutineExceptionHandler { _, e -> logFailure("A task failed", e) }

    /** For [app], which needs it until it has been closed, and for closing. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onUncaught)

    /** For everything that uses [app], with or without an activity. It ends before that is closed. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onUncaught)

    /** The part of [scope] on the main thread. */
    private val ui = CoroutineScope(scope.coroutineContext + Dispatchers.Main)

    private val notices = PhoneNotices(context)

    /** For [KeepAliveService]. Only on the main thread. */
    internal val keepAlive = KeepAliveControl(
        needs = flow { emitAll(needs()) },
        scope = ui,
        start = { KeepAliveService.start(context) },
        forgetPin = { forgetPin() },
        clearClipboard = {
            clearDecrypted(kept, secrets.value)
        },
        onFailure = { e -> logFailure("The app can't stay in the background", e) },
    )

    internal val localNetwork = LocalNetworkQuestion(context)

    private val fills = FillSettings(context)

    /** For the next page of the login that was filled in last, and for another change of a password. */
    private val kept = KeptSecrets(Clock.System, scope, TimeWithSleep)

    val app: PassApp = PassApp(
        AppPaths(context.noBackupFilesDir.toPath().resolve("passkmp")), connector, appScope,
        phone = PhoneRules(keepAlive.canShowPin, keepAlive.hiddenBy, fills.rules, onAllow = notices::openSettings),
        timeSource = TimeWithSleep,
        network = LocalNetwork(localNetwork),
    )

    /** Takes a moment to read, so it is only done for the first fill. */
    private val suffixes = scope.async(Dispatchers.IO, CoroutineStart.LAZY) { loadPublicSuffixes() }

    internal fun prepareToFill() {
        val _ = suffixes.start()
    }

    /** What the suggestions in other apps stand for. */
    internal val offers = Offers<FillOffer<AutofillId>>(Clock.System, TimeWithSleep)

    /** The logins from other apps that aren't saved yet. They outlive the windows that show them. */
    val newLogins: NewLogins = NewLogins(scope)

    /** Has the user asked about [typed], which this takes over. Null when there is no store to save it in. */
    internal fun beginTyped(typed: TypedLogin, packages: PackageManager): Deferred<NewLogin?> = scope.async {
        try {
            val _ = withTimeoutOrNull(OPENING_TIME) { state.first { it != AppState.Starting } }
            val filling = filling.value ?: return@async null
            val appName = packages.nameOf(typed.target.packageName)
            NewLogin.begin(filling, typed.target, appName, isChange = false, typed).also(newLogins::add)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logFailure("The login can't be shown", e)
            null
        }
    }.also { beginning ->
        // When it has begun, that has the password.
        val _ = beginning.invokeOnCompletion { if (it != null || beginning.getCompleted() == null) typed.clear() }
    }

    private val mutableFilling = MutableStateFlow<Filling?>(null)

    /** Null until the state is [AppState.Ready]. */
    internal val filling: StateFlow<Filling?> = mutableFilling.asStateFlow()

    /** How many [SheetActivity] can be seen. */
    private val fillScreens = MutableStateFlow(0)

    /** For when one of them has sent the user to turn NFC on. Only on the main thread. */
    internal val awayInSettings = AwayInSettings(ui)

    /** Whether one of them asks the user for what the app needs, so that [MainActivity] doesn't. */
    internal val isFillShown: Flow<Boolean> = fillScreens.map { it > 0 }.distinctUntilChanged()

    private val copiedKeys = CopiedKeys(context.cacheDir.toPath().resolve("chosen-keys"))

    /** The process may have ended before those were deleted. */
    private val tidying = scope.launch(Dispatchers.IO) { copiedKeys.deleteAll() }

    /** For what the user chooses with [KeyFilePicker]. */
    internal suspend fun copiedKeys(): CopiedKeys {
        tidying.join()
        return copiedKeys
    }

    private val activities = context.getSystemService(ActivityManager::class.java)

    private val clipboard = PhoneClipboard(context)

    private val mutableSecrets = MutableStateFlow<SecretClipboard?>(null)

    /** The one clipboard with a timer, for the setup too. Null until the settings have been read. */
    val secrets: StateFlow<SecretClipboard?> = mutableSecrets.asStateFlow()

    private val mutableMain = MutableStateFlow<MainModel?>(null)

    /** Null until the state is [AppState.Ready]. */
    val main: StateFlow<MainModel?> = mutableMain.asStateFlow()

    private val mutableState = MutableStateFlow<AppState>(AppState.Starting)

    /** Follows the state of [app], once the models for it are there. */
    val state: StateFlow<AppState> = mutableState.asStateFlow()

    private val mutableIsQuitWanted = MutableStateFlow(false)

    /** Whether the user is asked about a draft that quitting would lose. */
    val isQuitWanted: StateFlow<Boolean> = mutableIsQuitWanted.asStateFlow()

    private val mutableIsQuitting = MutableStateFlow(false)

    /** From then on, the screens show nothing. */
    val isQuitting: StateFlow<Boolean> = mutableIsQuitting.asStateFlow()

    /** How many there are of [MainActivity]: for a moment two, or none, when Android makes it anew. */
    private var openScreens = 0

    /** How many of them can be seen, and how many of all our activities. */
    private var visibleMains = 0
    private var visibleScreens = 0

    /** Whether the user can see what [tellAbout] tells. */
    private val canShowNews = MutableStateFlow(false)

    /** Whether to ask the user for notifications now, see [isPinHidden]. */
    internal val isPinHidden: Flow<Boolean>
        get() = state.flatMapLatest {
            if (it is AppState.Ready) isPinHidden(app.card, app.settings.current) else flowOf(false)
        }

    private val quitting = Quitting(
        ui,
        object : QuittingApp {
            override val main get() = mutableMain.value
            override val isMainOpen get() = openScreens > 0
            override val canAsk get() = true
            override var isQuitWanted by mutableIsQuitWanted::value

            /** Android lets no app do that from the background. What there is to say or ask waits for the user. */
            override fun openMain() {}

            override fun onQuit() {
                mutableIsQuitting.value = true
                val _ = appScope.launch {
                    delay(CLOSING_TIME)
                    endProcess()
                }
                val _ = appScope.launch(Dispatchers.IO) {
                    close()
                    endProcess()
                }
            }
        },
    )

    init {
        app.card.onForgotten(kept::clear)
        val _ = ui.launch { app.state.collect(::follow) }
        notices.onBlocking(::lookAtNotifications)
        val _ = ui.launch { lookAtNotifications() }
        val waking = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = catchUp()
        }
        val _ = context.registerReceiver(
            waking, IntentFilter(Intent.ACTION_SCREEN_ON), Context.RECEIVER_NOT_EXPORTED,
        )
    }

    /** What must not be lost now. It says nothing before the settings have been read. */
    private fun needs(): Flow<KeepAlive> =
        combine(secrets, main, newLogins.all, ::Triple).transformLatest { [secrets, main, logins] ->
            val editors = listOfNotNull(main?.editor) + logins.map { it.editor }
            if (secrets != null) emitAll(keepAlive(app.card, secrets, editors.map { it.state }))
        }

    private fun forgetPin() {
        app.card.clearPin()
    }

    /** What the user lets the app show. Android doesn't always tell of a change, and never of the battery use. */
    internal fun lookAtNotifications() {
        keepAlive.onHidden(notices.keepAliveHiddenBy())
        canShowNews.value = notices.canShowNews()
    }

    /** Does at once what should have been done while the phone slept, and looks at what was changed meanwhile. */
    private fun catchUp() {
        app.card.forgetIfDue()
        secrets.value?.clearIfDue()
        kept.clearIfDue()
        Handover.clearIfDue()
        // Not before that: what it finds may lift the limit of a PIN whose time is over.
        lookAtNotifications()
    }

    /** Whether the user has this app fill in others. Android tells nobody of a change. */
    internal fun lookAtFillSettings() = fills.look()

    /** That one of our activities can be seen, with those that are over another app. */
    internal fun onVisible() {
        awayInSettings.giveUp()
        visibleScreens++
        catchUp()
        keepAlive.onFront(true)
    }

    internal fun onInvisible() {
        visibleScreens--
        lookAtNotifications()
        keepAlive.onFront(visibleScreens > 0)
    }

    internal fun onFillStarted() {
        fillScreens.value++
    }

    internal fun onFillStopped() {
        fillScreens.value--
    }

    /**
     * That another app is about to get what it asked for, and the screen that [keys] is of to go. When a sync is due, a
     * key that is plugged in can be used for that for at most [SYNCING_TIME] more.
     *
     * **Over NFC there is no sync after a fill:** Android only gives us the key while a screen of ours is in front, and
     * a fill isn't delayed for getting changes. Those come with the next sync in the app. What must not wait for that
     * was sent before the answer, see `FillModel`.
     */
    internal fun onFilled(keys: KeyListener) {
        val filling = filling.value ?: return
        if (!filling.isSyncWanted) return
        keys.letLinger()
        val sync = scope.launch { filling.finishSync() }
        val _ = ui.launch {
            val _ = withTimeoutOrNull(SYNCING_TIME) { sync.join() }
            keys.endLingering()
        }
    }

    internal fun onMainStarted() {
        visibleMains++
    }

    /**
     * With [isLeaving], and without another one that can be seen, the user has left the app: what is decrypted is
     * locked, and a draft hidden, as on the desktop. The PIN stays, and so does what was copied, each for its time.
     * Another activity of ours that goes doesn't count, as that isn't leaving this one.
     */
    internal fun onMainStopped(isLeaving: Boolean) {
        visibleMains--
        if (isLeaving && visibleMains == 0) hideSecrets()
    }

    /** See [MainModel.hideSecrets]. What is kept after a fill is wiped too. */
    fun hideSecrets() {
        kept.clear()
        mutableMain.value?.hideSecrets()
    }

    /** Has Android tell what the app tells by itself, as long as it runs, and takes away what isn't true any more. */
    private suspend fun tellAbout(store: StoreSession) {
        val told = Notices(appName = "pass")
        combine(store.sync?.state ?: flowOf(null), store.keyWarnings, canShowNews, told::forPhone).collect { news ->
            for (kind in news.gone) notices.remove(kind)
            for (notice in news.new) notices.show(notice)
        }
    }

    private suspend fun follow(next: AppState) {
        if (next is AppState.SettingUp || next is AppState.Ready) {
            val secrets = secrets.value
                ?: SecretClipboard(clipboard, app.settings.current, scope, timeSource = TimeWithSleep)
                    .also { mutableSecrets.value = it }
            if (next is AppState.Ready) {
                val models = StoreModels.create(next, app, secrets, scope)
                mutableMain.value = models.main
                mutableFilling.value = Filling(
                    next.store, next.sync, models.copier, app.card, models.usage, app.settings, app.associations,
                    kept, suffixes, scope,
                )
                val _ = scope.launch { tellAbout(next.store) }
            }
        }
        mutableState.value = next
        if (next is AppState.Broken) {
            val _ = Log.w(TAG, "The app can't start: ${next.error::class.simpleName}")
        }
    }

    /**
     * Ends the app and its process, as Quit does on the desktop, see [Quitting.quit]. So the next start is a new one.
     * Only on the main thread, as the others below. A login for another app that may be in use is shown first, as the
     * user has to say what to do with that. [SaveActivity] then comes back here, until there is none.
     */
    fun quit() {
        if (newLogins.inUse == null) return quitting.quit()
        context.startActivity(SaveActivity.quitting(context))
    }

    /** The user keeps the draft, and so the app goes on. */
    fun stay() {
        mutableIsQuitWanted.value = false
    }

    internal fun onScreenOpened() {
        openScreens++
    }

    /** With [forGood], the user has closed it, and wasn't asked, or didn't answer. */
    internal fun onScreenClosed(forGood: Boolean) {
        openScreens--
        if (forGood) stay()
    }

    /** As on the desktop, in the same order. */
    private suspend fun close() {
        step("Wiping the draft") { mutableMain.value?.editor?.close() }
        step("Wiping the logins for other apps") { newLogins.closeAll() }
        step("Stopping what goes on") { check(scope.cancelAtEnd()) { "Something can't be stopped" } }
        step("Clearing the clipboard") { val _ = secrets.value?.closeAtEnd() }
        // It forgets the PIN and locks the card, for which it waits 2 seconds at most.
        step("Closing the app") { app.close() }
    }

    /** Does one of several things that don't depend on each other. When it fails, the others are still done. */
    private inline fun step(name: String, block: () -> Unit) = try {
        block()
    } catch (e: Exception) {
        logFailure("$name failed", e)
    }

    /**
     * The process ends before Android pauses the activity. So the listening for keys is ended here, or Android would
     * open the web page of a key that is still at the phone. That is after [close], which locks a key that is plugged
     * in, and needs to reach it for that. A main thread that hangs doesn't keep the process from ending.
     */
    private suspend fun endProcess() {
        try {
            val _ = withTimeoutOrNull(LISTENING_END_TIME) {
                appScope.launch(Dispatchers.Main) { KeyListener.end() }.join()
            }
            KeepAliveService.stop(context)
            for (task in activities.appTasks) task.finishAndRemoveTask()
        } finally {
            Runtime.getRuntime().halt(0)
        }
    }

    private companion object {
        /** More than all steps take. The desktop waits as long. */
        val CLOSING_TIME = 8.seconds

        val LISTENING_END_TIME = 1.seconds
        val SYNCING_TIME = 30.seconds
        val OPENING_TIME = 10.seconds
    }
}
