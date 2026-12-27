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
 * An entry is for **one** host: that of its own name, or else that of the folder it is in, as in
 * `personal/example.com/alice`. The name goes first when both are hosts, so `example.com/github.com` isn't offered at
 * `example.com`. A name only counts as a host by itself when [suffixes] knows its end, or it is an address. So
 * `alice.smith` and `bank` in the folder `example.com` are logins there.
 */
class EntryMatcher(private val suffixes: PublicSuffixes) {
    /**
     * Those of [names] that are for [target], best first: the [remembered] ones, then those in [activeProfile], then
     * those for exactly the same host, then by [Why][FillMatch.Why], then by [score], the highest first.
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
        val chosen = remembered.toSet()
        return names.mapNotNull { name ->
            val site = siteOf(name)
            val why = if (name in chosen) FillMatch.Why.REMEMBERED else site?.let { why(it, wanted) }
            if (why == null) return@mapNotNull null
            Candidate(
                FillMatch(name, why),
                isInProfile = activeProfile != null && name.profile == activeProfile,
                isExact = site != null && site.host == wanted.host,
                score(name),
            )
        }.sortedWith(BEST_FIRST).map { it.match }
    }

    /** The host that is asked for, if it is known, and the domain that it belongs to, if the list knows that. */
    private class Wanted(val host: String?, val domain: String?, val isCertain: Boolean)

    /** The host that an entry is named after. It isn't certain when the name may be meant otherwise. */
    private class EntrySite(val host: String, val isCertain: Boolean)

    private class Candidate(val match: FillMatch, val isInProfile: Boolean, val isExact: Boolean, val score: Double)

    private fun why(site: EntrySite, wanted: Wanted): FillMatch.Why? {
        val why = when {
            site.host == wanted.host -> FillMatch.Why.SITE
            wanted.domain == null || registrable(site.host) != wanted.domain -> return null
            wanted.host != null && wanted.host.endsWith("." + site.host) -> FillMatch.Why.SITE
            else -> FillMatch.Why.SAME_DOMAIN
        }
        return if (site.isCertain && wanted.isCertain) why else FillMatch.Why.GUESS
    }

    private fun siteOf(name: EntryName): EntrySite? {
        val segments = name.segments
        val own = normalizedHost(segments.last())
        val folder = segments.getOrNull(segments.size - 2)?.let(::normalizedHost)
        // The folder at the top is a profile, which may be named after an employer or a family.
        val isFolderCertain = segments.size > 2
        return when {
            own != null && isSite(own) -> EntrySite(own, isCertain = true)
            folder != null && isSite(folder) -> EntrySite(folder, isFolderCertain)
            // Names in a network at home, such as `nas.lan`.
            own != null && '.' in own -> EntrySite(own, isCertain = true)
            folder != null && '.' in folder -> EntrySite(folder, isFolderCertain)
            // Any word can be the name of a computer, and in a strange network it is easy to be `wifi` or `bank`.
            own != null -> EntrySite(own, isCertain = false)
            else -> null
        }
    }

    /** Not for one without a dot, as words such as `bank`, `me` and `app` are top-level domains. */
    private fun isSite(host: String): Boolean = isIpAddress(host) || '.' in host && suffixes.isListed(host)

    private fun registrable(host: String): String? = if (suffixes.isListed(host)) suffixes.registrable(host) else null

    /** `example.com` for `com.example.android`. Anyone can give an app such a name, so it is no more than a guess. */
    private fun domainOf(app: AppId): String? =
        normalizedHost(app.packageName.split('.').asReversed().joinToString("."))?.let(::registrable)

    private companion object {
        val BEST_FIRST: Comparator<Candidate> =
            compareByDescending<Candidate> { it.match.why == FillMatch.Why.REMEMBERED }
                .thenByDescending { it.isInProfile }
                .thenByDescending { it.isExact }
                .thenBy { it.match.why }
                .thenByDescending { it.score }
                .thenBy { it.match.entry }
    }
}
