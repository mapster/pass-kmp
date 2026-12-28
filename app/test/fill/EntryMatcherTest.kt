package no.rosbach.pass.app.fill

import no.rosbach.pass.app.fill.FillMatch.Why
import no.rosbach.pass.app.fill.FillMatch.Why.GUESS
import no.rosbach.pass.app.fill.FillMatch.Why.REMEMBERED
import no.rosbach.pass.app.fill.FillMatch.Why.SAME_DOMAIN
import no.rosbach.pass.app.fill.FillMatch.Why.SITE
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.site.PublicSuffixes
import no.rosbach.pass.core.site.normalizedHost
import no.rosbach.pass.core.throwIfError
import kotlin.test.Test
import kotlin.test.assertEquals

class EntryMatcherTest {
    private val matcher = EntryMatcher(
        PublicSuffixes.parse(
            sequenceOf("com", "org", "io", "uk", "co.uk", "github.io", "bank", "kim", "md", "*.ck", "!www.ck"),
        ),
    )
    private val browser = AppId("com.example.browser", "a".repeat(64))
    private val app = AppId("com.example.android", "b".repeat(64))

    private fun names(vararg paths: String) = paths.map { EntryName.parse(it).throwIfError() }
    private fun website(host: String) = FillTarget.Website(checkNotNull(normalizedHost(host)), isSecure = true, browser)

    private fun match(
        target: FillTarget,
        vararg paths: String,
        remembered: List<EntryName> = emptyList(),
        profile: String? = null,
        score: (EntryName) -> Double = { 0.0 },
    ): List<Pair<String, Why>> =
        matcher.match(target, names(*paths), remembered, profile, score).map { it.entry.path to it.why }

    @Test
    fun `the name or its folder is the site`() {
        assertEquals(
            listOf("personal/example.com" to SITE, "personal/example.com/alice" to SITE),
            match(
                website("login.example.com"),
                "personal/example.com.old", "personal/example.com/alice", "personal/example.com",
                "personal/example.org",
                "personal/example.com/alice/old", "personal/notes",
            ),
        )
        assertEquals(listOf("example.com" to SITE), match(website("example.com"), "example.com"))
    }

    @Test
    fun `another host of the same domain is the same domain`() {
        assertEquals(
            listOf("a/www.example.com" to SITE, "a/example.com" to SITE, "a/login.example.com" to SAME_DOMAIN),
            match(website("www.example.com"), "a/login.example.com", "a/example.com", "a/www.example.com"),
        )
        assertEquals(
            listOf("a/login.example.com" to SAME_DOMAIN), match(website("example.com"), "a/login.example.com"),
        )
    }

    @Test
    fun `another site under the same public suffix isn't it`() {
        assertEquals(emptyList(), match(website("alice.github.io"), "a/bob.github.io", "a/github.io", "a/io"))
        assertEquals(emptyList(), match(website("example.co.uk"), "personal/co.uk", "a/uk", "a/other.co.uk"))
        assertEquals(emptyList(), match(website("a.test.ck"), "a/test.ck", "a/b.test.ck"))
        assertEquals(listOf("a/alice.github.io" to SITE), match(website("x.alice.github.io"), "a/alice.github.io"))
        // Exactly the same host is, whatever the list says.
        assertEquals(listOf("a/github.io" to SITE), match(website("github.io"), "a/github.io", "a/bob.github.io"))
    }

    @Test
    fun `look-alikes aren't it`() {
        val names = arrayOf("a/example.com", "a/example.com/alice", "a/com", "a/b\u00fccher.com")
        val hosts = listOf(
            "example.com.evil.org", "examp1e.com", "notexample.com", "example.com.co.uk", "example.org",
            "example-com.org",
            "\u0435xample.com", "xn--xample-2of.com", "bucher.com", "xn--bcher-kva.org",
        )
        for (host in hosts) assertEquals(emptyList(), match(website(host), *names), host)
        assertEquals(listOf("a/b\u00fccher.com" to SITE), match(website("www.xn--bcher-kva.com"), *names))
    }

    @Test
    fun `a name in a folder that is a site may be a login there or a site, so both are guesses`() {
        for (name in listOf("jane.kim", "notes.md", "other.org", "192.0.2.1")) {
            for (folder in listOf("example.com", "nas.lan", "192.0.2.7")) {
                val entry = "personal/$folder/$name"
                for (host in listOf(folder, name)) {
                    assertEquals(listOf(entry to GUESS), match(website(host), entry), "$entry at $host")
                    assertEquals(
                        listOf(entry to REMEMBERED), match(website(host), entry, remembered = names(entry)), entry,
                    )
                }
            }
        }
        val printer = "personal/nas.lan/printer.lan"
        for (host in listOf("nas.lan", "printer.lan")) {
            assertEquals(listOf(printer to GUESS), match(website(host), printer), host)
        }
        // Also for the hosts under both, and the others of their domains.
        val jane = "personal/www.example.com/jane.kim"
        for (host in listOf("a.www.example.com", "login.example.com", "www.jane.kim")) {
            assertEquals(listOf(jane to GUESS), match(website(host), jane), host)
        }
    }

    @Test
    fun `below a folder that looks like a site, no name is certain`() {
        val names = listOf(
            "personal/example.com/accounts/jane.kim", "personal/example.com/jane.kim/old",
            "personal/example.com/a/b/jane.kim", "personal/example.com:8443/jane.kim",
            "personal/a@example.com/jane.kim",
        )
        for (name in names) assertEquals(listOf(name to GUESS), match(website("jane.kim"), name), name)
        assertEquals(emptyList(), match(website("example.com"), names.first()))
        // A folder without a dot says nothing.
        assertEquals(listOf("a/shops/example.com" to SITE), match(website("example.com"), "a/shops/example.com"))
    }

    @Test
    fun `a folder at the top that is a site is as unclear as the others`() {
        for (name in listOf("jane.kim", "other.org", "a.github.io")) {
            for (top in listOf("example.com", "192.0.2.7")) {
                val entry = "$top/$name"
                for (host in listOf(top, name)) {
                    assertEquals(listOf(entry to GUESS), match(website(host), entry), "$entry at $host")
                    assertEquals(
                        listOf(entry to REMEMBERED), match(website(host), entry, remembered = names(entry)), entry,
                    )
                }
            }
        }
        for (entry in listOf("example.com/accounts/jane.kim", "example.com/jane.kim/old")) {
            assertEquals(listOf(entry to GUESS), match(website("jane.kim"), entry), entry)
            assertEquals(emptyList(), match(website("example.com"), entry), entry)
        }
    }

    @Test
    fun `below a folder at the top that is a site with a port or a user, nothing is certain`() {
        for (top in listOf("example.com:8443", "alice@example.com", "alice@example.com:8443", "192.0.2.7:80")) {
            for (entry in listOf("$top/jane.kim", "$top/accounts/jane.kim", "$top/jane.kim/old")) {
                assertEquals(listOf(entry to GUESS), match(website("jane.kim"), entry), entry)
            }
            assertEquals(listOf("$top/other.org/bob" to GUESS), match(website("other.org"), "$top/other.org/bob"), top)
        }
        // These are no sites.
        for (profile in listOf("me:2024", "alice@home", "j.smith:1")) {
            assertEquals(listOf("$profile/other.org" to SITE), match(website("other.org"), "$profile/other.org"))
        }
    }

    @Test
    fun `in a profile that isn't a site, a name is only for its own site`() {
        // Nobody can have registered the last one.
        for (profile in listOf("personal", "work", "bank", "j.smith")) {
            val entry = "$profile/other.org"
            assertEquals(listOf(entry to SITE), match(website("other.org"), entry), entry)
            assertEquals(emptyList(), match(website(profile), entry), entry)
        }
    }

    @Test
    fun `a login without a site's name is one in its folder`() {
        // A login with a dot isn't a site, nor is one that is a top-level domain.
        for (login in listOf("alice.smith", "bank", "alice@example.org", "com")) {
            assertEquals(
                listOf("a/example.com/$login" to SITE), match(website("example.com"), "a/example.com/$login"), login,
            )
        }
        assertEquals(emptyList(), match(website("alice.smith"), "a/example.com/alice.smith"))
    }

    @Test
    fun `a profile that looks like a site is only a guess`() {
        assertEquals(listOf("example.com/wifi" to GUESS), match(website("example.com"), "example.com/wifi"))
        assertEquals(listOf("nas.lan/admin" to GUESS), match(website("nas.lan"), "nas.lan/admin"))
    }

    @Test
    fun `a name that the list doesn't know is only that host`() {
        assertEquals(listOf("home/nas.lan" to SITE), match(website("nas.lan"), "home/nas.lan", "home/tv.lan"))
        assertEquals(listOf("a/nas.lan/admin" to SITE), match(website("nas.lan"), "a/nas.lan/admin"))
        assertEquals(emptyList(), match(website("a.nas.lan"), "home/nas.lan", "home/b.nas.lan"))
        assertEquals(emptyList(), match(website("nas.lan"), "home/a.nas.lan"))
    }

    @Test
    fun `a word that happens to be a host is a guess`() {
        assertEquals(listOf("personal/wifi" to GUESS), match(website("wifi"), "personal/wifi", "wifi/example"))
        assertEquals(listOf("a/bank" to GUESS), match(website("bank"), "a/bank"))
        assertEquals(emptyList(), match(website("personal"), "personal/wifi"))
        assertEquals(emptyList(), match(website("example.bank"), "a/bank"))
    }

    @Test
    fun `an address is only itself`() {
        assertEquals(
            listOf("a/192.0.2.1" to SITE, "a/192.0.2.1/admin" to SITE),
            match(website("192.0.2.1"), "a/192.0.2.1", "a/192.0.2.1/admin", "a/2.1", "a/192.0.2.10", "a/192.0.2.1:80"),
        )
    }

    @Test
    fun `order - remembered, then the active profile, then exact host, then use`() {
        val used = names("work/www.example.com/busy").single()
        assertEquals(
            listOf(
                "other/thing" to REMEMBERED,
                "personal/www.example.com" to SITE,
                "personal/example.com/busy" to SITE,
                "personal/example.com/alice" to SITE,
                "personal/login.example.com" to SAME_DOMAIN,
                "work/www.example.com/busy" to SITE,
                "work/www.example.com/alice" to SITE,
                "work/example.com" to SITE,
            ),
            match(
                website("www.example.com"),
                "work/example.com", "work/www.example.com/alice", "work/www.example.com/busy",
                "personal/login.example.com", "personal/example.com/alice", "personal/example.com/busy",
                "personal/www.example.com", "other/thing",
                remembered = names("other/thing"),
                profile = "personal",
            ) { if (it == used || it.leaf == "busy") 2.0 else if (it.path == "work/example.com") 9.0 else 0.0 },
        )
    }

    @Test
    fun `the entry that was chosen last is first, whatever else speaks for the others`() {
        val chosen = names("work/thing", "a/login.example.com", "personal/www.example.com")
        assertEquals(
            chosen.map { it.path to REMEMBERED } + ("personal/example.com" to SITE),
            match(
                website("www.example.com"),
                "personal/example.com", "personal/www.example.com", "a/login.example.com", "work/thing",
                remembered = chosen,
                profile = "personal",
            ) { if (it.path == "a/login.example.com") 0.0 else 5.0 },
        )
    }

    @Test
    fun `without an active profile, none goes first`() {
        assertEquals(
            listOf("a/example.com" to SITE, "example.com" to SITE),
            match(website("example.com"), "example.com", "a/example.com"),
        )
    }

    @Test
    fun `an app is matched by its reversed package name, as a guess`() {
        assertEquals(
            listOf("a/example.com" to GUESS, "a/login.example.com" to GUESS),
            match(FillTarget.App(app), "a/example.com", "a/login.example.com", "a/example.org", "a/android", "a/com"),
        )
        fun target(packageName: String) = FillTarget.App(AppId(packageName, app.certificate))
        assertEquals(
            listOf("a/alice.github.io" to GUESS),
            match(target("io.github.alice.app"), "a/alice.github.io", "a/bob.github.io"),
        )
        for (packageName in listOf("com", "io.github", "lan.nas.app", "android", "com..example", "1.2.0.192")) {
            val names = arrayOf("a/com", "a/github.io", "a/nas.lan", "a/android", "a/example.com", "a/192.0.2.1")
            assertEquals(emptyList(), match(target(packageName), *names), packageName)
        }
    }

    @Test
    fun `a claimed site is a guess until it is remembered for that app and certificate`() {
        val claimed = FillTarget.Claimed(app, "www.example.com", isSecure = true)
        val names = arrayOf("a/www.example.com", "a/example.com", "a/login.example.com", "a/example.org")

        assertEquals(listOf(GUESS, GUESS, GUESS), match(claimed, *names).map { it.second })
        assertEquals(
            listOf("a/example.com" to REMEMBERED, "a/www.example.com" to GUESS, "a/login.example.com" to GUESS),
            match(claimed, *names, remembered = names("a/example.com")),
        )
        // Only the site that it says it shows counts, not its own name.
        assertEquals(emptyList(), match(claimed.copy(host = "example.org"), "a/example.com"))
    }

    @Test
    fun `a remembered entry that is gone isn't suggested`() {
        assertEquals(
            listOf("a/example.com" to SITE),
            match(website("example.com"), "a/example.com", remembered = names("a/gone")),
        )
    }

    @Test
    fun `use is asked for once for each match, and for no other`() {
        val asked = mutableListOf<String>()
        val _ = match(website("example.com"), "a/example.com", "a/www.example.com", "a/example.org") {
            asked += it.path
            0.0
        }
        assertEquals(listOf("a/example.com", "a/www.example.com"), asked)
    }
}
