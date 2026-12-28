package no.rosbach.pass.app.text

import no.rosbach.pass.app.fill.FillQuestion
import no.rosbach.pass.app.fill.Filled
import no.rosbach.pass.app.fill.FormKind
import no.rosbach.pass.app.fill.RememberedChoice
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

/** Everything that the user must know before a yes. */
fun FillQuestion.text(appName: String): String {
    val what = if (form == FormKind.USERNAME_ONLY) "user name" else "password"
    val [whose, app] = when (target) {
        is FillTarget.Website -> target.host to target.browser
        is FillTarget.Claimed -> target.host to target.id
        // It has no site, so the user has to know the entry.
        is FillTarget.App -> entry.path to target.id
    }
    return listOfNotNull(
        "Fill the $what for ${whose.forDisplay()} in ${app.shownName(appName)}?".takeIf { isGuess },
        "This page isn't encrypted. Others on the network can read what you fill in.".takeIf { isInsecure },
    ).joinToString("\n")
}

/** That what the user chooses in the search is offered first from then on, or why it isn't. */
fun rememberedNote(target: FillTarget, appName: String, isRemembered: Boolean): String =
    if (isRemembered) "What you choose is remembered for ${target.shownName(appName)}."
    else "This app can't be told apart from others, so nothing is remembered for it."

/** What the user should know about a fill, or null when it is as they expect. */
fun Filled.message(target: FillTarget, appName: String, hasUsernameField: Boolean): String? = listOfNotNull(
    "The entry has no login, so only the password was filled in.".takeIf { username == null && hasUsernameField },
    "Remembered for ${target.shownName(appName)}.".takeIf { isRemembered },
).joinToString(" ").ifEmpty { null }

/** An entry as a suggestion says it: with the login below, when the name has one, as in `example.com/alice`. */
class SuggestionText(val title: String, val login: String?)

fun EntryName.suggestionText(): SuggestionText {
    val folder = segments.getOrNull(segments.size - 2)
    val hasLogin = folder != null && '.' in folder && normalizedHost(folder) != null && '.' !in segments.last()
    if (!hasLogin) return SuggestionText(path.forDisplay(), null)
    return SuggestionText(segments.dropLast(1).joinToString("/").forDisplay(), segments.last().forDisplay())
}

private const val MAX_APP_NAME = 60
