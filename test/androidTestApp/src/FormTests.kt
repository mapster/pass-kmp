package no.rosbach.pass.test

import android.content.Intent
import android.os.SystemClock
import android.view.autofill.AutofillManager
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.text.SEARCH_IN_PASS
import no.rosbach.pass.app.text.SENDING_CHANGES
import no.rosbach.pass.phone.fill.FillActivity
import no.rosbach.pass.phone.fill.PassAutofillService

internal const val SEARCH = SEARCH_IN_PASS
internal const val ENTRY = "personal/example.com"
internal const val PASSWORD = "pw-$ENTRY"
private const val INSECURE = "This page isn't encrypted. Others on the network can read what you fill in."

/** Makes this app the one that Android fills in others with, as the user does in Android's settings. */
fun TestPhone.fillOtherApps() {
    val service = "${application.packageName}/${PassAutofillService::class.java.name}"
    val _ = run("settings put secure autofill_service $service")
    // Android hears of the setting a moment later.
    val manager = application.getSystemService(AutofillManager::class.java)
    waitUntil("this app fills in others") { manager.hasEnabledAutofillServices() }
}

/** As the user has left the app, some time ago, or with the button for that when [isPinForgotten]. */
internal fun TestPhone.setUpToFill(isPinForgotten: Boolean = false) {
    setUp()
    fillOtherApps()
    if (isPinForgotten) runBlocking { application.phone.app.card.clearPin().join() }
}

/** Opens an empty form. Without the flag it could be the last one, as going back doesn't end that. */
internal fun TestPhone.openForm(intent: Intent) = open(intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK))

internal fun TestPhone.openNativeForm() = openForm(Intent(application, NativeFormActivity::class.java))

/**
 * Taps the field, and then what is offered there. When the keyboard doesn't show it, or Android's menu for it closes
 * before it is tapped, a user closes the keyboard and taps the field again, here at most twice.
 *
 * On a phone that has just started, the keyboard now and then starts anew. Android then shows nothing at that field any
 * more until another one had the focus, so that is tapped in between. Android can ask the app again there, so this is
 * only done while it has an answer of the app for the form, or it would hide that the first one never came.
 *
 * That is still hidden at a native form when no answer comes within 5 seconds: Android asks the app again at the next
 * tap on the same field. A slow phone may need that long.
 *
 * [look] runs once, with the suggestion there. With [mustStay] that one must still be there afterwards, and the field
 * isn't tapped again, which would get a new one.
 */
internal fun TestPhone.takeSuggestion(
    field: String,
    suggestion: String,
    mustStay: Boolean = false,
    look: () -> Unit = {},
) {
    var hasLooked = false
    repeat(SUGGESTION_TRIES) { before ->
        if (before > 0) {
            screen.hideKeyboardIfAny()
            if (hasAnswer() && screen.tapOtherField(field)) screen.hideKeyboardIfAny()
        }
        screen.tap(field)
        if (!hasLooked && screen.isSuggested(suggestion)) {
            look()
            hasLooked = true
            if (mustStay) return screen.tapSuggestion(suggestion)
        }
        if (hasLooked && screen.tapIfSuggested(suggestion)) return
    }
    error("'$suggestion' didn't come, or didn't stay, at '$field'. On the screen: ${screen.texts()}")
}

/**
 * Whether Android has an answer of the app for the form on the screen. It gives up when none comes within 5 seconds.
 * Another form that was left can still have one, so this looks at the session of the activity in front.
 */
private fun TestPhone.hasAnswer(): Boolean {
    val activity = Regex("""topResumedActivity=(ActivityRecord\{[^}]*\})""").find(run("dumpsys activity activities"))
        ?: return false
    val session = run("dumpsys autofill").substringAfter(activity.groupValues[1], "")
    return session.lineSequence().firstOrNull { "mResponses:" in it }?.contains("null") == false
}

/** From the search, for the entry that all of these fill in. */
internal fun TestPhone.chooseEntry() {
    screen.tap("Search")
    // Not all of it, as the field would say the same as the entry then.
    screen.type("example.c")
    screen.hideKeyboard()
    screen.tap("example.com")
}

/** At a page, the user is also told each time that it isn't encrypted. */
internal fun TestPhone.agree() {
    screen.waitFor(INSECURE)
    screen.screenshot("fill-question")
    screen.tap("Fill in anyway")
}

fun TestPhone.`a native form is filled with one PIN and one tap`() {
    setUpToFill(isPinForgotten = true)
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, SEARCH) { screen.screenshot("fill-suggestions") }
    screen.waitFor("Search")
    screen.screenshot("fill-search")
    // Its own field is none that Android asks anyone to fill in.
    chooseEntry()
    screen.waitFor("Use the keyboard")
    screen.screenshot("fill-pin")
    typePin()
    screen.waitFor(TestPhone.HOLD_KEY)
    screen.screenshot("fill-tap")
    tapKey(PASSWORD)
    screen.waitFor("alice")
    screen.screenshot("fill-done")
    check(FillActivity::class.java.name !in application.filledActivities) { "The search was offered to autofill" }
}

/** As with a keyboard that shows no suggestions, or that has only just started. Android then has a menu for them. */
fun TestPhone.`without a keyboard for it the suggestions are in a menu at the field`() {
    setUpToFill()
    val keyboard = run("settings get secure default_input_method").trim()
    try {
        val _ = run("ime disable $keyboard")
        openNativeForm()
        screen.tap(NativeFormActivity.USER)
        Thread.sleep(MENU_MILLIS)
        screen.screenshot("fill-menu")
        screen.tapSuggestion(SEARCH)
        chooseEntry()
        tapKey(PASSWORD)
        screen.waitFor("alice")
    } finally {
        val _ = run("ime enable $keyboard")
        val _ = run("ime set $keyboard")
    }
}

/** After the first one. So the PIN is still there when the user goes from one app to another. */
fun TestPhone.`the next one needs only a tap`() {
    setUpToFill(isPinForgotten = true)
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, SEARCH)
    chooseEntry()
    typePin()
    tapKey(PASSWORD)
    screen.back()
    screen.home()
    // Longer than Android keeps a process that nothing shows of in front.
    Thread.sleep(AWAY_MILLIS)

    // Another app than the first, so that nothing of that is there any more. Its site has nothing remembered.
    withPages("login" to page("<form>$USER_FIELD<br>$PASSWORD_FIELD</form>")) {
        takeSuggestion("Web user", SEARCH)
        chooseEntry()
        agree()
        // Without the PIN.
        tapKey("The page has alice and $PASSWORD")
    }

    screen.home()
    openNativeForm()
    screen.waitFor(NativeFormActivity.PASSWORD)
    // It was remembered.
    takeSuggestion(NativeFormActivity.PASSWORD, ENTRY)
    tapKey(PASSWORD)
    screen.waitFor("alice")
}

/** Each time with an entry of its own, as the server keeps them. */
fun TestPhone.`a password that was made here goes to the server with a fill`() {
    setUpToFill()
    screen.tap("New entry")
    screen.hideKeyboard()
    screen.fill("Name", "client-b/made-${SystemClock.elapsedRealtime()}")
    screen.fill("Password", "made-here")
    screen.tap("Save")
    waitUntil("it is saved") { application.phone.main.value?.syncState?.value?.unpushed == 1 }
    screen.home()

    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, SEARCH)
    chooseEntry()
    tapKey {
        waitUntil("the change is sent, or the form is filled in") {
            SENDING_CHANGES in screen.texts() || "alice" in screen.texts()
        }
        screen.screenshot("fill-sending")
        screen.waitFor(PASSWORD)
        // It waited for that.
        check(isAllPushed()) { "The server doesn't have the change" }
    }
    screen.waitFor("alice")
}

fun TestPhone.`a fill that is left asks for nothing in the app`() {
    setUpToFill()
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, SEARCH)
    chooseEntry()
    screen.waitFor(TestPhone.HOLD_KEY)
    screen.home()
    screen.isGone(TestPhone.HOLD_KEY)
    // Android can take a while to stop what can't be seen any more.
    waitUntil("nothing asks for the key") { application.phone.app.card.wanted.value == null }
    openApp()
    screen.waitFor("Settings")
    Thread.sleep(1000)
    check(TestPhone.HOLD_KEY !in screen.texts()) { "The app asks for the key" }
    // A fill of its own still does.
    unlock()
    tapKey("alice")
}

/** Android keeps showing what the last process has offered. */
fun TestPhone.`a suggestion from before the app ended opens the search`() {
    setUp()
    fillOtherApps()
    // Once, so that the entry is offered.
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, SEARCH)
    chooseEntry()
    tapKey(PASSWORD)
    screen.back()

    // Without a PIN nothing keeps the app.
    openApp()
    screen.tap("Settings")
    screen.scrollTo("Forget PIN")
    screen.tap("Forget PIN")
    screen.tap("← Back")
    leave()
    openNativeForm()
    takeSuggestion(NativeFormActivity.USER, ENTRY, mustStay = true) {
        endInBackground()
        // Android keeps the service for some seconds after the last answer.
        waitUntil("the app has ended") {
            if (process() != null) { val _ = run("am kill ${application.packageName}") }
            process() == null
        }
    }
    // Neither the PIN nor the key: the entry isn't known any more.
    screen.waitFor("Search")
    chooseEntry()
    typePin()
    tapKey(PASSWORD)
}

/** Shows what is in the fields, which the screen has only as dots, or not at all when they are in a frame. */
private const val TELL = """<script>
setInterval(() => {
  const values = [...document.querySelectorAll('input')].map(field => field.value || 'nothing').join(' and ');
  if (window === top) document.getElementById('has').textContent = 'The page has ' + values;
  else top.postMessage(values, '*');
}, 100);
addEventListener('message', event => {
  document.getElementById('frame').textContent = 'The frame has ' + event.data;
});
</script>"""

internal const val USER_FIELD = "<input name=user autocomplete=username placeholder='Web user'>"
internal const val PASSWORD_FIELD =
    "<input name=password type=password autocomplete=current-password placeholder='Web password'>"

/** Leaves room for the status bar, which is over the page. */
internal fun page(content: String) = "<body style='padding-top: 120px'>$content<p id=has></p><p id=frame></p>$TELL"

internal fun TestPhone.withPages(vararg pages: Pair<String, String>, block: (FormServer) -> Unit) =
    FormServer(pages.toMap()).use { server ->
        openForm(WebFormActivity.intent(application, server.url(pages.first().first)))
        block(server)
    }

fun TestPhone.`a web page is filled`() {
    setUpToFill()
    withPages("login" to page("<form>$USER_FIELD<br>$PASSWORD_FIELD</form>")) {
        screen.waitFor("The page has nothing and nothing")
        takeSuggestion("Web user", SEARCH)
        chooseEntry()
        agree()
        tapKey("The page has alice and $PASSWORD")
    }
}

fun TestPhone.`a user name on one page and the password on the next need one tap`() {
    setUpToFill()
    withPages(
        "user" to page("<form action=password>$USER_FIELD<br><button>Next</button></form>"),
        "password" to page("<form>$PASSWORD_FIELD</form>"),
    ) {
        takeSuggestion("Web user", SEARCH)
        chooseEntry()
        agree()
        tapKey("The page has alice")
        screen.hideKeyboardIfAny()
        screen.tap("Next")
        takeSuggestion("Web password", ENTRY)
        agree()
        // No key is there.
        screen.waitFor("The page has $PASSWORD")
    }
}

/** With a login form of its own, so that it could be filled in. */
fun TestPhone.`a frame from another site gets nothing`() {
    setUpToFill()
    withPages(
        "login" to page(
            "<form>$USER_FIELD<br>$PASSWORD_FIELD</form><iframe src='OTHER/frame' width=300 height=200></iframe>",
        ),
        "frame" to "<form>$USER_FIELD<br>$PASSWORD_FIELD</form>$TELL",
    ) {
        screen.waitFor("The frame has nothing and nothing")
        takeSuggestion("Web user", SEARCH)
        chooseEntry()
        agree()
        tapKey("The page has alice and $PASSWORD")
        // It tells many times a second.
        Thread.sleep(1000)
        screen.waitFor("The frame has nothing and nothing")
    }
}

fun TestPhone.`cancelling leaves the form as it was`() {
    setUpToFill()
    openNativeForm()
    screen.tap(NativeFormActivity.USER)
    screen.type("bob")

    fun checkForm() {
        screen.isGone("Cancel")
        screen.waitFor("bob")
        // The hint only shows in an empty field.
        screen.waitFor(NativeFormActivity.PASSWORD)
        check(PASSWORD !in screen.texts()) { "The password was filled in" }
    }
    fun search() {
        takeSuggestion(NativeFormActivity.PASSWORD, SEARCH)
        screen.waitFor("Search")
    }
    checkForm()
    search()
    screen.tap("Cancel")
    checkForm()

    // A button, and going back, at the request for the key go to the search. From there, going back ends it.
    screen.tap(NativeFormActivity.USER)
    search()
    chooseEntry()
    screen.waitFor(TestPhone.HOLD_KEY)
    screen.tap("Cancel")
    screen.isGone(TestPhone.HOLD_KEY)
    screen.waitFor("Search")
    screen.back()
    checkForm()
}

private const val SUGGESTION_TRIES = 3
private const val AWAY_MILLIS = 20_000L

/** Android draws the menu a moment after it has the answer. */
private const val MENU_MILLIS = 3000L
