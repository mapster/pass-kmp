package no.rosbach.pass.app.fill

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.FillTarget

/** What a login form in another app wants, read from its screen. [Id] is as in [FormNode]. */
class FillWish<Id>(val target: FillTarget, val form: LoginForm<Id>) {
    /** Whether it is the same form, for the same site and app, as when it was read before. */
    fun isAs(other: FillWish<Id>): Boolean = target == other.target && form.kind == other.form.kind &&
        form.username == other.form.username && form.password == other.form.password &&
        form.newPasswords == other.form.newPasswords
}

/**
 * What a suggestion stands for: a new password when it [isNew], and else [entry], which is null for the one that opens
 * the search.
 */
class FillOffer<Id>(val wish: FillWish<Id>, val entry: EntryName?, val isNew: Boolean = false)

/**
 * The entry that was offered by [number], if that was for the form that is there now. Null opens the search: also when
 * the process has ended since, or when it is another form.
 */
fun <Id> Offers<FillOffer<Id>>.entryFor(number: Long, wish: FillWish<Id>): EntryName? = offerFor(number, wish)?.entry

/**
 * Whether a new password was offered by [number], for the form that is there now. When that isn't known any more, it is
 * so for a form that has only fields for a new one.
 */
fun <Id> Offers<FillOffer<Id>>.isNewFor(number: Long, wish: FillWish<Id>): Boolean =
    offerFor(number, wish)?.isNew ?: (wish.form.kind == FormKind.NEW_PASSWORD)

private fun <Id> Offers<FillOffer<Id>>.offerFor(number: Long, wish: FillWish<Id>): FillOffer<Id>? =
    find(number)?.takeIf { it.wish.isAs(wish) }

/** One of the values in [Filled]. */
enum class FilledValue { USERNAME, PASSWORD, OLD_PASSWORD }

/**
 * Which field gets which value of [filled], as far as that has them. All fields for a new password get the same.
 *
 * For a login that was just saved, a user name that is known to be typed stays, see [LoginForm.typedUsername]. But
 * Android gives a fill nothing of what was typed, so at a fill that is always null, and the user name that was saved
 * takes the place of the one in the form. The old password is only known when one was replaced.
 */
fun <Id> LoginForm<Id>.placesFor(filled: Filled): Map<Id, FilledValue> = buildMap {
    fun put(field: Id?, value: FilledValue, isThere: Boolean) {
        if (field != null && isThere) put(field, value)
    }
    val isNew = filled.isNew
    val isUsernameWanted = filled.username != null && (!isNew || typedUsername == null)
    put(username, FilledValue.USERNAME, isUsernameWanted)
    if (isNew) put(password, FilledValue.OLD_PASSWORD, filled.oldPassword != null && typedPassword == null)
    else put(password, FilledValue.PASSWORD, filled.password != null)
    // One that is there already is for the field of the old one, when there is such a field.
    if (isNew || kind == FormKind.NEW_PASSWORD) {
        for (field in newPasswords) put(field, FilledValue.PASSWORD, filled.password != null)
    }
}

/**
 * Whether [caller], which is who gets the answer, is the app that the screen is said to be of. Only that is certain
 * about [caller], and any app can say what it likes about a screen. It is null when Android knows of nobody.
 */
fun isAskedBy(caller: String?, screenOf: String?): Boolean = caller != null && caller == screenOf
