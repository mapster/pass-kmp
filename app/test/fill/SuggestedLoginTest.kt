package no.rosbach.pass.app.fill

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.site.PublicSuffixes
import no.rosbach.pass.core.throwIfError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SuggestedLoginTest {
    private val matcher = EntryMatcher(PublicSuffixes.parse(sequenceOf("com", "no", "co.uk", "github.io")))
    private val browser = AppId("com.example.browser", "a".repeat(64))

    private fun site(host: String, isSecure: Boolean? = true) = FillTarget.Website(host, isSecure, browser)
    private fun app(packageName: String) = FillTarget.App(AppId(packageName, "b".repeat(64)))

    private fun suggest(
        target: FillTarget,
        typed: String? = null,
        names: List<String> = emptyList(),
        profile: String? = "personal",
        appName: String = "Shop",
    ) = matcher.suggest(target, appName, typed, names.map { EntryName.parse(it).throwIfError() }, profile)

    @Test
    fun `the name is that of the site in the active profile`() {
        assertEquals("personal/example.com", suggest(site("login.example.com")).name)
        assertEquals("personal/example.co.uk", suggest(site("www.example.co.uk")).name)
        assertEquals("personal/alice.github.io", suggest(site("alice.github.io")).name)
        assertEquals("example.com", suggest(site("example.com"), profile = null).name)
        // Where nobody knows what belongs together, it must be the very host to be found again.
        assertEquals("personal/a.b.internal", suggest(site("a.b.internal")).name)
        assertEquals("personal/192.0.2.1", suggest(site("192.0.2.1")).name)
        assertEquals("personal/example.com", suggest(FillTarget.Claimed(browser, "example.com", true)).name)
    }

    @Test
    fun `for an app it is what its package says, or else what it calls itself`() {
        assertEquals("personal/example.com", suggest(app("com.example.android")).name)
        assertEquals("personal/Shop", suggest(app("org.shop.android")).name)
        // None of these can be a part of a name, or isn't what it seems to be.
        for (name in listOf("", "a/b", ".hidden", "a\\b", "a\nb", "Sho\u202Ep", "x".repeat(61))) {
            assertEquals("personal/org.shop.android", suggest(app("org.shop.android"), appName = name).name, name)
        }
    }

    @Test
    fun `when that is taken, the user name comes below it`() {
        val names = listOf("personal/Example.com", "work/other.com")
        assertEquals("personal/example.com/bob", suggest(site("example.com"), "bob", names).name)
        assertEquals("personal/other.com", suggest(site("other.com"), "bob", names).name)
        // One that can't be a part of a name is left to the user, and is still the user name.
        for (odd in listOf("a/b", ".bob", "bob\\x")) {
            val suggested = suggest(site("example.com"), odd, names)
            assertEquals("personal/example.com/", suggested.name)
            assertEquals(odd, suggested.username)
        }
        assertEquals("personal/example.com/", suggest(site("example.com"), null, names).name)
    }

    @Test
    fun `the user name is the typed one, or that which is used most in the profile`() {
        val names = listOf(
            "personal/a.com/alice", "personal/b.com/alice", "personal/c.com/bob", "work/a.com/carol",
            "work/b.com/carol", "work/c.com/carol", "personal/notes", "personal/example.com",
        )
        assertEquals("bob", suggest(site("new.com"), " bob ", names).username)
        assertEquals("alice", suggest(site("new.com"), null, names).username)
        assertEquals("alice", suggest(site("new.com"), "  ", names).username)
        assertEquals("carol", suggest(site("new.com"), null, names, profile = null).username)
        assertEquals("", suggest(site("new.com"), null, listOf("personal/a.com")).username)
        val named = listOf("work.com/wifi", "work.com/vpn", "work.com/a.com/alice")
        assertEquals("alice", suggest(site("new.com"), null, named, profile = "work.com").username)
        // What can't be seen is shown.
        assertEquals("al\uFFFDice", suggest(site("new.com"), "al\u200Bice", names).username)
    }

    @Test
    fun `the address says whether the page was encrypted`() {
        assertEquals("https://login.example.com", suggest(site("login.example.com")).url)
        assertEquals("http://example.com", suggest(site("example.com", isSecure = false)).url)
        assertEquals("", suggest(app("com.example.android")).url)
    }

    @Test
    fun `the name of an entry tells its login only below a site`() {
        fun login(name: String) = matcher.loginOf(EntryName.parse(name).throwIfError())
        assertEquals("alice", login("personal/example.com/alice"))
        assertEquals("alice.smith", login("personal/example.com/alice.smith"))
        assertEquals("alice@example.com", login("personal/example.com/alice@example.com"))
        assertNull(login("personal/example.com"))
        assertNull(login("personal/example.com/other.com"))
        assertNull(login("example.com"))
    }

    @Test
    fun `hosts belong together when somebody has registered both`() {
        assertTrue(matcher.isSameSite("login.example.com", "www.example.com"))
        assertTrue(matcher.isSameSite("a.internal", "a.internal"))
        assertFalse(matcher.isSameSite("a.internal", "b.internal"))
        assertFalse(matcher.isSameSite("alice.github.io", "bob.github.io"))
    }
}
