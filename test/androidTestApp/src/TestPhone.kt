package no.rosbach.pass.test

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import no.rosbach.pass.phone.MainActivity
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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

    /** Has the app's process make [move] with the simulated key, and waits until that is done. */
    fun move(move: SimulatedKey.Move) {
        val isDone = CompletableFuture<Boolean>()
        val answer = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val _ = isDone.complete(resultCode == Activity.RESULT_OK)
            }
        }
        val intent = Intent(application, KeyMoveReceiver::class.java).setAction(move.name)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        application.sendOrderedBroadcast(intent, null, answer, null, Activity.RESULT_CANCELED, null, null)
        check(isDone.get(WAITING_MILLIS, TimeUnit.MILLISECONDS)) { "The key couldn't be moved: $move" }
    }

    /**
     * Holds the simulated key to the phone when the app asks for it, and takes it away once [result] is on the screen.
     */
    fun tapKey(result: String) = tapKey { screen.waitFor(result) }

    /** The same, once [waitForResult] returns. */
    fun tapKey(waitForResult: () -> Unit) {
        screen.waitFor(HOLD_KEY)
        move(SimulatedKey.Move.HOLD)
        waitForResult()
        move(SimulatedKey.Move.TAKE_AWAY)
    }

    /** Types the PIN on the pad, which must be there, or [pin] in its place. */
    fun typePin(pin: String = PIN) {
        screen.waitFor("Use the keyboard")
        for (digit in pin) screen.tap("$digit")
        screen.tap("OK")
    }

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

        const val HOLD_KEY = "Hold your YubiKey to the back of the phone, or plug it in."
    }
}

/** How long to wait for anything. */
internal const val WAITING_MILLIS = 15_000L
internal const val PAUSE_MILLIS = 100L
