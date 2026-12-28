package no.rosbach.pass.app.fill

import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.search.SearchHit
import no.rosbach.pass.core.site.FillTarget

/** What a [FillModel] shows, and in the end what came of it. */
sealed interface FillState {
    /**
     * The user searches for the entry. For an empty [query], the entries for the site or app come first. [hits] is null
     * until it is known what there is, and in which order.
     */
    data class Choosing(val hits: List<SearchHit>?, val query: String) : FillState

    /** The user is asked whether to fill in [entry]. */
    data class Confirming(val entry: EntryName, val question: FillQuestion) : FillState

    /** [entry] is being decrypted, or about to be. */
    data class Opening(val entry: EntryName, val phase: QuickPhase) : FillState

    data class Failed(val entry: EntryName, val error: CopyError) : FillState

    /**
     * [entry] is ready to be filled in. The key is still there, and that is used to push the changes that only this
     * phone has. It is [Done] when they are pushed, and when they can't be.
     */
    data class Sending(val entry: EntryName) : FillState

    /** The end: this is to be filled in. */
    class Done(val filled: Filled) : FillState

    /** The end: the user doesn't want the suggested entry after all. */
    data object Cancelled : FillState
}

/** The app that has the form. */
val FillTarget.packageName: String
    get() = when (this) {
        is FillTarget.Website -> browser.packageName
        is FillTarget.App -> id.packageName
        is FillTarget.Claimed -> id.packageName
    }

/** Whether others can read what is sent to it, or may be able to. An app doesn't say. */
val FillTarget.isInsecure: Boolean
    get() = when (this) {
        is FillTarget.Website -> isSecure != true
        is FillTarget.Claimed -> isSecure != true
        is FillTarget.App -> false
    }

/**
 * Why the user is asked before [entry] is filled in for [target]: with [isGuess], since it may be the wrong one, and
 * with [isInsecure], since others can read what is sent to the site, or may be able to. At least one of them is so.
 */
data class FillQuestion(
    val target: FillTarget,
    val entry: EntryName,
    val form: FormKind,
    val isGuess: Boolean,
    val isInsecure: Boolean,
)

/**
 * The values of [entry] that the form gets. **[username] and [password] go to Android as they are, and nowhere else.**
 * [username] is null when the entry has none, and [password] when the form didn't ask for it. With [isRemembered], the
 * entry is offered first from now on, as the user has chosen it. `clear()` wipes the passwords.
 *
 * With [isNew], [password] was just saved, and is for the fields for a new one. [oldPassword] is the one that it has
 * replaced in the entry, or null when that is a new one too.
 */
class Filled(
    val entry: EntryName,
    val username: String?,
    val password: CharArray?,
    val isRemembered: Boolean,
    val isNew: Boolean = false,
    val oldPassword: CharArray? = null,
) {
    fun clear() {
        password?.fill('\u0000')
        oldPassword?.fill('\u0000')
    }

    override fun toString(): String = "Filled"
}
