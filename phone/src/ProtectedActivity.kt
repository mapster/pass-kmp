package no.rosbach.pass.phone

import android.content.ActivityNotFoundException
import android.content.Context.AUTOFILL_SERVICE
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.view.autofill.AutofillManager
import android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import no.rosbach.pass.phone.card.KeyListener
import no.rosbach.pass.ui.Device
import no.rosbach.pass.ui.components.NfcOffNotice

/**
 * What every activity of ours is. Nobody gets a picture of its window, no other app can draw over it, and Android
 * offers none of its fields, such as that for the PIN, to the autofill service, which may be ours or that of someone
 * else. While it is in front, YubiKeys at the phone are for this app. While it can be seen, the service that keeps the
 * app alive can start.
 */
abstract class ProtectedActivity : ComponentActivity() {
    /**
     * One that does nothing. Compose tells the manager about its fields whatever [View.setImportantForAutofill] says,
     * and fails without one. This one belongs to a context that isn't that of an activity, and so it has nobody to
     * fill anything for. The application itself won't do as that context, since it looks for the activity in front.
     */
    private val idleAutofillManager: AutofillManager by lazy {
        applicationContext.createConfigurationContext(Configuration()).getSystemService(AutofillManager::class.java)
    }

    /** From [onCreate] on. */
    protected lateinit var keys: KeyListener
        private set

    override fun getSystemService(name: String): Any? =
        if (name == AUTOFILL_SERVICE) idleAutofillManager else super.getSystemService(name)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val application = application as PhoneApplication
        keys = KeyListener(this, application.slot)
        if (application.isScreenSecret) window.addFlags(FLAG_SECURE)
        window.setHideOverlayWindows(true)
        // For fields that aren't Compose's.
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }

    override fun onStart() {
        super.onStart()
        (application as PhoneApplication).phone.onVisible()
    }

    override fun onResume() {
        super.onResume()
        isInSettings = false
        (application as PhoneApplication).phone.lookAtFillSettings()
    }

    /** [content], and above it that NFC is off while [isCardWanted]. The two don't both leave room for the bars. */
    @Composable
    protected fun BelowNfcNotice(isCardWanted: Boolean, content: @Composable () -> Unit) {
        val isShown = keys.isNfcOff.collectAsState().value && isCardWanted
        val above = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
        Column {
            if (isShown) NfcOffNotice(Modifier.windowInsetsPadding(above), ::openNfcSettings)
            Box(Modifier.weight(1f).then(if (isShown) Modifier.consumeWindowInsets(above) else Modifier)) { content() }
        }
    }

    /** Whether the user has gone to the settings from here, as the notice told them to, and isn't back yet. */
    protected var isInSettings: Boolean = false
        private set

    private fun openNfcSettings() {
        isInSettings = true
        try {
            startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    override fun onStop() {
        (application as PhoneApplication).phone.onInvisible()
        super.onStop()
    }

    protected companion object {
        /** What the screens can count on. */
        val PHONE = Device(hasPinPad = true, hasTap = true, UNLEARNED) { enabled, onBack ->
            BackHandler(enabled, onBack)
        }
    }
}

/** Compose has no other way to say this to a keyboard, which may do as it likes. */
private val UNLEARNED = PlatformTextInputInterceptor { request, next ->
    next.startInputMethod(
        PlatformTextInputMethodRequest { info ->
            request.createInputConnection(info)
                .also { info.imeOptions = info.imeOptions or IME_FLAG_NO_PERSONALIZED_LEARNING }
        },
    )
}
