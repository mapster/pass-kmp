package no.rosbach.pass.phone

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import no.rosbach.pass.ui.AppScreen
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.LocalIsAsking

/** The window of the app. What it shows is in [PhoneApp], and outlives it. */
class MainActivity : ProtectedActivity() {
    private val phone get() = (application as PhoneApplication).phone
    private val question = NotificationQuestion(this) { phone.lookAtNotifications() }
    private val about = aboutPhone()
    private val picker = KeyFilePicker(this) { phone.copiedKeys() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        phone.onScreenOpened()
        question.askWhen(phone.isPinHidden)
        phone.localNetwork.showIn(this)
        setContent {
            CompositionLocalProvider(LocalDevice provides PHONE) { AppTheme { Screen() } }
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
        val isAsking = !phone.isFillShown.collectAsState(false).value
        val isCardWanted = phone.app.card.wanted.collectAsState().value != null && isAsking
        BelowNfcNotice(isCardWanted) {
            CompositionLocalProvider(LocalIsAsking provides isAsking) {
                AppScreen(
                    app = phone.state.collectAsState().value,
                    main = phone.main.collectAsState().value,
                    card = phone.app.card,
                    clipboard = phone.secrets.collectAsState().value,
                    scope = phone.scope,
                    about = about,
                    isQuitWanted = phone.isQuitWanted.collectAsState().value,
                    onStay = phone::stay,
                    chooseFile = picker::choose,
                    discardFile = picker::discard,
                    onQuit = phone::quit,
                )
            }
        }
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

    internal companion object {
        /** Opens the app as it is, as the launcher does. */
        fun opening(context: Context): Intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
