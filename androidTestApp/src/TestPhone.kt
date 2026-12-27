package no.rosbach.pass.test

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import no.rosbach.pass.phone.MainActivity

/** The phone that a self-test runs on, with the app as it is after it was installed. */
class TestPhone(private val instrumentation: Instrumentation, takesScreenshots: Boolean) {
    val application = instrumentation.targetContext.applicationContext as TestApplication

    val screen = Screen(
        instrumentation.uiAutomation,
        application.screenshots.takeIf { takesScreenshots }?.also { check(it.isDirectory || it.mkdirs()) },
    )

    /** The address of the store on the test server. */
    val storeUrl: String get() = application.serverFile("url").readText()

    /** Runs [command] as adb does, without a shell to read it, and returns its output. */
    fun run(command: String): String {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().decodeToString() }
    }

    /** As the user does when the app asks. */
    fun allowNotifications() {
        val _ = run("pm grant ${application.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        check(application.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PERMISSION_GRANTED)
    }

    /** The number of the process [name] of the app, by default that with its screens, or null when there is none. */
    fun process(name: String = application.packageName): Int? =
        run("pidof $name").trim().ifEmpty { return null }.substringBefore(' ').toInt()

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
