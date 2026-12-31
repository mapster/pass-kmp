package no.rosbach.pass.test

import kotlin.reflect.KFunction1

/**
 * Fails by throwing. [name] is that of the function. With [isOutside], it runs in another process than the app, so that
 * it goes on when the app ends. It then finds nothing of the app in its own memory.
 *
 * Android shows the notifications of the app, unless it [asks][asksForNotifications] for that itself. [before] runs
 * first, in a process of its own, and ends by stopping the whole app, the test too. What it kept is still there then.
 */
class SelfTestFunction(
    private val function: KFunction1<TestPhone, Unit>,
    val isOutside: Boolean = false,
    val asksForNotifications: Boolean = false,
    val before: KFunction1<TestPhone, Unit>? = null,
) {
    val name: String get() = function.name

    /** The test, or what is [before] it. */
    fun run(phone: TestPhone, isBefore: Boolean) = if (isBefore) checkNotNull(before)(phone) else function(phone)
}

/**
 * All self-tests, in the order they run in. To add one, write a function of [TestPhone], and name it here. Android
 * takes spaces in its name, but no commas.
 */
val selfTests: List<SelfTestFunction> = listOf(
    SelfTestFunction(TestPhone::`it sets up and shows an entry`),
    SelfTestFunction(TestPhone::`an entry is found and copied with one tap and edited and pushed`),
    SelfTestFunction(TestPhone::`a key that is gone too soon is asked for again`),
    SelfTestFunction(TestPhone::`a wrong PIN keeps the pad and says how many tries are left`),
    SelfTestFunction(TestPhone::`a wrong PIN for the clone is asked for again and the clone goes on`),
    SelfTestFunction(TestPhone::`the back button of the phone leaves every screen`),
    SelfTestFunction(TestPhone::`what is typed stays when the phone is turned`),
    SelfTestFunction(TestPhone::`a turned phone has room for the PIN pad and for what is typed`),
    SelfTestFunction(TestPhone::`the app follows the theme and sizes and language of the phone and loses nothing`),
    SelfTestFunction(TestPhone::`Quit from the settings asks about a changed draft first`, isOutside = true),
    SelfTestFunction(TestPhone::`after Android ended the app the same entry shows and is locked`, isOutside = true),
    SelfTestFunction(TestPhone::`the local network is asked for when the store is there`),
    SelfTestFunction(TestPhone::`a key file is chosen with the picker and its copy is deleted`),
    SelfTestFunction(TestPhone::`a person can hold the simulated key to the phone`),
    SelfTestFunction(TestPhone::`nothing of ours is offered to autofill`),
    SelfTestFunction(TestPhone::`the keyboard is asked not to learn the other lines of an entry`),
    SelfTestFunction(TestPhone::`other apps can draw over nothing of ours`),
    SelfTestFunction(TestPhone::`the list of sites is in the app and works as on a computer`),
    SelfTestFunction(TestPhone::`a native form is filled with one PIN and one tap`),
    SelfTestFunction(TestPhone::`without a keyboard for it the suggestions are in a menu at the field`),
    SelfTestFunction(TestPhone::`the next one needs only a tap`),
    SelfTestFunction(TestPhone::`a password that was made here goes to the server with a fill`),
    SelfTestFunction(TestPhone::`a fill that is left asks for nothing in the app`),
    SelfTestFunction(TestPhone::`a suggestion from before the app ended opens the search`, isOutside = true),
    SelfTestFunction(TestPhone::`a web page is filled`),
    SelfTestFunction(TestPhone::`a user name on one page and the password on the next need one tap`),
    SelfTestFunction(TestPhone::`a frame from another site gets nothing`),
    SelfTestFunction(TestPhone::`cancelling leaves the form as it was`),
    SelfTestFunction(TestPhone::`a new account gets a password that is saved and pushed with the next tap`),
    SelfTestFunction(TestPhone::`a changed password replaces the old one with one tap`),
    SelfTestFunction(TestPhone::`after a site refused a new password the old one is still there for another try`),
    SelfTestFunction(TestPhone::`a typed login is saved after the question of Android`),
    SelfTestFunction(TestPhone::`a typed login on two pages has the user name of the first`),
    SelfTestFunction(TestPhone::`the notification leads back to an unsaved login`),
    SelfTestFunction(TestPhone::`Quit asks about each login that is not saved and may be in use`, isOutside = true),
    SelfTestFunction(TestPhone::`nothing of either is in a file or the log or dumpsys activity`),
    SelfTestFunction(TestPhone::`from the setup to daily use and no secret is left anywhere`),
    SelfTestFunction(TestPhone::`a failure is logged without its message`),
    SelfTestFunction(TestPhone::`what libraries log goes nowhere`),
    SelfTestFunction(TestPhone::`Quit ends the app with the PIN and what was copied`, isOutside = true),
    SelfTestFunction(TestPhone::`a start that failed is tried again after Quit`, isOutside = true),
    SelfTestFunction(
        TestPhone::`swiping the notification away forgets the PIN`, isOutside = true, asksForNotifications = true,
    ),
    SelfTestFunction(TestPhone::`the app hears that its notification is blocked`),
    SelfTestFunction(TestPhone::`the settings say when restricted battery use hides the PIN`, isOutside = true),
    SelfTestFunction(
        TestPhone::`a key that expires soon is told about once notifications are allowed`, asksForNotifications = true,
    ),
    SelfTestFunction(TestPhone::`leaving the app locks the entry and turning the phone does not`),
    SelfTestFunction(TestPhone::`a text from elsewhere stays on the clipboard while the app can see it`),
    SelfTestFunction(
        TestPhone::`a copied password is gone from the clipboard after the time with the app in the background`,
        isOutside = true,
    ),
    SelfTestFunction(
        TestPhone::`after am force-stop the app starts without a PIN or a draft or a notification`,
        isOutside = true, before = TestPhone::stopWithSomethingToLose,
    ),
    // It takes that long.
    SelfTestFunction(TestPhone::`a draft is still there after five minutes in the background`, isOutside = true),
)
