package no.rosbach.pass.app.fill

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.FillTarget

/** What a login form in another app wants, read from its screen. [Id] is as in [FormNode]. */
class FillWish<Id>(val target: FillTarget, val form: LoginForm<Id>) {
    /** Whether it is the same form, for the same site and app, as when it was read before. */
    fun isAs(other: FillWish<Id>): Boolean = target == other.target && form.kind == other.form.kind &&
        form.username == other.form.username && form.password == other.form.password
}

/** What a suggestion stands for. [entry] is null for the one that opens the search. */
class FillOffer<Id>(val wish: FillWish<Id>, val entry: EntryName?)

/**
 * The entry that was offered by [number], if that was for the form that is there now. Null opens the search: also when
 * the process has ended since, or when it is another form.
 */
fun <Id> Offers<FillOffer<Id>>.entryFor(number: Long, wish: FillWish<Id>): EntryName? =
    find(number)?.takeIf { it.wish.isAs(wish) }?.entry

/**
 * Whether [caller], which is who gets the answer, is the app that the screen is said to be of. Only that is certain
 * about [caller], and any app can say what it likes about a screen. It is null when Android knows of nobody.
 */
fun isAskedBy(caller: String?, screenOf: String?): Boolean = caller != null && caller == screenOf
