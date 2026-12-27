package no.rosbach.pass.phone

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import no.rosbach.pass.ui.AppScreen
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.components.NfcOffNotice

/** The window of the app. What it shows is in [PhoneApp], and outlives it. */
class MainActivity : ProtectedActivity() {
    private val phone get() = (application as PhoneApplication).phone
    private val question = NotificationQuestion(this) { phone.lookAtNotifications() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        phone.onScreenOpened()
        question.askWhen(phone.isPinHidden)
        setContent {
            AppTheme {
                if (phone.isQuitting.collectAsState().value) return@AppTheme
                Column(Modifier.safeDrawingPadding()) {
                    val isCardWanted = phone.app.card.wanted.collectAsState().value != null
                    if (keys.isNfcOff.collectAsState().value && isCardWanted) NfcOffNotice(::openNfcSettings)
                    Box(Modifier.weight(1f)) {
                        AppScreen(
                            app = phone.state.collectAsState().value,
                            main = phone.main.collectAsState().value,
                            card = phone.app.card,
                            clipboard = phone.secrets.collectAsState().value,
                            scope = phone.scope,
                            isQuitWanted = phone.isQuitWanted.collectAsState().value,
                            onStay = phone::stay,
                            onQuit = phone::quit,
                        )
                    }
                }
            }
        }
    }

    private fun openNfcSettings() = try {
        startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
    } catch (_: ActivityNotFoundException) {
        startActivity(Intent(Settings.ACTION_SETTINGS))
    }

    override fun onStart() {
        super.onStart()
        phone.onMainStarted()
    }

    override fun onStop() {
        // When it is only turned, or the like, it is back at once.
        phone.onMainStopped(isLeaving = !isChangingConfigurations)
        super.onStop()
    }

    override fun onDestroy() {
        phone.onScreenClosed(forGood = isFinishing)
        super.onDestroy()
    }
}
