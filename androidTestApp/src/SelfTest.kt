package no.rosbach.pass.test

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle

/**
 * Runs the self-test whose name is in the argument `test`, or gives the names of all of them with the argument `list`:
 * all in `tests`, those that [OutsideSelfTest] must run in `outside`, and in `two-parts` those that must be run with
 * the argument `before` first.
 * scripts/android-selftest.sh runs each in a process of its own, after erasing what the app has kept. With the argument
 * `screenshots`, [Screen.screenshot] takes some, and so the windows aren't kept secret.
 */
open class SelfTest : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        if (arguments.containsKey("list")) {
            fun names(tests: List<SelfTestFunction>) = tests.joinToString("\n") { it.name }
            return end(
                "tests" to names(selfTests),
                "outside" to names(selfTests.filter { it.isOutside }),
                "two-parts" to names(selfTests.filter { it.before != null }),
            )
        }
        val name = arguments.getString("test")
        val test = selfTests.find { it.name == name } ?: return end("failure" to "There is no test '$name'")
        val takesScreenshots = arguments.containsKey("screenshots")
        val phone = TestPhone(this, takesScreenshots)
        phone.application.selfTestMark.writeText("")
        try {
            if (!test.asksForNotifications) phone.allowNotifications()
            test.run(phone, isBefore = arguments.containsKey("before"))
            end("result" to "PASSED")
        } catch (e: Throwable) {
            try {
                phone.screen.screenshot("failed")
            } catch (another: Exception) {
                e.addSuppressed(another)
            }
            // The message is ours, and there is nothing secret on this phone.
            end("failure" to e.stackTraceToString())
        }
    }

    private fun end(vararg results: Pair<String, String>) {
        val _ = (targetContext.applicationContext as TestApplication).selfTestMark.delete()
        finish(Activity.RESULT_OK, Bundle().apply { for ([key, value] in results) putString(key, value) })
    }
}

/** The same in a process of its own, beside that of the app. The test goes on when the app ends. */
class OutsideSelfTest : SelfTest()
