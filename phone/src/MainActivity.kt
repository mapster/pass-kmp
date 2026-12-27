package no.rosbach.pass.phone

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import no.rosbach.pass.ui.AppScreen
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.Device
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.components.NfcOffNotice

/** The window of the app. What it shows is in [PhoneApp], and outlives it. */
class MainActivity : ProtectedActivity() {
    private val phone get() = (application as PhoneApplication).phone
    private val question = NotificationQuestion(this) { phone.lookAtNotifications() }
    private val picker = KeyFilePicker(this) { phone.copiedKeys() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        phone.onScreenOpened()
        question.askWhen(phone.isPinHidden)
        phone.localNetwork.showIn(this)
        setContent {
            CompositionLocalProvider(LocalDevice provides DEVICE) { AppTheme { Screen() } }
        }
    }

    /** The screens follow what has changed themselves, but not what is in the bars of Android: dark or light. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }

    @Composable
    private fun Screen() {
        if (phone.isQuitting.collectAsState().value) return
        val isCardWanted = phone.app.card.wanted.collectAsState().value != null
        val isNoticeShown = keys.isNfcOff.collectAsState().value && isCardWanted
        // What is below the notice doesn't leave room for the status bar again.
        val above = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
        Column {
            if (isNoticeShown) NfcOffNotice(Modifier.windowInsetsPadding(above), ::openNfcSettings)
            Box(Modifier.weight(1f).then(if (isNoticeShown) Modifier.consumeWindowInsets(above) else Modifier)) {
                AppScreen(
                    app = phone.state.collectAsState().value,
                    main = phone.main.collectAsState().value,
                    card = phone.app.card,
                    clipboard = phone.secrets.collectAsState().value,
                    scope = phone.scope,
                    isQuitWanted = phone.isQuitWanted.collectAsState().value,
                    onStay = phone::stay,
                    chooseFile = picker::choose,
                    discardFile = picker::discard,
                    onQuit = phone::quit,
                )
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

    private companion object {
        val DEVICE = Device(hasPinPad = true, hasTap = true) { enabled, onBack -> BackHandler(enabled, onBack) }
    }
}
