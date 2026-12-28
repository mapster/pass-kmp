package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import no.rosbach.pass.app.Deadline
import no.rosbach.pass.core.site.FillTarget
import java.security.SecureRandom
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/** What the user typed in a form in another app. Whoever has it wipes it with [clear], or hands [password] on. */
class TypedLogin(
    val target: FillTarget,
    val username: String?,
    val password: CharArray,
    /** Whether it was typed to log in, and so isn't a new password that the site may refuse. */
    val isLogin: Boolean = false,
) {
    fun clear() = password.fill('\u0000')

    override fun toString(): String = "TypedLogin"
}

/**
 * What was typed, on its way from the autofill service to the window that asks what to do with it. Only the number goes
 * through Android. Each is taken once, and wiped after a minute, by the [clock] or the [timeSource], whichever says so
 * first. Can be used on any thread.
 */
class TypedLogins(
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private class Kept(val login: TypedLogin, val deadline: Deadline)

    private val random = SecureRandom()
    private val kept = HashMap<Int, Kept>()

    /** Takes over [login], and gives the number for [take]. */
    fun put(login: TypedLogin): Int {
        val next = Kept(login, Deadline(clock, timeSource, KEPT_FOR))
        val number = synchronized(kept) {
            generateSequence { random.nextInt() }.first { it !in kept }.also { kept[it] = next }
        }
        val clearing = scope.launch { next.deadline.await() }
        // Also when the scope has ended.
        val _ = clearing.invokeOnCompletion { remove(number)?.login?.clear() }
        return number
    }

    /** Gives it to the caller, who wipes it. Null when there is none, or not any more. */
    fun take(number: Int): TypedLogin? {
        val found = remove(number) ?: return null
        if (!found.deadline.hasCome()) return found.login
        found.login.clear()
        return null
    }

    /** Wipes those whose time is over, for when the phone wakes up. */
    fun clearIfDue() {
        val due = synchronized(kept) { kept.filterValues { it.deadline.hasCome() }.keys.toList() }
        for (number in due) remove(number)?.login?.clear()
    }

    private fun remove(number: Int): Kept? = synchronized(kept) { kept.remove(number) }

    private companion object {
        val KEPT_FOR = 1.minutes
    }
}

/**
 * The login that was typed in [pages], which are the screens of one app as they were left, the oldest first. Null when
 * no password was typed. When the page with the password has no user name, that of an earlier page of [the same
 * site][isSameSite] counts.
 *
 * **String exposure:** Android gives what was typed as a `CharSequence`, and [LoginForm] has it as a `String`.
 */
fun typedLogin(pages: List<FillWish<*>>, isSameSite: (String, String) -> Boolean): TypedLogin? {
    val last = pages.indexOfLast { it.form.passwordToSave != null }
    val page = pages.getOrNull(last) ?: return null
    val username = page.form.typedUsername
        ?: pages.take(last).filter { isSameLogin(it.target, page.target, isSameSite) }
            .lastOrNull { it.form.typedUsername != null }?.form?.typedUsername
    val password = checkNotNull(page.form.passwordToSave).toCharArray()
    return TypedLogin(page.target, username, password, isLogin = page.form.kind == FormKind.LOGIN)
}

/** The one that is used from now on. The old one of a change is none. */
private val LoginForm<*>.passwordToSave: String?
    get() = when (kind) {
        FormKind.LOGIN -> typedPassword
        FormKind.NEW_PASSWORD, FormKind.CHANGE_PASSWORD -> typedNewPassword
        FormKind.USERNAME_ONLY -> null
    }

private fun isSameLogin(one: FillTarget, other: FillTarget, isSameSite: (String, String) -> Boolean): Boolean = when {
    one is FillTarget.Website && other is FillTarget.Website ->
        one.browser == other.browser && isSameSite(one.host, other.host)
    one is FillTarget.Claimed && other is FillTarget.Claimed -> one.id == other.id && isSameSite(one.host, other.host)
    else -> one == other
}
