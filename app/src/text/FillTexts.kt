package no.rosbach.pass.app.text

import no.rosbach.pass.app.fill.FillQuestion
import no.rosbach.pass.app.fill.Filled
import no.rosbach.pass.app.fill.FormKind
import no.rosbach.pass.app.fill.OldPassword
import no.rosbach.pass.app.fill.RememberedChoice
import no.rosbach.pass.app.fill.SaveProblem
import no.rosbach.pass.app.fill.isInsecure
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.site.normalizedHost

// What is said about filling in other apps. What an app calls itself, and all that is from the store, goes through
// forDisplay(). The host is what the form had.

/** Which site or app it is, in full. [appName] is what the app calls itself, which can be anything. */
fun FillTarget.shownName(appName: String): String = when (this) {
    is FillTarget.Website -> host.forDisplay()
    is FillTarget.App -> id.shownName(appName)
    is FillTarget.Claimed -> "${host.forDisplay()} in ${id.shownName(appName)}"
}

/** The name of the package comes after what the app says, and can't be pushed away by that. */
private fun AppId.shownName(appName: String): String {
    val name = appName.forDisplay()
    val shown = if (name.length > MAX_APP_NAME) name.take(MAX_APP_NAME) + "…" else name
    return "\"$shown\" (${packageName.forDisplay()})"
}

/** What was chosen for it. The app may be gone, so only its package is known. */
fun RememberedChoice.shownName(): String {
    val app = app?.packageName?.forDisplay()
    val site = host?.forDisplay()
    return listOfNotNull(site, app).joinToString(" in ")
}

/** What makes a password for a new account, or for one that gets another, in a suggestion. */
const val NEW_PASSWORD: String = "New password…"

/** What opens the search, in a suggestion and in our own window. */
const val SEARCH_IN_PASS: String = "Search in pass…"

/** While a fill waits for the changes that only this phone has. */
const val SENDING_CHANGES: String = "Sending your changes to the server. Keep the key there."

/** Everything that the user must know before a yes. */
fun FillQuestion.text(appName: String): String {
    val what = if (form == FormKind.USERNAME_ONLY) "user name" else "password"
    val [whose, app, isSecure] = when (target) {
        is FillTarget.Website -> Triple(target.host, target.browser, target.isSecure)
        is FillTarget.Claimed -> Triple(target.host, target.id, target.isSecure)
        // It has no site, so the user has to know the entry.
        is FillTarget.App -> Triple(entry.path, target.id, null)
    }
    return listOfNotNull(
        "Fill the $what for ${whose.forDisplay()} in ${app.shownName(appName)}?".takeIf { isGuess },
        insecureNote(isSecure).takeIf { isInsecure },
    ).joinToString("\n")
}

private fun insecureNote(isSecure: Boolean?): String =
    (if (isSecure == false) "This page isn't encrypted." else "This page may not be encrypted.") +
        " Others on the network can read what you fill in."

/** What to know before something is filled in for it, or null. */
fun FillTarget.insecureNote(): String? = when (this) {
    is FillTarget.Website -> insecureNote(isSecure)
    is FillTarget.Claimed -> insecureNote(isSecure)
    is FillTarget.App -> null
}.takeIf { isInsecure }

/** Before the password of an entry that is only a guess is replaced. The entry is what the sheet shows above that. */
fun FillTarget.rightEntryQuestion(appName: String): String {
    val whose = when (this) {
        // The page is in a browser, which is an app too.
        is FillTarget.Website -> "${host.forDisplay()} in ${browser.shownName(appName)}"
        is FillTarget.App, is FillTarget.Claimed -> shownName(appName)
    }
    return "Is this the entry for $whose?"
}

/** What the sheet for a [NewLogin][no.rosbach.pass.app.fill.NewLogin] is for. */
fun FillTarget.newLoginTitle(appName: String, isTyped: Boolean): String =
    (if (isTyped) "Save the login for " else "New password for ") + shownName(appName)

/** That what the user chooses in the search is offered first from then on, or why it isn't. */
fun rememberedNote(target: FillTarget, appName: String, isRemembered: Boolean): String =
    if (isRemembered) "What you choose is remembered for ${target.shownName(appName)}."
    else "This app can't be told apart from others, so nothing is remembered for it."

/** The same for an entry that is about to be saved from there. */
fun savedForNote(target: FillTarget, appName: String, isRemembered: Boolean): String =
    if (isRemembered) "The entry is remembered for ${target.shownName(appName)}."
    else "This app can't be told apart from others, so the entry isn't remembered for it."

/** What the user should know about a fill, or null when it is as they expect. */
fun Filled.message(target: FillTarget, appName: String, hasUsernameField: Boolean): String? = listOfNotNull(
    "The entry has no login, so only the password was filled in.".takeIf { username == null && hasUsernameField },
    "Remembered for ${target.shownName(appName)}.".takeIf { isRemembered },
).joinToString(" ").ifEmpty { null }

/** Whose password would go in an entry that is updated, when that is known. */
fun updateForNote(username: String): String = "This password is for the user ${username.forDisplay()}."

/** What to know before the password of an entry is replaced by that of another user. */
fun SaveProblem.OtherUser.text(): String {
    val ours = ours.forDisplay()
    val theirs = theirs?.forDisplay() ?: return "This entry has no login, so it may not be for the user $ours."
    return "This entry is for the user $theirs, but the password is for $ours."
}

/** That the form gets the password that is replaced, too. */
const val OLD_PASSWORD_NOTE: String = "The password that the entry has now is filled in too, as the old one."

val OldPassword.label: String
    get() = when (this) {
        OldPassword.BEFORE -> "The one from before"
        OldPassword.NOW -> "The one that the entry has now"
    }

/** Why the user can choose the old password, soon after another change. */
const val OLD_PASSWORD_REASON: String =
    "If the site refused the last change, the old password is still the one from before."

/** When the one from before was chosen, and is wiped by now. */
const val OLD_PASSWORD_GONE: String = "The password from before isn't kept any more, so nothing was changed. " +
    "It is only in the git history now. Update again to fill in the one that the entry has now."

/** What a [NewLogin][no.rosbach.pass.app.fill.NewLogin] has done, once it is saved. */
fun Filled.savedMessage(): String =
    if (oldPassword == null) "Saved as ${entry.path.forDisplay()}."
    else "The password of ${entry.path.forDisplay()} is updated."

/** An entry as a suggestion says it: with the login below, when the name has one, as in `example.com/alice`. */
class SuggestionText(val title: String, val login: String?)

fun EntryName.suggestionText(): SuggestionText {
    val folder = segments.getOrNull(segments.size - 2)
    val hasLogin = folder != null && '.' in folder && normalizedHost(folder) != null && '.' !in segments.last()
    if (!hasLogin) return SuggestionText(path.forDisplay(), null)
    return SuggestionText(segments.dropLast(1).joinToString("/").forDisplay(), segments.last().forDisplay())
}

private const val MAX_APP_NAME = 60
