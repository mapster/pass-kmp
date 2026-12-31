package no.rosbach.pass.test

import android.content.ClipboardManager
import android.os.Process
import android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.phone.MainActivity
import no.rosbach.pass.phone.fill.FillActivity
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

/** From the first start until the setup asks for the address of the store. */
fun TestPhone.setUpUntilAddress() {
    openApp()
    screen.waitFor("Use this YubiKey")
    screen.screenshot("setup-card")
    screen.tap("Use this YubiKey")
    screen.waitFor(TestPhone.HOLD_KEY)
    screen.screenshot("setup-hold")
    tapKey("Address")
    screen.screenshot("setup-remote")
}

/** From there until the PIN is asked for, to log in to the test server. */
fun TestPhone.cloneUntilPin(url: String = storeUrl) {
    screen.fill("Address", url)
    screen.tap("Clone")
    // The server isn't known yet.
    screen.waitFor("Trust")
    screen.screenshot("setup-host")
    screen.tap("Trust")
    screen.waitFor("Use the keyboard")
}

/** From the first start until the entries show. The app has the PIN then, and remembers it. */
fun TestPhone.setUp(pin: String = TestPhone.PIN) {
    setUpUntilAddress()
    cloneUntilPin()
    screen.screenshot("setup-pin")
    typePin(pin)
    finishSetUp()
}

/** From when the PIN has been typed. */
fun TestPhone.finishSetUp() {
    tapKey("On this YubiKey")
    screen.screenshot("setup-keys")
    screen.tap("Trust these keys")
    screen.waitFor("Search")
    // Android keeps what an earlier test copied.
    application.getSystemService(ClipboardManager::class.java).clearPrimaryClip()
}

/** Opens the entry, from the list, and starts to unlock it. */
fun TestPhone.unlock() {
    screen.tap("example.com")
    screen.waitFor("personal/example.com")
    screen.tap("Unlock")
}

/** From an entry, or something else that has taken the place of the list. */
fun TestPhone.goToSettings() {
    screen.tap("← Back")
    screen.tap("Settings")
}

fun TestPhone.`it sets up and shows an entry`() {
    setUp()
    unlock()
    tapKey("alice")
    screen.screenshot("entry")
}

/**
 * This app is Android's autofill service, which so hears of every field that anything could be filled in. Without
 * `ProtectedActivity`, that is each of these but the PIN field, whose semantics don't tell Android that it takes text.
 */
fun TestPhone.`nothing of ours is offered to autofill`() {
    fillOtherApps()
    val requests = application.filledActivities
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
    // The pad has no field.
    screen.tap("Use the keyboard")
    tapUnoffered("YubiKey PIN")
    screen.type(TestPhone.PIN)
    screen.enter()
    finishSetUp()
    tapUnoffered("Search")
    screen.hideKeyboard()
    // Its form takes the focus itself.
    tapUnoffered("New entry")
}

/** They can hold secrets such as recovery codes, and Android tells the keyboard only what the field has it say. */
fun TestPhone.`the keyboard is asked not to learn the other lines of an entry`() {
    setUp()
    screen.tap("New entry")
    screen.waitForKeyboard()
    fun options(): Int {
        val options = Regex("imeOptions=0x([0-9a-f]+)").findAll(run("dumpsys input_method"))
        return checkNotNull(options.lastOrNull()) { "Android doesn't say" }.groupValues[1].toInt(16)
    }
    waitUntil("the keyboard is for the name") { options() and IME_FLAG_NO_PERSONALIZED_LEARNING == 0 }
    screen.hideKeyboard()
    screen.scrollTo("Other lines")
    screen.tap("Other lines")
    screen.waitForKeyboard()
    waitUntil("the keyboard is asked not to learn") { options() and IME_FLAG_NO_PERSONALIZED_LEARNING != 0 }
}

fun TestPhone.`other apps can draw over nothing of ours`() {
    fun checkWindow(activity: String) {
        val windows = run("dumpsys window windows").split(Regex("\n  Window #")).filter { "$activity}" in it }
        check(windows.isNotEmpty()) { "There is no window of $activity" }
        check(windows.all { "HIDE_NON_SYSTEM_OVERLAY_WINDOWS" in it }) { "Others can draw over $activity" }
    }
    setUpToFill()
    openApp()
    screen.waitFor("Settings")
    checkWindow(MainActivity::class.java.name)
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, SEARCH)
    chooseEntry()
    screen.waitFor(TestPhone.HOLD_KEY)
    checkWindow(FillActivity::class.java.name)
}

/** From the settings. Waits until the process is gone, and looks whether it stays so. */
fun TestPhone.quit() {
    screen.scrollTo("Quit")
    screen.tap("Quit")
    waitUntil("the app has ended") { process() == null }
    Thread.sleep(2000)
    check(process() == null) { "The app was started again" }
    screen.isGone("Quit")
}

fun TestPhone.`Quit ends the app with the PIN and what was copied`() {
    setUp()
    unlock()
    tapKey("alice")
    screen.tap("Copy")
    waitUntil("it is copied") { hasCopy() }
    goToSettings()
    screen.scrollTo("The PIN is remembered.")

    quit()

    // Android only tells an app that is in front.
    open<FormActivity>()
    screen.tap("A password")
    waitUntil("the clipboard is empty") { !hasCopy() }
    openApp()
    unlock()
    typePin()
    tapKey("alice")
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
