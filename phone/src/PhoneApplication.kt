package no.rosbach.pass.phone

import android.app.Application
import android.content.ComponentName
import no.rosbach.pass.app.card.CardSlot
import no.rosbach.pass.crypto.card.CardConnector

/** One for each process. Each app has a subclass that says which card it uses. */
abstract class PhoneApplication : Application() {
    /** The YubiKeys at the phone. Every [ProtectedActivity] tells it about them while it is in front. */
    val slot: CardSlot = CardSlot()

    /** The real one gives [slot]. */
    protected abstract fun createConnector(): CardConnector

    /** Whether Android keeps the screens out of screenshots, recordings and the list of recent apps. */
    open val isScreenSecret: Boolean get() = true

    /**
     * Whether [activity] is one of ours, which nothing is ever filled in for. That is so for all that is in this app.
     * `androidTestApp` leaves out those that stand for other apps.
     */
    open fun isOurs(activity: ComponentName): Boolean = activity.packageName == packageName

    val phone: PhoneApp by lazy { PhoneApp(this, createConnector()) }

    override fun onCreate() {
        prepareLibraries(filesDir.toPath())
        logFailuresWithoutMessages()
        super.onCreate()
    }
}
