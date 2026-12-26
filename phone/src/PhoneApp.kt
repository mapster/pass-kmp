package no.rosbach.pass.phone

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.PassApp
import no.rosbach.pass.app.StoreModels
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.crypto.card.CardConnector

/**
 * As `DesktopApp`: the store and the card in [app], and the models for the screens. Outlives every activity.
 *
 * It is never closed, since Android ends the process without a word. An exception that nobody expected in [scope] ends
 * what threw it, and is logged. The rest goes on.
 */
class PhoneApp(context: Context, connector: CardConnector) {
    private val onUncaught = CoroutineExceptionHandler { _, e -> logFailure("A task failed", e) }

    /** For everything that goes on, with or without an activity. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onUncaught)

    val app: PassApp = PassApp(AppPaths(context.noBackupFilesDir.toPath().resolve("passkmp")), connector, scope)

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
}
