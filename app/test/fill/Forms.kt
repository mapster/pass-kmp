package no.rosbach.pass.app.fill

/**
 * Forms as [FormNode]s, with names as IDs.
 *
 * Those under "From the trial" have the pages and the native form that were tried on a virtual phone with Android 17.
 * Their fields, types, hints and placeholders are from there. What Android said about them wasn't kept word by word,
 * only that a web view gives the host, the scheme, the HTML attributes and the hints. So how the nodes are nested,
 * where the focus is, and which attributes there are besides `name` and `type`, is made up here. The host is another
 * one. All other forms are made up altogether.
 */
internal object Forms {
    const val TEXT = 0x1
    const val EMAIL = 0x21
    const val PASSWORD = 0x81
    const val VISIBLE_PASSWORD = 0x91
    const val PIN = 0x12
    const val URI = 0x11
    const val PHONE = 0x3

    // From the trial.

    /** `web/login.html` */
    fun trialLogin(focused: String? = "u") = window(
        page(
            "example.com",
            input("u", "email", "username", label = "user", focused = focused == "u"),
            input("p", "password", "current-password", label = "pass", focused = focused == "p"),
        ),
    )

    /** `web/signup.html` */
    fun trialSignup() = window(
        page(
            "example.com",
            input("u", "email", label = "mail"),
            input("p", "password", "new-password", label = "pass", focused = true),
            input("p2", "password", "new-password", label = "again"),
        ),
    )

    /** The activity `Form` */
    fun trialNative() = window(
        native("user", TEXT, "username", label = "user", focused = true),
        native("pass", PASSWORD, "password", label = "pass"),
    )

    // Made up.

    fun window(vararg children: FormNode<String>) = node(children = children.toList())

    /** A form in a web view, which has the host itself. */
    fun page(host: String?, vararg children: FormNode<String>, secure: Boolean? = true, focused: Boolean = false) =
        node(host = host, secure = secure, tag = "form", focused = focused, children = children.toList())

    /** A document whose fields aren't in a form. */
    fun document(host: String?, vararg children: FormNode<String>, secure: Boolean? = true) =
        node(host = host, secure = secure, children = children.toList())

    fun form(vararg children: FormNode<String>) = node(tag = "form", children = children.toList())

    /** [name] is also the ID. */
    fun input(
        name: String,
        type: String? = "text",
        autocomplete: String? = null,
        label: String? = null,
        text: String? = null,
        focused: Boolean = false,
        visible: Boolean = true,
        host: String? = null,
        secure: Boolean? = null,
    ) = node(
        id = name, host = host, secure = secure, hints = autocomplete?.split(" ").orEmpty(), tag = "input",
        attributes = listOfNotNull("name" to name, type?.let { "type" to it }).toMap(), label = label, text = text,
        focused = focused, visible = visible,
    )

    /** [name] is the ID, and the name of it in the app too. */
    fun native(
        name: String,
        inputType: Int,
        vararg hints: String,
        label: String? = null,
        text: String? = null,
        focused: Boolean = false,
    ) = node(
        id = name, hints = hints.toList(), inputType = inputType, idEntry = name, label = label, text = text,
        focused = focused,
    )

    fun node(
        id: String? = null,
        host: String? = null,
        secure: Boolean? = null,
        hints: List<String> = emptyList(),
        tag: String? = null,
        attributes: Map<String, String> = emptyMap(),
        inputType: Int = 0,
        idEntry: String? = null,
        label: String? = null,
        text: String? = null,
        focused: Boolean = false,
        visible: Boolean = true,
        children: List<FormNode<String>> = emptyList(),
    ) = FormNode(
        id, host, secure, hints, tag, attributes, inputType, idEntry, label, text, focused, visible, children,
    )
}
