package no.rosbach.pass.app.fill

/**
 * Forms as [FormNode]s, with names as IDs.
 *
 * Those under "From the trial" have the pages and the native form that were tried on a virtual phone with Android 17.
 * Their fields, types, hints and placeholders are from there. What Android said about them wasn't kept word by word,
 * only that a web view gives the host, the scheme, the HTML attributes and the hints. So how the nodes are nested,
 * where the focus is, and which attributes there are besides `name` and `type`, is made up here. The host is another
 * one.
 *
 * Those under "Recorded" are what a virtual phone with Android 17 really said about the forms of `androidTestApp`, with
 * the web view of Chromium: how the nodes are nested, their hosts, hints and attributes, and where the focus is. Only
 * the IDs are names here, without those attributes that say what Chromium thinks of a field, and
 * `localhost` is `example.com`, and `127.0.0.1` is `other.example`. The pages were `http`.
 *
 * All other forms are made up altogether.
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

    // Recorded.

    /** `NativeFormActivity` */
    fun recordedNative() = window(
        node("u", hints = listOf("username"), inputType = TEXT, label = "Native user", focused = true),
        node("p", hints = listOf("password", "passwordAuto"), inputType = VISIBLE_PASSWORD, label = "Native password"),
    )

    /** `<form><input name=u id=ui autocomplete=username><input name=p type=password autocomplete=current-password>` */
    fun recordedLogin(focused: String) = recordedPage(
        recordedField("u", "text", "username", label = "user", id = "ui", host = "example.com", focused = focused),
        recordedField(
            "p", "password", "current-password", label = "pass", host = "example.com", focused = focused,
        ),
    )

    /** Only types, no form, and a password field that isn't displayed. */
    fun recordedPlain() = recordedPage(
        recordedField("mail", "email", label = "user", host = "example.com", focused = "mail"),
        recordedField("p", "password", label = "pass", host = "example.com", focused = "mail"),
        recordedField("honey", "password", label = "", host = "example.com", focused = "mail", visible = false),
    )

    /** The same form in a frame. [host] is that of the frame, or null when it is sandboxed, so that it has none. */
    fun recordedFrame(host: String?) = recordedPage(
        recordedField("u", "text", "username", label = "user", id = "ui", host = host, focused = "p"),
        recordedField("p", "password", "current-password", label = "pass", host = host, focused = "p"),
    )

    /** A form with the user name, and in it a frame from another site with the password. Chromium makes it one form. */
    fun recordedSplit(focused: String) = recordedPage(
        recordedField("u", "text", "username", label = "user", host = "example.com", focused = focused),
        recordedField("p", "password", label = "pass", host = "other.example", focused = focused),
    )

    /** The web view itself is always the form, has the host of the page, and the focus too. */
    private fun recordedPage(vararg fields: FormNode<String>) = window(
        node(
            "web", host = "example.com", secure = false, tag = "form", attributes = mapOf("name" to ""),
            focused = true, children = fields.toList(),
        ),
    )

    private fun recordedField(
        name: String,
        type: String,
        vararg hints: String,
        label: String,
        id: String = "",
        host: String?,
        focused: String,
        visible: Boolean = true,
    ) = node(
        name, host = host, secure = host?.let { false }, hints = hints.toList(), tag = "input",
        attributes = mapOf(
            "name" to name, "type" to type, "label" to label, "id" to id,
            "visibility" to if (visible) "visible" else "invisible", "maxlength" to "-1",
        ),
        label = label, focused = focused == name, visible = visible,
    )

    // Made up.

    fun window(vararg children: FormNode<String>) = node(children = children.toList())

    /** A form in a web view, which has the host itself. So have all fields in it that have no other. */
    fun page(host: String?, vararg children: FormNode<String>, secure: Boolean? = true, focused: Boolean = false) =
        node(
            host = host, secure = secure, tag = "form", focused = focused,
            children = children.map { it.on(host, secure) },
        )

    /** A document whose fields aren't in a form. */
    fun document(host: String?, vararg children: FormNode<String>, secure: Boolean? = true) =
        node(host = host, secure = secure, children = children.map { it.on(host, secure) })

    private fun FormNode<String>.on(host: String?, secure: Boolean?): FormNode<String> {
        if (this.host != null || isSecure != null) return this
        val isField = htmlTag.equals("input", ignoreCase = true)
        return node(
            id, host.takeIf { isField }, secure.takeIf { isField }, hints, htmlTag, htmlAttributes, inputType, idEntry,
            label, text, isFocused, isVisible, children.map { it.on(host, secure) },
        )
    }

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
