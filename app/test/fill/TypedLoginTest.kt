package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class TypedLoginTest {
    private val app = AppId("com.example.browser", "a".repeat(64))
    private val site = FillTarget.Website("example.com", isSecure = true, app)

    private class SettableClock : Clock {
        var time = Instant.fromEpochSeconds(1_800_000_000)
        override fun now() = time
    }

    private val clock = SettableClock()

    private fun login(password: String = "secret") = TypedLogin(site, "alice", password.toCharArray())
    private fun TypedLogin.isWiped() = password.all { it == '\u0000' }
    private fun TestScope.pass(time: Duration) {
        clock.time += time
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun `what was typed is taken once, by its number`() = runTest {
        val logins = TypedLogins(clock, backgroundScope, testScheduler.timeSource)
        val [one, other] = listOf(login("one"), login("other"))
        val [first, second] = listOf(logins.put(one), logins.put(other))
        assertNotEquals(first, second)
        assertEquals(other, logins.take(second))
        assertNull(logins.take(second))
        assertEquals(one, logins.take(first))
        // Whoever has it keeps it.
        pass(100.seconds)
        assertFalse(one.isWiped() || other.isWiped())
        assertFalse("alice" in "$one" || "one" in "$one")
    }

    @Test
    fun `it is wiped after a minute`() = runTest {
        val logins = TypedLogins(clock, backgroundScope, testScheduler.timeSource)
        val login = login()
        val number = logins.put(login)
        pass(59.seconds)
        assertFalse(login.isWiped())
        pass(2.seconds)
        assertTrue(login.isWiped())
        assertNull(logins.take(number))
    }

    @Test
    fun `it is wiped when the phone has slept, and when the app ends`() = runTest {
        val logins = TypedLogins(clock, backgroundScope, testScheduler.timeSource)
        val [slept, taken] = listOf(login(), login())
        val _ = logins.put(slept)
        val number = logins.put(taken)
        clock.time += 61.seconds
        assertNull(logins.take(number))
        assertTrue(taken.isWiped())
        assertFalse(slept.isWiped())
        logins.clearIfDue()
        assertTrue(slept.isWiped())

        val scope = CoroutineScope(Dispatchers.Unconfined)
        val ended = login()
        val _ = TypedLogins(clock, scope).put(ended)
        scope.cancel()
        assertTrue(ended.isWiped())
    }

    private fun page(
        kind: FormKind,
        username: String? = null,
        password: String? = null,
        new: String? = null,
        target: FillTarget = site,
    ) = FillWish(target, LoginForm(kind, "example.com", true, "u", "p", listOf("n"), username, password, new))

    private fun typed(vararg pages: FillWish<*>): Triple<FillTarget, String?, String>? =
        typedLogin(pages.toList()) { one, other -> one.substringAfter('.') == other.substringAfter('.') }
            ?.let { Triple(it.target, it.username, it.password.concatToString()) }

    @Test
    fun `the password is that of the last page that has one, and never the old one of a change`() {
        assertEquals(Triple(site, "alice", " pw "), typed(page(FormKind.LOGIN, "alice", " pw ")))
        assertEquals(
            Triple(site, "alice", "new"), typed(page(FormKind.CHANGE_PASSWORD, "alice", "old", "new")),
        )
        assertNull(typed(page(FormKind.CHANGE_PASSWORD, "alice", "old")))
        assertEquals(
            Triple(site, null, "second"),
            typed(page(FormKind.LOGIN, password = "first"), page(FormKind.NEW_PASSWORD, new = "second")),
        )
        // An empty one after it, as when the site shows the form again.
        assertEquals(
            Triple(site, "alice", "pw"), typed(page(FormKind.LOGIN, "alice", "pw"), page(FormKind.LOGIN, "bob")),
        )
        assertNull(typed(page(FormKind.USERNAME_ONLY, "alice")))
        assertNull(typed())
    }

    @Test
    fun `it is told whether it was typed to log in`() {
        fun isLogin(page: FillWish<*>) = assertNotNull(typedLogin(listOf(page)) { _, _ -> false }).isLogin
        assertTrue(isLogin(page(FormKind.LOGIN, "alice", "pw")))
        assertFalse(isLogin(page(FormKind.NEW_PASSWORD, new = "pw")))
        assertFalse(isLogin(page(FormKind.CHANGE_PASSWORD, "alice", "old", "new")))
    }

    @Test
    fun `the user name of an earlier page counts when that is of the same site and app`() {
        val password = page(FormKind.LOGIN, password = "pw", target = site.copy(host = "login.example.com"))
        fun username(target: FillTarget) =
            assertNotNull(typed(page(FormKind.USERNAME_ONLY, "alice", target = target), password)).second
        assertEquals("alice", username(site.copy(host = "www.example.com")))
        assertNull(username(site.copy(host = "www.other.net")))
        assertNull(username(site.copy(browser = app.copy(certificate = "b".repeat(64)))))
        assertNull(username(FillTarget.Claimed(app, "login.example.com", isSecure = true)))
        assertNull(username(FillTarget.App(app)))
        // Nor does one that comes after it.
        assertNull(assertNotNull(typed(password, page(FormKind.USERNAME_ONLY, "alice"))).second)
    }
}
