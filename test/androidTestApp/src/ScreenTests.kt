package no.rosbach.pass.test

import android.content.ClipboardManager
import android.view.Surface
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.AppState
import no.rosbach.pass.core.throwIfError
import java.io.File

private const val EXAMPLE = "personal/example.com"
private const val COPY_EXAMPLE = "Copy the password of $EXAMPLE"

/**
 * The way that a password goes, from the first start until the change is on the server. The others have the same server,
 * and so this changes an entry that none of them needs.
 */
fun TestPhone.`an entry is found and copied with one tap and edited and pushed`() {
    val name = "client-a/vpn"
    setUp()
    screen.screenshot("list")
    screen.fill("Search", "client")
    screen.isGone("wiki.example")
    screen.screenshot("list-search")
    screen.tap("Copy the password of $name")
    screen.waitFor(TestPhone.HOLD_KEY)
    screen.screenshot("list-hold")
    tapKey { waitUntil("it is copied") { hasCopy() } }
    screen.screenshot("list-copied")
    val clipboard = application.getSystemService(ClipboardManager::class.java)
    check(clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "pw-$name") { "Something else was copied" }

    screen.tap("vpn")
    screen.waitFor(name)
    screen.tap("Unlock")
    screen.waitFor(TestPhone.HOLD_KEY)
    screen.screenshot("entry-hold")
    tapKey("alice")
    screen.screenshot("entry-open")
    screen.scrollTo("Edit")
    screen.tap("Edit")
    screen.waitFor("Edit $name")
    screen.screenshot("edit")
    screen.scrollTo("Generate")
    screen.tap("Generate")
    screen.waitFor("Close generator")
    screen.screenshot("edit-generator")
    screen.tap("Close generator")
    screen.fill("Login", "alice2")
    screen.tap("Save")
    // Without the key, as saving only encrypts. The entry is locked then.
    screen.waitFor("Unlock")
    screen.waitFor(name)
    screen.screenshot("edit-saved")
    screen.back()

    screen.tap("Details")
    screen.waitFor("Sync now")
    screen.waitFor("1 commit not pushed yet")
    screen.screenshot("sync")
    screen.tap("Sync now")
    tapKey("Synced just now")
    screen.isGone("1 commit not pushed yet")
    screen.screenshot("sync-done")
    check(isAllPushed()) { "The server doesn't have the change" }

    screen.back()
    screen.tap("vpn")
    screen.tap("Unlock")
    tapKey("alice2")
}

fun TestPhone.`a key that is gone too soon is asked for again`() {
    setUp()
    unlock()
    screen.waitFor(TestPhone.HOLD_KEY)
    move(SimulatedKey.Move.HOLD_TOO_SHORTLY)
    screen.waitFor("The YubiKey was gone too soon. Hold it a little longer.")
    screen.screenshot("hold-longer")
    screen.isGone("alice")
    move(SimulatedKey.Move.HOLD)
    screen.waitFor("alice")
    move(SimulatedKey.Move.TAKE_AWAY)

    // The button of the phone stops waiting for it.
    screen.back()
    screen.tap(COPY_EXAMPLE)
    screen.waitFor(TestPhone.HOLD_KEY)
    screen.back()
    screen.isGone(TestPhone.HOLD_KEY)
    screen.waitFor("Search")
}

fun TestPhone.`a wrong PIN keeps the pad and says how many tries are left`() {
    setUp()
    application.phone.app.card.clearPin()
    unlock()
    screen.waitFor("No digits typed")
    for (digit in "111111") screen.tap("$digit")
    screen.waitFor("6 digits typed")
    screen.screenshot("pin-typed")
    screen.tap("OK")
    screen.waitFor(TestPhone.HOLD_KEY)
    move(SimulatedKey.Move.HOLD)
    screen.waitFor("No digits typed")
    screen.waitFor("Wrong PIN. 2 attempts left.")
    screen.screenshot("pin-wrong")
    typePin()
    screen.waitFor("alice")
}

/** In the setup, where the key stays at the phone meanwhile. The server lets the user take that long. */
fun TestPhone.`a wrong PIN for the clone is asked for again and the clone goes on`() {
    setUpUntilAddress()
    cloneUntilPin()
    // The button of the phone stops it, and then it begins anew.
    screen.back()
    screen.isGone("Use the keyboard")
    screen.tap("Clone")
    typePin("111111")
    screen.waitFor(TestPhone.HOLD_KEY)
    move(SimulatedKey.Move.HOLD)
    screen.waitFor("Wrong PIN. 2 attempts left.")
    screen.waitFor("No digits typed")
    screen.screenshot("setup-pin-wrong")
    typePin()
    screen.waitFor("On this YubiKey")
    move(SimulatedKey.Move.TAKE_AWAY)
}

/** Every other screen, for its picture, and that the button of the phone leaves each. */
fun TestPhone.`the back button of the phone leaves every screen`() {
    setUp()
    screen.tap("Settings")
    screen.waitFor("← Back")
    screen.screenshot("settings-top")
    screen.scrollTo("Store health")
    screen.screenshot("settings-middle")
    screen.tap("Store health")
    screen.waitFor("Scan again")
    screen.screenshot("health")
    screen.back()
    screen.scrollTo("Licences")
    screen.screenshot("settings-about")
    screen.tap("Licences")
    screen.waitFor("This app contains the work of others:")
    screen.scrollTo("yubikit-android")
    screen.screenshot("licences")
    screen.back()
    screen.scrollTo("Quit")
    screen.screenshot("settings-end")
    screen.back()
    screen.waitFor("Search")

    screen.tap("New entry")
    screen.waitFor("Name")
    // Above the keyboard.
    screen.screenshot("new-keyboard")
    screen.hideKeyboard()
    screen.fill("Name", "personal/example.org")
    screen.screenshot("new")
    screen.back()
    screen.waitFor("Discard your changes?")
    screen.screenshot("new-question")
    screen.back()
    screen.isGone("Discard your changes?")
    screen.back()
    screen.tap("Discard")
    screen.waitFor("Search")

    screen.tap("example.com")
    screen.waitFor("Unlock")
    screen.screenshot("entry-locked")
    for (question in listOf("Rename", "Delete")) {
        screen.scrollTo(question)
        screen.tap(question)
        screen.waitFor("Cancel")
        screen.screenshot("entry-${question.lowercase()}")
        // The other one has no field.
        if (question == "Rename") screen.hideKeyboard()
        screen.back()
        screen.isGone("Cancel")
    }
    screen.back()
    screen.waitFor("Search")

    application.phone.app.card.clearPin()
    screen.tap(COPY_EXAMPLE)
    screen.tap("Use the keyboard")
    screen.waitFor("YubiKey PIN")
    screen.screenshot("pin-keyboard")
    screen.hideKeyboard()
    screen.back()
    screen.isGone("YubiKey PIN")
    screen.back()
    // There was nothing left to go back from.
    screen.isGone("Search")
}

fun TestPhone.`what is typed stays when the phone is turned`() {
    setUp()
    screen.tap("New entry")
    screen.fill("Name", "personal/example.org")
    screen.fill("Login", "bob")
    screen.hideKeyboard()
    screen.turn(Surface.ROTATION_90)
    try {
        // It isn't high enough for the list beside it.
        screen.waitFor("personal/example.org")
        screen.waitFor("← Back")
        screen.isGone("Search")
        screen.screenshot("landscape")
        screen.tap("personal/example.org")
        screen.waitForKeyboard()
        screen.screenshot("landscape-keyboard")
        screen.waitFor("personal/example.org")
        screen.hideKeyboard()
    } finally {
        screen.turn(Surface.ROTATION_0)
    }
    screen.isGone("Search")
    screen.waitFor("personal/example.org")
    screen.scrollTo("bob")
}

/** With the phone turned: the list, an entry, and the PIN, with and without the keyboard. */
fun TestPhone.`a turned phone has room for the PIN pad and for what is typed`() {
    setUp()
    application.phone.app.card.clearPin()
    screen.turn(Surface.ROTATION_90)
    try {
        screen.waitFor("Details")
        screen.screenshot("landscape-list")
        screen.tap("Search")
        screen.waitForKeyboard()
        screen.type("example.c")
        screen.isGone("wiki.example")
        screen.screenshot("landscape-search")
        screen.hideKeyboard()
        screen.tap("example.com")
        screen.scrollTo("Unlock")
        screen.screenshot("landscape-entry")
        screen.tap("Unlock")
        screen.waitFor("No digits typed")
        screen.screenshot("landscape-pin")
        for (digit in TestPhone.PIN) {
            screen.scrollTo("$digit")
            screen.tap("$digit")
        }
        screen.scrollTo("Use the keyboard")
        screen.tap("Use the keyboard")
        screen.waitForKeyboard()
        screen.type(TestPhone.PIN)
        screen.screenshot("landscape-pin-keyboard")
        screen.enter()
        tapKey("alice")
    } finally {
        screen.turn(Surface.ROTATION_0)
    }
}

/** What is typed on the pad is nowhere else, so it would be gone if Android made the screen anew. */
fun TestPhone.`the app follows the theme and sizes and language of the phone and loses nothing`() {
    setUp()
    application.phone.app.card.clearPin()
    unlock()
    for (digit in "12") screen.tap("$digit")
    screen.waitFor("2 digits typed")
    val before = screen.placeOf("Use the keyboard")
    val delete = screen.placeOf("Delete")
    val ok = screen.placeOf("OK")
    val [night, letters] = "cmd uimode night" to "settings put system font_scale"
    val wasNight = "yes" in run(night)
    val language = "cmd locale set-app-locales ${application.packageName} --user current --locales"
    try {
        val _ = run("$night ${if (wasNight) "no" else "yes"}")
        Thread.sleep(2000)
        screen.waitFor("2 digits typed")
        screen.screenshot("other-theme")
        val _ = run("$letters 1.5")
        waitUntil("the letters are larger") { screen.placeOf("Use the keyboard").width() > before.width() * 1.2 }
        screen.waitFor("2 digits typed")
        val _ = run("$letters 1.0")
        waitUntil("they are as before") { screen.placeOf("Use the keyboard").width() == before.width() }
        val _ = run("wm density ${application.resources.displayMetrics.densityDpi * 3 / 4}")
        waitUntil("everything is smaller") { screen.placeOf("Use the keyboard").width() < before.width() * 0.9 }
        screen.waitFor("2 digits typed")
        val _ = run("wm density reset")
        waitUntil("it is as before") { screen.placeOf("Use the keyboard").width() == before.width() }
        // It is written from right to left, but the pad isn't.
        val _ = run("$language ar")
        Thread.sleep(2000)
        screen.waitFor("2 digits typed")
        check(screen.placeOf("Delete") == delete && screen.placeOf("OK") == ok) { "The pad has other places" }
        screen.screenshot("other-language")
        screen.back()
        waitUntil("the sides are swapped") { screen.placeOf("← Back").left > delete.right }
    } finally {
        val _ = run("$language ")
        val _ = run("wm density reset")
        val _ = run("$letters 1.0")
        val _ = run("$night ${if (wasNight) "yes" else "no"}")
    }
    waitUntil("the sides are as before") { screen.placeOf("← Back").left < delete.left }
}

/** On a screen with as much room as that of a tablet, where the settings can be reached from the form. */
fun TestPhone.`Quit from the settings asks about a changed draft first`() {
    setUp()
    screen.tap("New entry")
    screen.fill("Name", "personal/example.org")
    screen.hideKeyboard()
    // 1080 pixels are 864 dp then.
    val _ = run("wm density 200")
    try {
        screen.tap("Settings")
        screen.waitFor("Discard your changes?")
        screen.screenshot("tablet-question")
        screen.tap("Keep editing")
        screen.waitFor("personal/example.org")
        screen.tap("Settings")
        screen.tap("Discard")
        quit()
    } finally {
        val _ = run("wm density reset")
    }
}

fun TestPhone.`after Android ended the app the same entry shows and is locked`() {
    setUp()
    screen.tap("Settings")
    screen.scrollTo("Forget PIN")
    screen.tap("Forget PIN")
    waitUntil("nothing keeps the app") { notices().isEmpty() }
    screen.tap("← Back")
    screen.tap("example.com")
    screen.waitFor("Unlock")
    leave()
    endInBackground()
    waitUntil("the app has ended") { process() == null }

    openApp()
    screen.waitFor(EXAMPLE)
    screen.waitFor("Unlock")
    screen.isGone("Search")
    screen.isGone("alice")
    screen.back()
    screen.waitFor("Search")
}

/** The computer that runs the virtual phone has this address there. Android sees it as one of the local network. */
fun TestPhone.`the local network is asked for when the store is there`() {
    setUpUntilAddress()
    screen.fill("Address", storeUrl.replace("127.0.0.1", "10.0.2.2"))
    screen.tap("Clone")
    screen.waitFor("Don’t allow")
    screen.screenshot("local-network")
    screen.tap("Don’t allow")
    val refused = "Android doesn't let this app reach your local network. Allow \"Nearby devices\" in the settings."
    screen.waitFor(refused)
    screen.screenshot("local-network-refused")
    screen.tap("Clone")
    screen.tap("Allow")
    screen.tap("Trust")
    typePin()
    finishSetUp()
}

/** With the file picker of Android. The file has a secret key, which the app doesn't take. */
fun TestPhone.`a key file is chosen with the picker and its copy is deleted`() {
    setUp()
    val picked = "chosen.asc"
    val _ = run("cp ${application.serverFile("key.asc")} /sdcard/Download/$picked")
    // Or Android wouldn't list it for a while.
    val _ = run("content call --uri content://media --method scan_file --arg /sdcard/Download/$picked")
    // Someone whose key the store doesn't have.
    val store = application.noBackupFilesDir.walkTopDown().first { it.name == ".gpg-id" }
    store.appendText("someone@example.invalid\n")
    val _ = runBlocking { (application.phone.state.value as AppState.Ready).store.refresh() }.throwIfError()
    screen.tap("Import key…")
    try {
        screen.tap("Show roots")
        screen.tap("Downloads")
        screen.waitFor(picked)
        screen.screenshot("picker")
        screen.tap(picked)
        waitUntil("it says that it has a secret key") { screen.texts().any { picked in it && "secret key" in it } }
        screen.screenshot("import-failed")
        val copies = application.cacheDir.resolve("chosen-keys").walkTopDown().filter { it.isFile }.toList()
        check(copies.isEmpty()) { "The copy is still there" }
    } finally {
        val _ = run("rm /sdcard/Download/$picked")
    }
}

/** The strip that the other self-tests hide, also after one of them was stopped before its end. */
fun TestPhone.`a person can hold the simulated key to the phone`() {
    application.selfTestMark.leaveBehind()
    openApp()
    screen.waitFor("TEST APP with a simulated key")
    screen.screenshot("strip")
    screen.tap("Use this YubiKey")
    screen.waitFor(TestPhone.HOLD_KEY)
    screen.tap("Too short")
    screen.waitFor("The YubiKey was gone too soon. Hold it a little longer.")
    screen.screenshot("strip-too-short")
    screen.tap("Hold key")
    screen.waitFor("Address")
    screen.tap("Address")
    screen.screenshot("strip-keyboard")
    screen.hideKeyboard()
    screen.tap("Take key away")
    screen.waitFor("Hold key")
}

/** Whether what was pushed last is what was committed last, as git keeps them. */
fun TestPhone.isAllPushed(): Boolean {
    fun commits(directory: String) = application.noBackupFilesDir.walkTopDown()
        .filter { it.isFile && it.parentFile?.path.orEmpty().endsWith("/.git/refs/$directory") }.map(File::readText)
        .toSet()
    val pushed = commits("remotes/origin")
    return pushed.size == 1 && pushed == commits("heads")
}
