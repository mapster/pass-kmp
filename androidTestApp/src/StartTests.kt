package no.rosbach.pass.test

import android.content.ClipboardManager
import android.os.Process
import no.rosbach.pass.app.AppPaths
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

/** From the first start until the setup asks for the address of the store. */
private fun TestPhone.setUpUntilAddress() {
    openApp()
    screen.tap("Use this YubiKey")
    screen.waitFor("Address")
    screen.screenshot("setup-remote")
}

/** From there until the PIN is asked for, to log in to the test server. */
private fun TestPhone.cloneUntilPin() {
    screen.fill("Address", storeUrl)
    screen.tap("Clone")
    // The server isn't known yet.
    screen.tap("Trust")
    screen.waitFor("YubiKey PIN")
}

/** From the first start until the entries show. The app has the PIN then, and remembers it. */
fun TestPhone.setUp() {
    setUpUntilAddress()
    cloneUntilPin()
    finishSetUp()
}

/** From when the PIN is asked for. */
private fun TestPhone.finishSetUp() {
    screen.screenshot("setup-pin")
    screen.type(TestPhone.PIN)
    screen.enter()
    screen.waitFor("On this YubiKey")
    screen.screenshot("setup-keys")
    screen.tap("Trust these keys")
    screen.waitFor("Search")
}

fun TestPhone.`it sets up and shows an entry`() {
    setUp()
    screen.tap("example.com")
    screen.waitFor("personal/example.com")
    screen.tap("Unlock")
    screen.waitFor("alice")
    screen.screenshot("entry")
}

/**
 * With this app as Android's autofill service, which so hears of every field that anything could be filled in. Without
 * `ProtectedActivity`, that is each of these but the PIN field, whose semantics don't tell Android that it takes text.
 */
fun TestPhone.`nothing of ours is offered to autofill`() {
    val service = "${application.packageName}/${CountingAutofillService::class.java.name}"
    val _ = run("settings put secure autofill_service $service")
    val requests = CountingAutofillService.requests
    // The service hears of a form that isn't protected.
    open<FormActivity>()
    screen.tap("A password")
    waitUntil("a plain form is offered") { FormActivity::class.java.name in requests }

    fun tapUnoffered(field: String) {
        screen.tap(field)
        // The request for the plain form takes much less.
        Thread.sleep(2000)
        check(requests.all { it == FormActivity::class.java.name }) { "The field '$field' was offered: $requests" }
    }
    setUpUntilAddress()
    tapUnoffered("Address")
    cloneUntilPin()
    tapUnoffered("YubiKey PIN")
    finishSetUp()
    tapUnoffered("Search")
    // Its form takes the focus itself.
    tapUnoffered("New entry")
}

/** From the settings. Waits until the process is gone, and looks whether it stays so. */
private fun TestPhone.quit() {
    screen.scrollTo("Quit")
    screen.tap("Quit")
    waitUntil("the app has ended") { process() == null }
    Thread.sleep(2000)
    check(process() == null) { "The app was started again" }
    screen.isGone("Quit")
}

fun TestPhone.`Quit ends the app with the PIN and what was copied`() {
    setUp()
    screen.tap("example.com")
    screen.tap("Unlock")
    screen.waitFor("alice")
    screen.tap("Copy")
    waitUntil("it is copied") { hasCopy() }
    screen.tap("Settings")
    screen.scrollTo("The PIN is remembered.")

    quit()

    // Android only tells an app that is in front.
    open<FormActivity>()
    screen.tap("A password")
    waitUntil("the clipboard is empty") { !hasCopy() }
    openApp()
    screen.tap("example.com")
    screen.tap("Unlock")
    screen.waitFor("YubiKey PIN")
    screen.type(TestPhone.PIN)
    screen.enter()
    screen.waitFor("alice")
}

/** Always false while the app isn't in front. */
fun TestPhone.hasCopy(): Boolean =
    application.getSystemService(ClipboardManager::class.java).hasPrimaryClip()

fun TestPhone.`a start that failed is tried again after Quit`() {
    val settings = AppPaths(application.noBackupFilesDir.toPath().resolve("passkmp")).settings
    settings.createParentDirectories().writeText("{")
    openApp()
    quit()
    settings.deleteExisting()
    openApp()
    screen.waitFor("Use this YubiKey")
}

/** See `logFailuresWithoutMessages` in `phone`. In another process, which it ends. */
fun TestPhone.`a failure is logged without its message`() {
    for (kind in FailingActivity.Kind.entries) {
        val _ = run("logcat -c")
        open(FailingActivity.intent(application, kind))
        waitUntil("the failure is logged ($kind)") { "FailingActivity" in failures() }
        // It may write more. After the second failure in a row, Android keeps the process while it asks the user.
        Thread.sleep(2000)
        process("${application.packageName}:failing")?.let(Process::killProcess)
        waitUntil("the process has ended") { process("${application.packageName}:failing") == null }
        val log = failures()
        check("IllegalStateException" in log) { "$kind: the log doesn't say what failed:\n$log" }
        check(FailingActivity.MESSAGE !in run("logcat -d")) { "$kind: the log has the message:\n$log" }
    }
}

private fun TestPhone.failures(): String = run("logcat -d -s AndroidRuntime:E pass:E")
