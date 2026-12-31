package no.rosbach.pass.test

import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.text.NEW_PASSWORD
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.git.CommitIdentity
import no.rosbach.pass.git.GitStoreRepository
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.git.GitCredentialProvider
import no.rosbach.pass.phone.fill.FillActivity
import no.rosbach.pass.phone.fill.SaveActivity
import java.io.File

/** What a person types. It is searched for, so nothing else may have it. */
private const val TYPED = "typed-by-hand-7413"

/** Without hints, as many sites have them. */
private const val CHANGE_FIELDS = "<input name=currentPassword type=password placeholder='Old password'><br>" +
    "<input name=newPassword type=password placeholder='New one'><br>" +
    "<input name=confirmNewPassword type=password placeholder='Again'>"
internal const val SIGN_UP_FIELDS = "$USER_FIELD<br>" +
    "<input name=p1 type=password autocomplete=new-password placeholder='New one'><br>" +
    "<input name=p2 type=password autocomplete=new-password placeholder='Again'>"

private val WELCOME = "welcome" to page("<p>Welcome</p>")

internal fun form(fields: String) = page("<form action=welcome>$fields<br><button>Send</button></form>")

/** Each time another one, as the server keeps them. */
internal fun newName() = "client-b/new-${SystemClock.elapsedRealtime()}"

/** The password in the sheet, as the app has it. */
internal fun TestPhone.draftPassword(): String {
    waitUntil("there is a draft") { application.phone.newLogins.latest != null }
    return checkNotNull(application.phone.newLogins.latest).editor.password().concatToString()
        .also { check(it.length > 10) { "That is no password" } }
}

/** Whether Android asks if it should be saved, or updated when it was filled in and then changed. */
private fun TestPhone.isAskedToSave() = screen.texts().any { SAVE_QUESTION.matches(it) }

/** What there is, and then the name of the app. */
private val SAVE_QUESTION = Regex("(Save|Update) .*password.* pass test\\??", RegexOption.IGNORE_CASE)

/** Answers Android's question, whose button is [answer], and nothing that only looks like it. */
private fun TestPhone.agreeToSave(answer: String = "Save") {
    waitUntil("Android asks whether to save it") { isAskedToSave() }
    screen.screenshot("question-${answer.lowercase()}")
    screen.tap(answer)
    waitUntil("the question is gone") { !isAskedToSave() }
}

private fun TestPhone.checkNotAskedToSave() {
    // Android asks at once.
    repeat(30) {
        check(!isAskedToSave()) { "It asks to save what it has filled in: ${screen.texts()}" }
        Thread.sleep(PAUSE_MILLIS)
    }
}

internal val TestPhone.unpushed: Int? get() = application.phone.main.value?.syncState?.value?.unpushed

internal fun entryFile(store: File, name: String) = store.resolve("$name.gpg")

/** Clones the store as another device does, whose key is the same. It has the PIN from the app. */
internal fun TestPhone.anotherClone(directory: String): GitStoreRepository {
    val paths = AppPaths(application.noBackupFilesDir.toPath().resolve("passkmp"))
    val session = application.phone.app.card.session
    move(SimulatedKey.Move.HOLD)
    val clone = runBlocking {
        val identity = CardSshIdentity.read(session).throwIfError()
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(session, identity)).ok()
        }
        val access = GitAccess(credentials, KnownHosts(paths.knownHosts))
        val remote = RemoteUrl.parse(storeUrl).throwIfError()
        val target = application.cacheDir.resolve(directory).toPath()
        GitStoreRepository.clone(remote, target, CommitIdentity("test", "test@example.invalid"), access).throwIfError()
    }
    move(SimulatedKey.Move.TAKE_AWAY)
    return clone
}

/** Checks that [name] is on the server as it is in the app. */
internal fun TestPhone.checkInAnotherClone(name: String, directory: String = "another-clone") {
    val pushed = anotherClone(directory).use { entryFile(it.directory.toFile(), name) }
    check(pushed.isFile) { "The server doesn't have $name" }
    check(pushed.readBytes().contentEquals(entryFile(storeDirectory, name).readBytes())) { "It is another" }
}

/** Where the app has its copy of the store. */
internal val TestPhone.storeDirectory: File
    get() = AppPaths(application.noBackupFilesDir.toPath().resolve("passkmp")).store.toFile()

fun TestPhone.`a new account gets a password that is saved and pushed with the next tap`() {
    setUpToFill()
    val name = newName()
    withPages("login" to form(SIGN_UP_FIELDS), WELCOME) {
        takeSuggestion("Web user", NEW_PASSWORD) { screen.screenshot("new-suggestions") }
        screen.waitFor("Save and fill")
        screen.screenshot("new-login")
        val password = draftPassword()
        screen.fill("Name", name)
        screen.fill("User name", "carol")
        screen.tap("Save and fill")
        // All that is empty, and without the key.
        screen.waitFor("The page has carol and $password and $password")
        check(unpushed == 1) { "It isn't saved" }
        check(FillActivity::class.java.name !in application.filledActivities) { "The sheet was offered to autofill" }
        screen.hideKeyboardIfAny()
        screen.tap("Send")
        screen.waitFor("Welcome")
        checkNotAskedToSave()
    }
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, SEARCH)
    chooseEntry()
    tapKey(PASSWORD)
    waitUntil("the change is sent") { isAllPushed() }
    checkInAnotherClone(name)
}

/** Makes an entry with the password `made-here`, and fills it in once, so that it is remembered. Returns its name. */
private fun TestPhone.makeEntryOfForm(): String {
    val name = newName()
    openApp()
    screen.tap("New entry")
    screen.hideKeyboard()
    screen.fill("Name", name)
    screen.fill("Password", "made-here")
    screen.tap("Save")
    waitUntil("it is saved") { unpushed == 1 }
    screen.home()
    withPages("login" to page("<form>$USER_FIELD<br>$PASSWORD_FIELD</form>")) {
        takeSuggestion("Web user", SEARCH)
        screen.tap("Search")
        screen.type(name.substringAfter('/').dropLast(1))
        screen.hideKeyboard()
        screen.tap(name.substringAfter('/'))
        agree()
        tapKey("The page has nothing and made-here")
    }
    return name
}

fun TestPhone.`a changed password replaces the old one with one tap`() {
    setUpToFill()
    val name = makeEntryOfForm()
    withPages("change" to form(CHANGE_FIELDS), WELCOME) {
        takeSuggestion("New one", NEW_PASSWORD)
        screen.waitFor(name)
        screen.screenshot("change-password")
        val password = draftPassword()
        screen.tap("Update and fill")
        tapKey("The page has made-here and $password and $password")
        screen.hideKeyboardIfAny()
        screen.tap("Send")
        screen.waitFor("Welcome")
        checkNotAskedToSave()
    }
}

/** The site takes the second password, but still wants the old one from before the first. */
fun TestPhone.`after a site refused a new password the old one is still there for another try`() {
    setUpToFill()
    val name = makeEntryOfForm()
    val again = page("<p>Too long</p><form action=refused>$CHANGE_FIELDS<br><button>Send</button></form>")
    withPages("change" to again, "refused" to again) {
        fun change(choice: String?, old: String): String {
            takeSuggestion("New one", NEW_PASSWORD)
            screen.waitFor(name)
            if (choice == null) check(BEFORE !in screen.texts()) { "There is nothing to choose yet" }
            else screen.scrollTo(BEFORE)
            screen.screenshot("change-password-again")
            if (choice == NOW) screen.tap(NOW)
            val password = draftPassword()
            screen.scrollTo("Update and fill")
            screen.tap("Update and fill")
            tapKey("The page has $old and $password and $password")
            screen.hideKeyboardIfAny()
            screen.tap("Send")
            screen.waitFor("The page has nothing and nothing and nothing")
            return password
        }
        val _ = change(choice = null, old = "made-here")
        val second = change(BEFORE, old = "made-here")
        // The user knows that the site took that.
        val _ = change(NOW, old = second)
    }
}

private const val BEFORE = "The one from before"
private const val NOW = "The one that the entry has now"

fun TestPhone.`a typed login is saved after the question of Android`() {
    setUpToFill()
    openNativeForm()
    screen.tap(NativeFormActivity.USER)
    screen.typeAll("bob")
    screen.hideKeyboard()
    screen.tap(NativeFormActivity.PASSWORD)
    screen.typeAll(TYPED)
    screen.hideKeyboard()
    screen.tap(NativeFormActivity.LOG_IN)
    agreeToSave()
    screen.waitFor("User name")
    screen.waitFor("bob")
    screen.screenshot("save-login")
    check(TYPED !in screen.texts()) { "The password shows" }
    // None of its fields is one that Android asks anyone to fill in.
    for (field in listOf("User name", "Name", "Password")) {
        screen.tap(field)
        screen.hideKeyboard()
    }
    check(SaveActivity::class.java.name !in application.filledActivities) { "The sheet was offered to autofill" }
    val name = newName()
    screen.fill("Name", name)
    screen.tap("Save")
    waitUntil("it is saved") { unpushed == 1 }
    screen.isGone("User name")

    // It is offered from then on, and is what was typed.
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, name)
    tapKey(TYPED)
    screen.waitFor("bob")
    // What was filled in is no news, but one more letter is.
    screen.hideKeyboardIfAny()
    screen.tap(NativeFormActivity.LOG_IN)
    checkNotAskedToSave()
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, name)
    tapKey(TYPED)
    screen.hideKeyboardIfAny()
    screen.tap(TYPED)
    screen.typeAll("x")
    screen.hideKeyboard()
    screen.tap(NativeFormActivity.LOG_IN)
    agreeToSave("Update")
    // The name of that entry doesn't say whose it is, so the user has to choose it.
    screen.waitFor("User name")
    screen.screenshot("save-or-update")
    val typed = draftPassword()
    check(typed.length == TYPED.length + 1) { "It is not what was typed" }
    screen.scrollTo(name)
    screen.tap(name)
    screen.waitFor("This password is for the user bob.")
    screen.screenshot("save-update")
    screen.tap("Update")
    tapKey { screen.isGone("Update") }
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, name)
    tapKey(typed)
    screen.waitFor("bob")
}

fun TestPhone.`a typed login on two pages has the user name of the first`() {
    setUpToFill()
    withPages(
        "user" to page("<form action=password>$USER_FIELD<br><button>Next</button></form>"),
        "password" to form(PASSWORD_FIELD),
        WELCOME,
    ) {
        screen.tap("Web user")
        screen.typeAll("dave")
        screen.hideKeyboard()
        screen.tap("Next")
        screen.tap("Web password")
        screen.typeAll(TYPED)
        screen.hideKeyboard()
        screen.tap("Send")
        agreeToSave()
        screen.waitFor("dave")
        // Nothing is lost by accident.
        screen.back()
        screen.waitFor("Discard this login? It isn't saved.")
        screen.tap("Discard")
        screen.waitFor("Welcome")
        check(unpushed == 0) { "It was saved" }
    }
}

fun TestPhone.`the notification leads back to an unsaved login`() {
    setUpToFill(isPinForgotten = true)
    withPages("login" to form(SIGN_UP_FIELDS)) {
        takeSuggestion("Web user", NEW_PASSWORD)
        screen.waitFor("Save and fill")
        val password = draftPassword()
        screen.tap("Show")
        screen.waitFor(password)
        waitUntil("the notification is there") { notices() == listOf("Unsaved password") }
        screen.home()
        screen.isGone("Save and fill")
        val _ = run("cmd statusbar expand-notifications")
        screen.tap("Unsaved password")
        // From here, nothing is filled in.
        screen.waitFor("Show")
        check(password !in screen.texts()) { "It still shows" }
        check(draftPassword() == password) { "It is another one" }
        screen.screenshot("back-from-notification")
        val name = newName()
        screen.fill("Name", name)
        screen.tap("Save")
        waitUntil("it is saved") { unpushed == 1 }
        waitUntil("the notification is gone") { notices().isEmpty() }
    }
}

/** Leaves the sheet for a new password with the home button. With a [name], it was seen, and is to be saved as that. */
private fun TestPhone.leaveNewPassword(name: String?) = withPages("login" to form(SIGN_UP_FIELDS)) {
    takeSuggestion("Web user", NEW_PASSWORD)
    screen.waitFor("Save and fill")
    if (name != null) {
        screen.tap("Show")
        screen.fill("Name", name)
        screen.waitFor(name)
    }
    screen.home()
    screen.isGone("Save and fill")
}

fun TestPhone.`Quit asks about each login that is not saved and may be in use`() {
    setUpToFill()
    val [older, newer] = listOf("a", "b").map { newName() + it }
    leaveNewPassword(older)
    leaveNewPassword(newer)
    // It is the latest, but nobody has seen it.
    leaveNewPassword(name = null)
    waitUntil("the notification is there") { notices() == listOf("YubiKey PIN remembered") }
    val _ = run("cmd statusbar expand-notifications")
    screen.waitFor("Swipe away to forget it.\nA password isn't saved yet. Tap to open it.")
    screen.screenshot("notification-with-draft")
    val _ = run("cmd statusbar collapse")

    openApp()
    screen.tap("Settings")
    screen.scrollTo("Quit")
    screen.tap("Quit")
    screen.waitFor(newer)
    screen.screenshot("quit-with-draft")
    screen.tap("Cancel")
    screen.tap("Discard")
    screen.waitFor(older)
    screen.home()
    screen.isGone(older)
    Thread.sleep(2000)
    check(process() != null) { "The app has ended, and the login is lost" }

    openApp()
    screen.scrollTo("Quit")
    screen.tap("Quit")
    screen.waitFor(older)
    screen.tap("Save")
    waitUntil("the app has ended") { process() == null }
    openApp()
    screen.tap(older.substringAfter('/'))
    screen.waitFor("Unlock")
}

fun TestPhone.`nothing of either is in a file or the log or dumpsys activity`() {
    keepLog()
    setUpToFill()
    withPages("login" to form(SIGN_UP_FIELDS)) {
        takeSuggestion("Web user", NEW_PASSWORD)
        screen.waitFor("Save and fill")
        val password = draftPassword()
        checkNowhere(listOf(password), "In the sheet for a new password")
        screen.fill("Name", newName())
        screen.tap("Save and fill")
        waitUntil("it is filled in") { screen.texts().any { it.endsWith("$password and $password") } }
        checkNowhere(listOf(password), "After it was saved")
    }
    openNativeForm()
    screen.tap(NativeFormActivity.PASSWORD)
    screen.typeAll(TYPED)
    screen.hideKeyboard()
    screen.tap(NativeFormActivity.LOG_IN)
    agreeToSave()
    screen.waitFor("User name")
    check(draftPassword() == TYPED)
    checkNowhere(listOf(TYPED), "In the sheet for a typed login")
    screen.home()
    // Android writes what it keeps of an activity when that stops.
    Thread.sleep(3000)
    checkNowhere(listOf(TYPED), "In the background")
}
