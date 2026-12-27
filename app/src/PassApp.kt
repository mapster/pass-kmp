package no.rosbach.pass.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.setup.Setup
import no.rosbach.pass.app.store.LocalNetwork
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.core.errors.StartError
import no.rosbach.pass.core.ifError
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.git.ssh.KnownHosts
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The running app. Only one may exist for the same [paths]. It starts in the background, in a child of [scope], and
 * [state] says how that goes. [phone] is null on a computer. The PIN's limit also goes by the
 * [timeSource], see [CardAccess]. [network] is null where nobody keeps the app from the local network.
 */
class PassApp(
    val paths: AppPaths,
    connector: CardConnector,
    scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    phone: PhoneRules? = null,
    timeSource: TimeSource = TimeSource.Monotonic,
    private val network: LocalNetwork? = null,
) : AutoCloseable {
    private val starting = scope.child()

    /** Outlives [starting], since it locks the card at the end. */
    private val cardScope = scope.child()

    /** The defaults until the settings have been read. */
    private val cardSettings = MutableStateFlow(Settings())

    val card: CardAccess = CardAccess(connector, cardSettings, cardScope, clock, phone, timeSource)

    @Volatile
    private var settingsFile: SettingsFile? = null

    /** The one instance for [AppPaths.settings]. Only while [state] is [AppState.SettingUp] or [AppState.Ready]. */
    val settings: SettingsFile get() = checkNotNull(settingsFile) { "The settings haven't been read" }

    /** The one instance in the app, since trusting a host is only safe within an instance. */
    private val knownHosts = KnownHosts(paths.knownHosts)

    /** The one instance for [AppPaths.associations]. */
    val associations: Associations = Associations(paths)

    private val mutableState = MutableStateFlow<AppState>(AppState.Starting)
    val state: StateFlow<AppState> = mutableState.asStateFlow()

    /** Guards [closed] and changes of [mutableState], so that a store that is opened too late is closed too. */
    private val stateLock = Any()
    private var closed = false

    init {
        starting.launch { start() }
    }

    private suspend fun start() {
        val file = withContext(Dispatchers.IO) { SettingsFile.open(paths) }
            .ifError { return show(AppState.Broken(it)) }
        settingsFile = file
        cardSettings.value = file.current.value
        cardScope.launch { file.current.collect { cardSettings.value = it } }

        val setup = Setup.resume(paths, file, card, knownHosts, network, onDone = { openStore(file) })
            .ifError { return show(AppState.Broken(it)) }
        if (setup == null) openStore(file) else show(AppState.SettingUp(setup))
    }

    private suspend fun openStore(settings: SettingsFile) {
        val store = StoreSession.open(paths, settings, card, knownHosts, clock, network)
            .ifError { return show(AppState.Broken(it)) }
        show(AppState.Ready(store, StoreSync(store, card, settings, knownHosts, associations)))
    }

    private fun show(next: AppState) = synchronized(stateLock) {
        if (!closed) mutableState.value = next
        else if (next is AppState.Ready) next.store.close()
    }

    /**
     * Wipes the cached PIN at once, answers a PIN prompt that is showing with no, locks the card if it was unlocked
     * here, see [CardAccess.clearPinAtEnd], and closes the store. The [state] stays as it is.
     *
     * The card may be in use, or never answer. So this waits at most 2 seconds in all for the card to be locked and for
     * a start that is still going on, and then goes on without them. The card may then stay unlocked until it is
     * unplugged. A start that ends later opens nothing.
     *
     * Before this, cancel and join every coroutine that uses the store or a [Setup], see [StoreSync]. This blocks, so
     * don't call it on the UI thread, or on a thread that the scope of the app needs. The scope itself isn't cancelled.
     * Closing it again does nothing.
     */
    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
        }
        try {
            val locking = card.clearPinAtEnd()
            // It would keep the card busy for as long as the user likes.
            card.prompt.value?.cancel()
            starting.cancel()
            runBlocking {
                val _ = withTimeoutOrNull(CARD_TIMEOUT) {
                    starting.coroutineContext.job.join()
                    locking.join()
                }
            }
        } finally {
            cardScope.cancel()
            (state.value as? AppState.Ready)?.store?.close()
        }
    }

    private companion object {
        val CARD_TIMEOUT = 2.seconds

        /** A scope that ends with this one, and can be cancelled, or fail, without it. */
        fun CoroutineScope.child() = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
    }
}

sealed interface AppState {
    data object Starting : AppState
    data class SettingUp(val setup: Setup) : AppState
    data class Ready(val store: StoreSession, val sync: StoreSync) : AppState

    /** The app can't start, and changes nothing. [error] says which file is at fault. */
    data class Broken(val error: StartError) : AppState
}
