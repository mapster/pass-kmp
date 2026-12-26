package no.rosbach.pass.phone

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import no.rosbach.pass.ui.AppScreen
import no.rosbach.pass.ui.AppTheme

/** The window of the app. What it shows is in [PhoneApp], and outlives it. */
class MainActivity : ProtectedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val phone = (application as PhoneApplication).phone
        setContent {
            AppTheme {
                Box(Modifier.safeDrawingPadding()) {
                    AppScreen(
                        app = phone.state.collectAsState().value,
                        main = phone.main.collectAsState().value,
                        card = phone.app.card,
                        clipboard = phone.secrets.collectAsState().value,
                        scope = phone.scope,
                        onQuit = ::finishAndRemoveTask,
                    )
                }
            }
        }
    }
}
