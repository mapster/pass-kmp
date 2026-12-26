package no.rosbach.pass.phone

import android.app.Application
import no.rosbach.pass.crypto.card.CardConnector

/** One for each process. Each app has a subclass that says which card it uses. */
abstract class PhoneApplication : Application() {
    protected abstract fun createConnector(): CardConnector

    /** Whether Android keeps the screens out of screenshots, recordings and the list of recent apps. */
    open val isScreenSecret: Boolean get() = true

    val phone: PhoneApp by lazy { PhoneApp(this, createConnector()) }

    override fun onCreate() {
        prepareLibraries(filesDir.toPath())
        logFailuresWithoutMessages()
        super.onCreate()
    }
}
