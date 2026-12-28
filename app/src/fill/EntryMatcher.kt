package no.rosbach.pass.app.fill

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.site.PublicSuffixes
import no.rosbach.pass.core.site.isIpAddress
import no.rosbach.pass.core.site.normalizedHost

/** An entry that may be the one for a site or an app. */
class FillMatch(val entry: EntryName, val why: Why) {
    /** The earlier, the more certain. */
    enum class Why {
        /** The user chose it for this site or app before. */
        REMEMBERED,

        /** It is named after this host, or after one that this is under: `example.com` for `login.example.com`. */
        SITE,

        /**
         * It is named after another host of the same domain, such as `login.example.com` for `www.example.com`.
         *
         * It is offered since whoever has registered `example.com` decides about both: they can give either name to any
         * computer, a cookie of one can be for the other, and many sites have their login on another host than the one
         * that the user remembers. It isn't offered where that isn't so. Under a public suffix, as `alice.github.io`
         * and `bob.github.io`, each name belongs to somebody else, and the private part of [PublicSuffixes] has the
         * companies that give away names like that. Neither is it for a domain that the list doesn't know. A company
         * that gives away names and isn't on the list yet is what remains; the user sees the names of the entry and of
         * the site.
         */
        SAME_DOMAIN,

        /** It may be another one, so the user is asked before it is filled in for the first time. */
        GUESS,
    }
}

/**
 * Finds the entries for a site or an app, by nothing but their names. It never opens one, as that needs the key.
 *
 * An entry is for the host that it is named after, or else for that of the folder it is in, as in
 * `personal/example.com/alice`. Many last names and file endings are top-level domains, so nobody can tell whether
 * `jane.kim` or `notes.md` in the folder `example.com` is a login there or a site. Such an entry may be for either, and
 * is a [guess][FillMatch.Why.GUESS] for both. Below a folder that looks like a site, no other name is certain either.
 *
 * It is a login there for certain when it has no dot, as `bank`, or when [suffixes] knows the end of the folder and not
 * that of the name, as `alice.smith`. The folder at the top is usually a profile, so `personal/github.com` is certain.
 * But it can be a site too, in a store without profiles, or be named after an employer. When [suffixes] knows its end,
 * or it is an address, everything below it is a guess: `example.com/github.com` for both, and `example.com/wifi` for
 * `example.com`. So it is when that folder has a port or a user too, as `example.com:8443`.
 */
class EntryMatcher(private val suffixes: PublicSuffixes) {
    /**
     * Those of [names] that are for [target], best first: the [remembered] ones in their order, then those in
     * [activeProfile], then those for exactly the same host, then by [Why][FillMatch.Why], and only then by [score],
     * the highest first. So how much an entry is used never puts it before one that fits better.
     *
     * [remembered] must be what [Associations.of] gives for the same [target]. Those that aren't in [names] are gone,
     * and left out. A [FillTarget.Website] is believed, so make one only for a browser in [Browsers]. For the other
     * two, all that isn't remembered is a [guess][FillMatch.Why.GUESS]. [score] is called once per match.
     */
    fun match(
        target: FillTarget,
        names: List<EntryName>,
        remembered: List<EntryName>,
        activeProfile: String?,
        score: (EntryName) -> Double,
    ): List<FillMatch> {
        val wanted = when (target) {
            is FillTarget.Website -> Wanted(target.host, registrable(target.host), isCertain = true)
            is FillTarget.Claimed -> Wanted(target.host, registrable(target.host), isCertain = false)
            is FillTarget.App -> Wanted(host = null, domainOf(target.id), isCertain = false)
        }
        val chosen = remembered.distinct().withIndex().associate { [i, name] -> name to i }
        return names.mapNotNull { name ->
            val sites = sitesOf(name)
            val why = if (name in chosen) FillMatch.Why.REMEMBERED else sites.mapNotNull { why(it, wanted) }.minOrNull()
            if (why == null) return@mapNotNull null
            Candidate(
                FillMatch(name, why),
                position = chosen[name] ?: Int.MAX_VALUE,
                isInProfile = activeProfile != null && name.profile == activeProfile,
                isExact = sites.any { it.host == wanted.host },
                score(name),
            )
        }.sortedWith(BEST_FIRST).map { it.match }
    }

    /** The host that is asked for, if it is known, and the domain that it belongs to, if the list knows that. */
    private class Wanted(val host: String?, val domain: String?, val isCertain: Boolean)

    /** The host that an entry is named after. It isn't certain when the name may be meant otherwise. */
    private class EntrySite(val host: String, val isCertain: Boolean)

    /** With its [position] among the remembered ones, or the highest number. */
    private class Candidate(
        val match: FillMatch,
        val position: Int,
        val isInProfile: Boolean,
        val isExact: Boolean,
        val score: Double,
    )

    private fun why(site: EntrySite, wanted: Wanted): FillMatch.Why? {
        val why = when {
            site.host == wanted.host -> FillMatch.Why.SITE
            wanted.domain == null || registrable(site.host) != wanted.domain -> return null
            wanted.host != null && wanted.host.endsWith("." + site.host) -> FillMatch.Why.SITE
            else -> FillMatch.Why.SAME_DOMAIN
        }
        return if (site.isCertain && wanted.isCertain) why else FillMatch.Why.GUESS
    }

    /** The hosts that [name] may be for. A certain one is the only one. */
    private fun sitesOf(name: EntryName): List<EntrySite> {
        val segments = name.segments
        val own = normalizedHost(segments.last())
        val folder = segments.getOrNull(segments.size - 2)?.let(::normalizedHost)
        val folders = segments.drop(1).dropLast(1)
        // A profile, unless it is named after a site.
        val isTopSite = segments.size > 1 && hostIn(segments.first())?.let(::isSite) == true
        // Below what looks like a site, any name may be a login or a file, as `jane.kim` and `notes.md`.
        val isOwnCertain = !isTopSite && folders.none { '.' in it }
        val isFolderCertain = !isTopSite && folders.isNotEmpty() && folders.dropLast(1).none { '.' in it }

        val hasOwnDot = own != null && '.' in own
        val hasFolderDot = folder != null && '.' in folder
        return when {
            hasOwnDot && hasFolderDot && isSite(folder) && !isSite(own) -> listOf(EntrySite(folder, isFolderCertain))
            hasOwnDot && hasFolderDot && (isTopSite || folders.isNotEmpty()) ->
                listOf(EntrySite(own, isCertain = false), EntrySite(folder, isCertain = false))
            hasOwnDot -> listOf(EntrySite(own, isOwnCertain))
            hasFolderDot -> listOf(EntrySite(folder, isFolderCertain))
            // Any word can be the name of a computer, and in a strange network it is easy to be `wifi` or `bank`.
            own != null -> listOf(EntrySite(own, isCertain = false))
            else -> emptyList()
        }
    }

    /** The host in a folder that may have a user or a port too, as `alice@example.com:8443`. */
    private fun hostIn(folder: String): String? = normalizedHost(folder.substringAfterLast('@').replace(PORT, ""))

    /**
     * The site that an entry for [target] is best named after: what somebody has registered, or the very host when the
     * list doesn't know that. For an app it is only a guess. Null when there is none.
     */
    internal fun siteOf(target: FillTarget): String? = when (target) {
        is FillTarget.Website -> registrable(target.host) ?: target.host
        is FillTarget.Claimed -> registrable(target.host) ?: target.host
        is FillTarget.App -> domainOf(target.id)
    }

    /** Whether the hosts [one] and [other] belong together. */
    internal fun isSameSite(one: String, other: String): Boolean =
        one == other || registrable(one).let { it != null && it == registrable(other) }

    /** The login that [name] seems to have, as `alice` in `personal/example.com/alice`, or null. */
    internal fun loginOf(name: EntryName): String? {
        val segments = name.segments
        val folder = segments.getOrNull(segments.size - 2)?.let(::normalizedHost) ?: return null
        val login = segments.last()
        return login.takeIf { '.' in folder && normalizedHost(login)?.let(::isSite) != true }
    }

    /** Not for one without a dot, as words such as `bank`, `me` and `app` are top-level domains. */
    private fun isSite(host: String): Boolean = isIpAddress(host) || '.' in host && suffixes.isListed(host)

    private fun registrable(host: String): String? = if (suffixes.isListed(host)) suffixes.registrable(host) else null

    /** `example.com` for `com.example.android`. Anyone can give an app such a name, so it is no more than a guess. */
    private fun domainOf(app: AppId): String? =
        normalizedHost(app.packageName.split('.').asReversed().joinToString("."))?.let(::registrable)

    private companion object {
        val PORT = Regex(":[0-9]+$")

        val BEST_FIRST: Comparator<Candidate> =
            compareBy<Candidate> { it.position }
                .thenByDescending { it.isInProfile }
                .thenByDescending { it.isExact }
                .thenBy { it.match.why }
                .thenByDescending { it.score }
                .thenBy { it.match.entry }
    }
}
