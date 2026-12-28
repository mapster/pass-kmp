package no.rosbach.pass.phone.fill

import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import no.rosbach.pass.app.fill.AwayInSettings
import no.rosbach.pass.phone.PhoneApplication
import no.rosbach.pass.phone.ProtectedActivity
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.LocalDevice

/** A small window over another app. While it can be seen, [no.rosbach.pass.phone.MainActivity] asks for nothing. */
abstract class SheetActivity : ProtectedActivity() {
    internal val phone get() = (application as PhoneApplication).phone

    /**
     * That the user has gone to something else, so that nothing asks for anything any more. Turning the phone isn't
     * leaving, nor is going to turn NFC on, see [AwayInSettings].
     */
    protected abstract fun leave()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_DIM_BEHIND)
        window.setDimAmount(DIMMED)
    }

    protected fun showContent(content: @Composable () -> Unit) = setContent {
        if (phone.isQuitting.collectAsState().value) return@setContent
        CompositionLocalProvider(LocalDevice provides PHONE) {
            AppTheme(isOverOthers = true) {
                BelowNfcNotice(phone.app.card.wanted.collectAsState().value != null, content)
            }
        }
    }

    override fun onStart() {
        // Before the app hears that a window of it can be seen, which would be another one.
        if (isInSettings) phone.awayInSettings.onBack()
        super.onStart()
        phone.onFillStarted()
    }

    override fun onStop() {
        phone.onFillStopped()
        when {
            isChangingConfigurations -> {}
            // They are about to bring the key, once NFC is on.
            isInSettings -> phone.awayInSettings.begin(::leave)
            else -> leave()
        }
        super.onStop()
    }

    /** As in the main window. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }

    private companion object {
        const val DIMMED = 0.5f
    }
}
