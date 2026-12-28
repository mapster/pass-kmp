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
        new: List<String> = emptyList(),
    ) = FillWish(target, LoginForm(kind, "example.com", true, username, password, new, typed))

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
        wish(new = listOf("n")),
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
    fun `a new password is what was offered, or what a form for one wants when that isn't known`() {
        val offers = Offers<FillOffer<String>>(Clock.System)
        val change = wish(kind = FormKind.CHANGE_PASSWORD, new = listOf("n"))
        val number = offers.add(FillOffer(change, null, isNew = true))
        assertTrue(offers.isNewFor(number, change))
        assertFalse(offers.isNewFor(offers.add(FillOffer(change, shop)), change))
        // Another form gets nothing that was made for this one.
        assertFalse(offers.isNewFor(number, wish()))
        assertFalse(offers.isNewFor(0, change))
        val new = wish(kind = FormKind.NEW_PASSWORD, password = null, new = listOf("n"))
        assertTrue(offers.isNewFor(0, new))
        assertFalse(offers.isNewFor(offers.add(FillOffer(new, null)), new))
    }

    private fun filled(username: String? = "alice", old: String? = null, isNew: Boolean = false) =
        Filled(shop, username, "pw".toCharArray(), isRemembered = false, isNew, old?.toCharArray())

    @Test
    fun `a saved password goes to all fields for a new one, and the old one to its own`() {
        val new = listOf("n", "again")
        val change = wish(kind = FormKind.CHANGE_PASSWORD, new = new).form
        val both = mapOf("n" to FilledValue.PASSWORD, "again" to FilledValue.PASSWORD)
        assertEquals(
            both + ("u" to FilledValue.USERNAME) + ("p" to FilledValue.OLD_PASSWORD),
            change.placesFor(filled(old = "old", isNew = true)),
        )
        // Nothing takes the place of the old one when it isn't known.
        assertEquals(both + ("u" to FilledValue.USERNAME), change.placesFor(filled(isNew = true)))
        val typed = LoginForm(FormKind.CHANGE_PASSWORD, "example.com", true, "u", "p", new, "bob", "typed")
        assertEquals(both, typed.placesFor(filled(old = "old", isNew = true)))
        val account = wish(kind = FormKind.NEW_PASSWORD, password = null, new = new).form
        assertEquals(both, account.placesFor(filled(username = null, isNew = true)))
    }

    @Test
    fun `an entry never goes to a field for a new password beside one for the old`() {
        val change = wish(kind = FormKind.CHANGE_PASSWORD, new = listOf("n")).form
        val login = mapOf("u" to FilledValue.USERNAME, "p" to FilledValue.PASSWORD)
        assertEquals(login, change.placesFor(filled()))
        assertEquals(login, wish().form.placesFor(filled()))
        val account = wish(kind = FormKind.NEW_PASSWORD, password = null, new = listOf("n")).form
        assertEquals(
            mapOf("u" to FilledValue.USERNAME, "n" to FilledValue.PASSWORD), account.placesFor(filled()),
        )
        val username = wish(kind = FormKind.USERNAME_ONLY, password = null).form
        assertEquals(mapOf("u" to FilledValue.USERNAME), username.placesFor(filled()))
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
