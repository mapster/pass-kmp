package no.rosbach.pass.app.fill

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class FillWishTest {
    private val browser = AppId("com.example.browser", "a".repeat(64))
    private val site = FillTarget.Website("example.com", isSecure = true, browser)
    private val shop = EntryName.parse("personal/example.com").throwIfError()

    private fun wish(
        target: FillTarget = site,
        kind: FormKind = FormKind.LOGIN,
        username: String? = "u",
        password: String? = "p",
        typed: String? = null,
    ) = FillWish(target, LoginForm(kind, "example.com", true, username, password, emptyList(), typed))

    /** All that makes it another form than [wish] gives. */
    private val others = listOf(
        wish(target = site.copy(host = "login.example.com")),
        wish(target = site.copy(isSecure = false)),
        wish(target = site.copy(isSecure = null)),
        wish(target = site.copy(browser = browser.copy(certificate = "b".repeat(64)))),
        wish(target = FillTarget.Claimed(browser, "example.com", isSecure = true)),
        wish(target = FillTarget.App(browser)),
        wish(kind = FormKind.CHANGE_PASSWORD),
        wish(username = "other"),
        wish(username = null),
        wish(password = "other"),
        wish(password = null),
    )

    @Test
    fun `the same form is one for the same site with the same fields, whatever was typed`() {
        assertTrue(wish().isAs(wish(typed = "alice")))
        for (other in others) {
            assertFalse(wish().isAs(other), "$other")
            assertFalse(other.isAs(wish()), "$other")
        }
    }

    @Test
    fun `an offer only counts for the form that it was made for, and otherwise the search opens`() {
        val offers = Offers<FillOffer<String>>(Clock.System)
        val number = offers.add(FillOffer(wish(), shop))
        assertEquals(shop, offers.entryFor(number, wish()))
        for (other in others) assertNull(offers.entryFor(number, other))
        assertNull(offers.entryFor(offers.add(FillOffer(wish(), null)), wish()))
        // As after the process has ended, or without a number at all.
        assertNull(Offers<FillOffer<String>>(Clock.System).entryFor(number, wish()))
        assertNull(offers.entryFor(0, wish()))
    }

    @Test
    fun `only the app that gets the answer may say what is on its screen`() {
        assertTrue(isAskedBy("com.example.browser", screenOf = "com.example.browser"))
        assertFalse(isAskedBy("com.example.other", screenOf = "com.example.browser"))
        assertFalse(isAskedBy(null, screenOf = "com.example.browser"))
        assertFalse(isAskedBy(null, screenOf = null))
        assertFalse(isAskedBy("com.example.browser", screenOf = null))
    }
}
