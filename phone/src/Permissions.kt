package no.rosbach.pass.phone

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.pm.PackageManager.PERMISSION_GRANTED
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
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
