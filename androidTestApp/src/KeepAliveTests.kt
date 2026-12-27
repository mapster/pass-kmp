package no.rosbach.pass.test

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.view.Surface
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.HiddenBy
import no.rosbach.pass.core.throwIfError
import java.io.File
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeText

/** Before the first start. */
private fun TestPhone.writeSettings(json: String) {
    val paths = AppPaths(application.noBackupFilesDir.toPath().resolve("passkmp"))
    paths.settings.createParentDirectories().writeText(json)
}

/** The titles of the notifications of the app. */
private fun TestPhone.notices(): List<String> = application.getSystemService(NotificationManager::class.java)
    .activeNotifications.map { it.notification.extras.getString("android.title").orEmpty() }

/** Leaves the app, by the home button. */
private fun TestPhone.leave() {
    screen.home()
    screen.isGone("Settings")
}

private fun TestPhone.unlock() {
    screen.tap("example.com")
    screen.tap("Unlock")
}

private fun TestPhone.enterPin() {
    screen.waitFor("YubiKey PIN")
    screen.type(TestPhone.PIN)
    screen.enter()
    screen.waitFor("alice")
}

/** Also of the question for the permission, which this test answers as a user does. */
fun TestPhone.`swiping the notification away forgets the PIN`() {
    setUp()
    screen.tap("Allow")
    waitUntil("the notification is there") { notices() == listOf(PIN_NOTICE) }
    leave()
    val _ = run(SHOW_NOTIFICATIONS)
    screen.waitFor("Swipe away to forget it.")
    screen.screenshot("notification")
    screen.swipe(PIN_NOTICE)
    waitUntil("the notification is gone") { notices().isEmpty() }
    val _ = run(HIDE_NOTIFICATIONS)

    openApp()
    unlock()
    enterPin()
    // Its button does the same.
    waitUntil("the notification is there again") { notices() == listOf(PIN_NOTICE) }
    val _ = run(SHOW_NOTIFICATIONS)
    screen.waitFor(PIN_NOTICE)
    screen.tap("Forget PIN")
    waitUntil("the notification is gone again") { notices().isEmpty() }
    val _ = run(HIDE_NOTIFICATIONS)
    screen.tap("Settings")
    screen.scrollTo("The PIN isn't remembered.")
}

fun TestPhone.`a copied password is gone from the clipboard after the time with the app in the background`() {
    writeSettings("""{"clipboardSeconds":10}""")
    setUp()
    unlock()
    screen.waitFor("alice")
    screen.tap("Copy")
    val copied = System.nanoTime()
    waitUntil("it is copied") { hasCopy() }
    leave()
    check(System.nanoTime() - copied < 9_000_000_000) { "It took too long to leave the app" }

    Thread.sleep(11_000)

    // Android only tells an app that is in front.
    open<FormActivity>()
    screen.tap("A password")
    Thread.sleep(500)
    check(!hasCopy()) { "The clipboard still has something" }
}

/** What the app itself sees. Only something else than its own copy stays. */
fun TestPhone.`a text from elsewhere stays on the clipboard while the app can see it`() {
    openApp()
    screen.waitFor("Use this YubiKey")
    val clipboard = application.getSystemService(ClipboardManager::class.java)
    val secrets = checkNotNull(application.phone.secrets.value)
    fun text() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    fun copy() {
        val _ = secrets.copy("secret".toCharArray(), secret = true).throwIfError()
        check(text() == "secret")
    }

    copy()
    clipboard.setPrimaryClip(ClipData.newPlainText(null, "from elsewhere"))
    secrets.clearNow()
    check(text() == "from elsewhere") { "It was cleared" }
    copy()
    secrets.clearNow()
    check(!clipboard.hasPrimaryClip()) { "It wasn't cleared" }
}

fun TestPhone.`leaving the app locks the entry and turning the phone does not`() {
    setUp()
    unlock()
    screen.waitFor("alice")
    screen.turn(Surface.ROTATION_90)
    try {
        Thread.sleep(2000)
        screen.waitFor("alice")
    } finally {
        screen.turn(Surface.ROTATION_0)
    }
    Thread.sleep(2000)
    screen.waitFor("alice")

    leave()
    // Android can take a while to stop what can't be seen any more.
    waitUntil("the entry is locked") { application.phone.main.value?.browser?.state?.value?.entry == null }
    openApp()
    screen.waitFor("Unlock")
    screen.isGone("alice")
    // The PIN is still remembered.
    screen.tap("Unlock")
    screen.waitFor("alice")
}

/**
 * In the settings of Android, where the app isn't in front. Only those of this kind, as Android ends the app when all
 * are blocked, and the PIN is gone with it.
 */
fun TestPhone.`the app hears that its notification is blocked`() {
    setUp()
    waitUntil("the notification is there") { notices() == listOf(PIN_NOTICE) }
    val canShowPin = checkNotNull(application.phone.app.card.phone).canShowPin
    check(canShowPin.value)
    application.phone.app.card.phone?.onAllow(HiddenBy.NOTIFICATIONS)
    screen.waitFor("PIN and passwords")
    screen.screenshot("notification-settings")
    screen.tap("Show notifications")
    waitUntil("the app knows") { !canShowPin.value }
    check(application.phone.app.card.pinCached.value) { "It is only idle for too long after a while" }

    openApp()
    screen.waitFor("Search")
    screen.hideKeyboard()
    screen.tap("Settings")
    screen.scrollTo("Allow notifications to have the PIN remembered until you swipe it away.")
}

/** The encryption subkey of the test key expires in less than a year. The app knows that before it may tell. */
fun TestPhone.`a key that expires soon is told about once notifications are allowed`() {
    writeSettings("""{"expiryWarningDays":365}""")
    setUp()
    screen.tap("Allow")
    waitUntil("it is told about") { notices().toSet() == setOf(PIN_NOTICE, "Check the keys of the store") }
}

/** "Restricted" in Android's settings for the battery use of the app. */
fun TestPhone.`the settings say when restricted battery use hides the PIN`() {
    val missing = "Allow background usage of the battery to have the PIN remembered until you swipe it away."
    setUp()
    waitUntil("the notification is there") { notices() == listOf(PIN_NOTICE) }
    fun allow(mode: String) {
        leave()
        // Only once Android has stopped the activity, the app looks again when it is back.
        Thread.sleep(3000)
        val _ = run("cmd appops set ${application.packageName} RUN_ANY_IN_BACKGROUND $mode")
        openApp()
    }
    try {
        allow("ignore")
        screen.waitFor("Search")
        screen.hideKeyboard()
        screen.tap("Settings")
        screen.scrollTo(missing)
        screen.screenshot("restricted")
        screen.scrollTo("Open app settings")
        screen.tap("Open app settings")
        screen.isGone("Search")
        screen.screenshot("restricted-settings")
    } finally {
        allow("allow")
    }
    screen.isGone(missing)
}

fun TestPhone.`a draft is still there after five minutes in the background`() {
    setUp()
    screen.hideKeyboard()
    screen.tap("Settings")
    screen.scrollTo("Forget PIN")
    screen.screenshot("settings")
    screen.tap("Forget PIN")
    waitUntil("nothing keeps the app") { notices().isEmpty() }
    leave()
    // Without a draft, Android ends it, so that this shows something.
    endInBackground()
    waitUntil("the app has ended") { process() == null }

    openApp()
    screen.waitFor("Search")
    beginDraft()
    waitUntil("the notification is there") { notices() == listOf("Unsaved password") }
    val process = checkNotNull(process())
    leave()
    repeat(5) {
        endInBackground()
        Thread.sleep(60_000)
        check(process() == process) { "The app ended after ${it + 1} minutes" }
    }
    endInBackground()
    // As the notification does.
    val _ = run(SHOW_NOTIFICATIONS)
    screen.tap("Unsaved password")
    screen.waitFor("personal/example.org")
    check(process() == process) { "The app was started anew" }
}

private fun TestPhone.beginDraft() {
    screen.hideKeyboard()
    screen.tap("New entry")
    screen.hideKeyboard()
    screen.fill("Name", "personal/example.org")
}

/** What Android does with an app that isn't used, when it needs the memory. */
private fun TestPhone.endInBackground() {
    val _ = run("am set-inactive ${application.packageName} true")
    Thread.sleep(1000)
    val _ = run("am kill ${application.packageName}")
    Thread.sleep(1000)
}

private val TestPhone.stopped: File get() = application.serverFile("stopped")

/** The first part of the next one. It ends all processes of the app, this one too. */
fun TestPhone.stopWithSomethingToLose() {
    setUp()
    beginDraft()
    waitUntil("the notification is there") { notices() == listOf(PIN_NOTICE) }
    stopped.writeText("")
    val _ = run("am force-stop ${application.packageName}")
    error("The app wasn't stopped")
}

fun TestPhone.`after am force-stop the app starts without a PIN or a draft or a notification`() {
    check(stopped.exists()) { "The first part didn't get as far as stopping the app" }
    openApp()
    screen.waitFor("Search")
    Thread.sleep(2000)
    check(notices().isEmpty()) { "There are notifications: ${notices()}" }
    screen.isGone("personal/example.org")
    unlock()
    screen.waitFor("YubiKey PIN")
}

private const val PIN_NOTICE = "YubiKey PIN remembered"
private const val SHOW_NOTIFICATIONS = "cmd statusbar expand-notifications"
private const val HIDE_NOTIFICATIONS = "cmd statusbar collapse"
