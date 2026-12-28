package no.rosbach.pass.app.fill

import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.fromInput
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.core.site.FillTarget

/**
 * What a new entry starts as. The user sees and can change [name] and [username]. Some of it comes from a page or an
 * app, so the name goes through the same checks as one that is typed, and what can't be seen in either is shown.
 */
internal class SuggestedLogin(val name: String, val username: String, val url: String)

/**
 * For [target], in an app that calls itself [appName], and among the [names] that the store has.
 *
 * The name is that of the site, in the folder [activeProfile]. For an app it is that of the site that its package seems
 * to be from, or else what it calls itself. When there is such an entry already, the user name comes below it.
 *
 * The user name is what was [typed], or else the one that most entries of the profile are named after.
 */
internal fun EntryMatcher.suggest(
    target: FillTarget,
    appName: String,
    typed: String?,
    names: List<EntryName>,
    activeProfile: String?,
): SuggestedLogin {
    val username = typed?.trim()?.forDisplay()?.ifEmpty { null } ?: mostUsedLogin(names, activeProfile).orEmpty()
    val site = siteOf(target) ?: appPart(target, appName)
    val name = if (activeProfile == null) site else "$activeProfile/$site"
    // Some systems take names that only differ in this for the same.
    val isTaken = names.any { it.path.equals(name, ignoreCase = true) }
    return SuggestedLogin(
        name = if (isTaken) "$name/${username.takeIf(::isOnePart).orEmpty()}" else name,
        username = username,
        url = when (target) {
            is FillTarget.Website -> urlOf(target.host, target.isSecure)
            is FillTarget.Claimed -> urlOf(target.host, target.isSecure)
            is FillTarget.App -> ""
        },
    )
}

private fun urlOf(host: String, isSecure: Boolean?) = (if (isSecure == false) "http://" else "https://") + host

private fun EntryMatcher.mostUsedLogin(names: List<EntryName>, profile: String?): String? =
    // What is directly in the folder of the profile has no site above it, also when that is named as one.
    names.filter { profile == null || it.profile == profile && it.segments.size > 2 }.mapNotNull(::loginOf)
        .groupingBy { it }.eachCount().entries
        // The first by name when several are used as much, so that it doesn't change from one time to the next.
        .minWithOrNull(compareBy({ -it.value }, { it.key }))?.key

private fun appPart(target: FillTarget, appName: String): String {
    val shown = appName.trim()
    if (shown.length <= MAX_APP_NAME && shown == shown.forDisplay() && isOnePart(shown)) return shown
    return when (target) {
        is FillTarget.App -> target.id.packageName
        is FillTarget.Claimed -> target.id.packageName
        is FillTarget.Website -> target.host
    }
}

/** Whether it can be a part of the name of an entry, as it is. */
private fun isOnePart(text: String): Boolean =
    '/' !in text && (EntryName.fromInput(text, emptyList()) as? Outcome.Ok)?.value?.path == text

private const val MAX_APP_NAME = 60
