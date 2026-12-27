package no.rosbach.pass.phone

import android.content.Context.AUTOFILL_SERVICE
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.view.autofill.AutofillManager
import androidx.activity.ComponentActivity
import no.rosbach.pass.phone.card.KeyListener

/**
 * What every activity of ours is. Nobody gets a picture of its window, and Android offers none of its fields, such as
 * that for the PIN, to the autofill service, which may be ours or that of someone else. While it is in front, YubiKeys
 * at the phone are for this app. While it can be seen, the service that keeps the app alive can start.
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
        // For fields that aren't Compose's.
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }

    override fun onStart() {
        super.onStart()
        (application as PhoneApplication).phone.onVisible()
    }

    override fun onStop() {
        (application as PhoneApplication).phone.onInvisible()
        super.onStop()
    }
}
