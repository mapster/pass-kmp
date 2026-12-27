package no.rosbach.pass.test

import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.phone.PhoneApplication
import java.io.File

/**
 * Has a simulated YubiKey, with the key of the test server once that is on the phone, see [SimulatedKey]. A person can
 * hold it to the phone with [KeyStrips].
 */
class TestApplication : PhoneApplication() {
    val key: SimulatedKey by lazy { SimulatedKey(serverFile("key.asc")) }

    /** Where [Screen.screenshot] puts them. It is only there in a run that takes some. */
    val screenshots: File get() = serverFile("screenshots")

    /** There while a self-test runs, which holds the key itself, and sees the screens as they are in the real app. */
    val selfTestMark: File get() = serverFile("self-test")

    /** Not in a run that takes screenshots, which are black otherwise. */
    override val isScreenSecret: Boolean get() = !screenshots.isDirectory

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(KeyStrips(key) { !selfTestMark.exists() })
    }

    override fun createConnector(): CardConnector = key.connector

    /** One of the files that `PhoneServer` writes. */
    fun serverFile(name: String) = File(getExternalFilesDir(null), name)
}
