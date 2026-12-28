package no.rosbach.pass.test

import android.view.autofill.AutofillManager
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.phone.fill.FillActivity
import no.rosbach.pass.phone.fill.PassAutofillService

private const val SEARCH = "Search in pass…"
private const val ENTRY = "personal/example.com"
private const val PASSWORD = "pw-$ENTRY"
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
private fun TestPhone.setUpToFill(isPinForgotten: Boolean = false) {
    setUp()
    fillOtherApps()
    if (isPinForgotten) runBlocking { application.phone.app.card.clearPin().join() }
}

/**
 * Taps the field, and then what is offered there. When the keyboard doesn't show it, a user closes that and taps the
 * field again. [look] is before the second tap.
 */
private fun TestPhone.takeSuggestion(field: String, suggestion: String, look: () -> Unit = {}) {
    screen.tap(field)
    if (!screen.isSuggested(suggestion)) {
        screen.hideKeyboard()
        screen.tap(field)
    }
    screen.waitFor(suggestion)
    look()
    screen.tapSuggestion(suggestion)
}

/** From the search, for the entry that all of these fill in. */
private fun TestPhone.chooseEntry() {
    screen.tap("Search")
    // Not all of it, as the field would say the same as the entry then.
    screen.type("example.c")
    screen.hideKeyboard()
    screen.tap("example.com")
}

/** At a page, the user is also told each time that it isn't encrypted. */
private fun TestPhone.agree() {
    screen.waitFor(INSECURE)
    screen.screenshot("fill-question")
    screen.tap("Fill in anyway")
}

fun TestPhone.`a native form is filled with one PIN and one tap`() {
    setUpToFill(isPinForgotten = true)
    open<NativeFormActivity>()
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

/** After the first one. So the PIN is still there when the user goes from one app to another. */
fun TestPhone.`the next one needs only a tap`() {
    setUpToFill(isPinForgotten = true)
    open<NativeFormActivity>()
    takeSuggestion(NativeFormActivity.USER, SEARCH)
    chooseEntry()
    typePin()
    tapKey(PASSWORD)
    screen.back()
    screen.home()
    // Longer than Android keeps a process that nothing shows of in front.
    Thread.sleep(AWAY_MILLIS)

    open<NativeFormActivity>()
    screen.waitFor(NativeFormActivity.PASSWORD)
    // It was remembered.
    takeSuggestion(NativeFormActivity.PASSWORD, ENTRY)
    tapKey(PASSWORD)
    screen.waitFor("alice")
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

private const val USER_FIELD = "<input name=user autocomplete=username placeholder='Web user'>"
private const val PASSWORD_FIELD =
    "<input name=password type=password autocomplete=current-password placeholder='Web password'>"

/** Leaves room for the status bar, which is over the page. */
private fun page(content: String) = "<body style='padding-top: 120px'>$content<p id=has></p><p id=frame></p>$TELL"

private fun TestPhone.withPages(vararg pages: Pair<String, String>, block: (FormServer) -> Unit) =
    FormServer(pages.toMap()).use { server ->
        open(WebFormActivity.intent(application, server.url(pages.first().first)))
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
        screen.hideKeyboard()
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
    open<NativeFormActivity>()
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

private const val AWAY_MILLIS = 20_000L
