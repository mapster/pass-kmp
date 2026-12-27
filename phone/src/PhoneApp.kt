package no.rosbach.pass.phone

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.PassApp
import no.rosbach.pass.app.Quitting
import no.rosbach.pass.app.QuittingApp
import no.rosbach.pass.app.StoreModels
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.cancelAtEnd
import no.rosbach.pass.app.closeAtEnd
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.crypto.card.CardConnector
import kotlin.time.Duration.Companion.seconds

/**
 * As `DesktopApp`: the store and the card in [app], and the models for the screens. Outlives every activity.
 *
 * It is only closed by [quit], as Android ends the process without a word. An exception that nobody expected in [scope]
 * ends what threw it, and is logged. The rest goes on.
 */
class PhoneApp(context: Context, connector: CardConnector) {
    private val onUncaught = CoroutineExceptionHandler { _, e -> logFailure("A task failed", e) }

    /** For [app], which needs it until it has been closed, and for closing. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onUncaught)

    /** For everything that uses [app], with or without an activity. It ends before that is closed. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onUncaught)

    val app: PassApp = PassApp(AppPaths(context.noBackupFilesDir.toPath().resolve("passkmp")), connector, appScope)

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

    private val quitting = Quitting(
        CoroutineScope(scope.coroutineContext + Dispatchers.Main),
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
        val _ = scope.launch(Dispatchers.Main) { app.state.collect(::follow) }
    }

    private suspend fun follow(next: AppState) {
        if (next is AppState.SettingUp || next is AppState.Ready) {
            val secrets = secrets.value
                ?: SecretClipboard(clipboard, app.settings.current, scope).also { mutableSecrets.value = it }
            if (next is AppState.Ready) mutableMain.value = StoreModels.create(next, app, secrets, scope).main
        }
        mutableState.value = next
        if (next is AppState.Broken) {
            val _ = Log.w(TAG, "The app can't start: ${next.error::class.simpleName}")
        }
    }

    /**
     * Ends the app and its process, as Quit does on the desktop, see [Quitting.quit]. So the next start is a new one.
     * Only on the main thread, as the others below.
     */
    fun quit() = quitting.quit()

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

    private fun endProcess() {
        try {
            for (task in activities.appTasks) task.finishAndRemoveTask()
        } finally {
            Runtime.getRuntime().halt(0)
        }
    }

    private companion object {
        /** More than all steps take. The desktop waits as long. */
        val CLOSING_TIME = 8.seconds
    }
}
