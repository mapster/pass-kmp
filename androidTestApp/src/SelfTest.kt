package no.rosbach.pass.test

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle

/**
 * Runs the self-test whose name is in the argument `test`, or gives the names of all of them with the argument `list`.
 * scripts/android-selftest.sh runs each in a process of its own, after erasing what the app has kept. With the argument
 * `screenshots`, [Screen.screenshot] takes some, and so the windows aren't kept secret.
 */
class SelfTest : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        if (arguments.containsKey("list")) return end("tests", selfTests.joinToString("\n") { it.name })
        val name = arguments.getString("test")
        val test = selfTests.find { it.name == name } ?: return end("failure", "There is no test '$name'")
        val takesScreenshots = arguments.containsKey("screenshots")
        val phone = TestPhone(this, takesScreenshots)
        phone.application.isScreenSecret = !takesScreenshots
        try {
            test.run(phone)
            end("result", "PASSED")
        } catch (e: Throwable) {
            phone.screen.screenshot("failed")
            // The message is ours, and there is nothing secret on this phone.
            end("failure", e.stackTraceToString())
        }
    }

    private fun end(key: String, value: String) =
        finish(Activity.RESULT_OK, Bundle().apply { putString(key, value) })
}
