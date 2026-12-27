package no.rosbach.pass.phone

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.rosbach.pass.app.store.LocalNetworkPermission
import kotlin.time.Duration.Companion.seconds

/**
 * Asks in [activity] whether the app may show notifications, and calls [onAnswer] afterwards. Only once: after a no,
 * the settings of the app say what is missing. To be made with the activity.
 */
internal class NotificationQuestion(private val activity: ComponentActivity, onAnswer: () -> Unit) {
    private val launcher = activity.registerForActivityResult(RequestPermission()) { onAnswer() }

    /** Asks once [isWanted] has held for a second while the activity is in front. To be called in its `onCreate`. */
    fun askWhen(isWanted: Flow<Boolean>) {
        val _ = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                isWanted.distinctUntilChanged().collectLatest {
                    if (!it) return@collectLatest
                    delay(1.seconds)
                    ask()
                }
            }
        }
    }

    private fun ask() {
        val isAnswered = activity.checkSelfPermission(POST_NOTIFICATIONS) == PERMISSION_GRANTED ||
            // It is true after a no.
            activity.shouldShowRequestPermissionRationale(POST_NOTIFICATIONS)
        if (hasAsked || isAnswered) return
        hasAsked = true
        launcher.launch(POST_NOTIFICATIONS)
    }

    private companion object {
        /** In this process. After a second no, Android tells no difference to never having asked. */
        var hasAsked = false
    }
}

/**
 * That for the local network, which Android has from version 17 on. An activity must [show][showIn] the question. It is
 * asked for one connection at a time.
 */
internal class LocalNetworkQuestion(private val context: Context) : LocalNetworkPermission {
    private val turn = Mutex()

    /** What is to be completed once the user has answered, or null when nobody asks. */
    private val asked = MutableStateFlow<CompletableDeferred<Unit>?>(null)

    override val isGiven: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            context.checkSelfPermission(ACCESS_LOCAL_NETWORK) == PERMISSION_GRANTED

    /** After a second no, Android answers this by itself. */
    override suspend fun ask(): Boolean = turn.withLock {
        val answered = CompletableDeferred<Unit>()
        asked.value = answered
        try {
            answered.await()
        } finally {
            asked.value = null
        }
        isGiven
    }

    /** To be called in the `onCreate` of [activity]. */
    fun showIn(activity: ComponentActivity) {
        val launcher = activity.registerForActivityResult(RequestPermission()) { val _ = asked.value?.complete(Unit) }
        val _ = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                asked.collect { if (it != null && !it.isCompleted) launcher.launch(ACCESS_LOCAL_NETWORK) }
            }
        }
    }
}
