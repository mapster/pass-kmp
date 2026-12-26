package no.rosbach.pass.test

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import no.rosbach.pass.phone.MainActivity

/** The phone that a self-test runs on, with the app as it is after it was installed. */
class TestPhone(private val instrumentation: Instrumentation, takesScreenshots: Boolean) {
    val application = instrumentation.targetContext.applicationContext as TestApplication

    val screen = Screen(instrumentation.uiAutomation, takesScreenshots.takeIf { it }?.let {
        application.serverFile("screenshots")
    })

    /** The address of the store on the test server. */
    val storeUrl: String get() = application.serverFile("url").readText()

    /** Runs [command] as adb does, without a shell to read it, and returns its output. */
    fun run(command: String): String {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().decodeToString() }
    }

    /** Opens the app, as from the launcher. */
    fun openApp() = open<MainActivity>()

    inline fun <reified A : Activity> open() = open(Intent(application, A::class.java))

    fun open(intent: Intent) = (application as Context).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /** Waits until [condition] holds, which [what] describes. */
    fun waitUntil(what: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + WAITING_MILLIS
        while (!condition()) {
            if (SystemClock.uptimeMillis() > end) error("Waited in vain until $what")
            Thread.sleep(PAUSE_MILLIS)
        }
    }

    companion object {
        /** The PIN of the simulated card. */
        const val PIN = "123456"
    }
}

/** How long to wait for anything. */
internal const val WAITING_MILLIS = 15_000L
internal const val PAUSE_MILLIS = 100L
