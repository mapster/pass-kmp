package no.rosbach.pass.test

import android.content.ComponentName
import android.os.Process
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.phone.PhoneApplication
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Has a simulated YubiKey, with the key of the test server once that is on the phone, see [SimulatedKey]. A person can
 * hold it to the phone with [KeyStrips].
 */
class TestApplication : PhoneApplication() {
    val key: SimulatedKey by lazy { SimulatedKey(serverFile("key.asc")) }

    /** Where [Screen.screenshot] puts them. It is only there in a run that takes some. */
    val screenshots: File get() = serverFile("screenshots")

    /** While a self-test runs, that holds the key itself, and sees the screens as they are in the real app. */
    val selfTestMark: SelfTestMark get() = SelfTestMark(serverFile("self-test"))

    /** Not in a run that takes screenshots, which are black otherwise. */
    override val isScreenSecret: Boolean get() = !screenshots.isDirectory

    /** Which activities were asked about, by their full names, as Android had the autofill service look at them. */
    val filledActivities: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** These stand for other apps. */
    override fun isOurs(activity: ComponentName): Boolean {
        val _ = filledActivities.add(activity.className)
        return super.isOurs(activity) && activity.className !in OTHER_APPS
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(KeyStrips(key) { !selfTestMark.isSet() })
    }

    override fun createConnector(): CardConnector = key.connector

    /** One of the files that `PhoneServer` writes. */
    fun serverFile(name: String) = File(getExternalFilesDir(null), name)

    private companion object {
        val OTHER_APPS =
            listOf(FormActivity::class, NativeFormActivity::class, WebFormActivity::class).map { it.java.name }
    }
}

/**
 * Tells the app that a self-test runs, also when that is in another process. The [file] says which process that is, as
 * a run that was stopped can leave it behind. Then it counts for nothing, and is deleted by whoever finds it.
 */
class SelfTestMark(private val file: File) {
    /** For the process that calls this, until [clear] or its end. */
    fun set() = file.writeText(identityOf(Process.myPid()) ?: error("There is no /proc"))

    fun clear() {
        val _ = file.delete()
    }

    fun isSet(): Boolean {
        val identity = try {
            file.readText()
        } catch (_: IOException) {
            return false
        }
        val process = identity.substringBefore(' ').toIntOrNull()
        if (process != null && identityOf(process) == identity) return true
        clear()
        return false
    }

    /** As one that is left behind by a process whose number another has now. */
    fun leaveBehind() = file.writeText("${Process.myPid()} 0")

    /**
     * The number of [process] with when it was started, as numbers are used again, or null when it is gone. Android
     * shows an app only its own processes, and those of a self-test are.
     */
    private fun identityOf(process: Int): String? = try {
        // Its name is in brackets, and may have anything in it. When it was started is the 20th after that.
        val started = File("/proc/$process/stat").readText().substringAfterLast(") ").split(' ')[19]
        "$process $started"
    } catch (_: IOException) {
        null
    }
}
