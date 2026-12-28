package no.rosbach.pass.app.fill

/**
 * A part of a screen, as Android tells about it, without Android's types. [id] is only handed back.
 *
 * [host] and [isSecure] are what the node itself says, as it says it, and null when it says nothing. Don't fill them in
 * from its parent: [FormReader] does that, and has to know which it was. A node with only [isSecure] shows a page that
 * has no host, such as a `data:` address.
 *
 * [hints] are Android's, which have the parts of `autocomplete` for a web page. [inputType] has the bits of Android's
 * `InputType`. [label] is what the user sees as the name of the field, and [text] what is in it, which may be a
 * password. So [toString] has neither that nor anything else that a page or an app wrote.
 */
class FormNode<Id>(
    val id: Id?,
    val host: String?,
    val isSecure: Boolean?,
    val hints: List<String>,
    val htmlTag: String?,
    val htmlAttributes: Map<String, String>,
    val inputType: Int,
    val idEntry: String?,
    val label: String?,
    val text: String?,
    val isFocused: Boolean,
    val isVisible: Boolean,
    val children: List<FormNode<Id>>,
) {
    override fun toString(): String = "FormNode(${children.size} children)"
}

enum class FormKind {
    /** With [LoginForm.password], and [LoginForm.username] if there is a field for it. */
    LOGIN,

    /** The password is asked for on the next page. */
    USERNAME_ONLY,

    /** [LoginForm.newPasswords] has the field, and the one for its repetition if there is one. */
    NEW_PASSWORD,

    /** As [NEW_PASSWORD], with the one that is used until now in [LoginForm.password]. */
    CHANGE_PASSWORD,
}

/**
 * The fields that belong together, all from the same site.
 *
 * [host] is null for the fields of an app itself, and else what
 * [normalizedHost][no.rosbach.pass.core.site.normalizedHost] gave. [isSecure] is null when that isn't known.
 * [typedUsername], [typedPassword] and [typedNewPassword] are what is in the fields already, and aren't in [toString].
 * Android only tells that when the user wants to save it. Before that, they are null, whatever is in the fields.
 *
 * **String exposure:** the two passwords are strings, as Android gives them.
 */
class LoginForm<Id>(
    val kind: FormKind,
    val host: String?,
    val isSecure: Boolean?,
    val username: Id?,
    val password: Id?,
    val newPasswords: List<Id>,
    val typedUsername: String?,
    val typedPassword: String? = null,
    val typedNewPassword: String? = null,
) {
    override fun toString(): String = "LoginForm($kind, $host)"
}
