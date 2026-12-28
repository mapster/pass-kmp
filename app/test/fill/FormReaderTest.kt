package no.rosbach.pass.app.fill

import no.rosbach.pass.app.fill.FormKind.CHANGE_PASSWORD
import no.rosbach.pass.app.fill.FormKind.LOGIN
import no.rosbach.pass.app.fill.FormKind.NEW_PASSWORD
import no.rosbach.pass.app.fill.FormKind.USERNAME_ONLY
import no.rosbach.pass.app.fill.Forms.document
import no.rosbach.pass.app.fill.Forms.form
import no.rosbach.pass.app.fill.Forms.input
import no.rosbach.pass.app.fill.Forms.native
import no.rosbach.pass.app.fill.Forms.node
import no.rosbach.pass.app.fill.Forms.page
import no.rosbach.pass.app.fill.Forms.window
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime

class FormReaderTest {
    private fun read(vararg windows: FormNode<String>) = FormReader().read(windows.toList())

    private fun assertForm(
        kind: FormKind,
        username: String?,
        password: String?,
        vararg new: String,
        host: String? = "example.com",
        secure: Boolean? = host?.let { true },
        form: LoginForm<String>?,
    ) {
        assertNotNull(form)
        assertEquals(
            listOf(kind, host, secure, username, password, new.toList()),
            listOf(form.kind, form.host, form.isSecure, form.username, form.password, form.newPasswords),
        )
    }

    @Test
    fun `a login form with autocomplete`() {
        assertForm(LOGIN, "u", "p", form = read(Forms.trialLogin()))
        assertForm(LOGIN, "u", "p", form = read(Forms.trialLogin(focused = "p")))
        assertForm(
            LOGIN, "a", "b",
            form = read(
                window(
                    page(
                        "example.com",
                        input("a", "text", "section-one username webauthn"),
                        input("c", "email"),
                        // Shown by the user.
                        input("b", "text", "Current-Password", focused = true),
                    ),
                ),
            ),
        )
        // Some give only the attribute.
        val attributes = mapOf("AutoComplete" to "username", "type" to "text")
        assertForm(
            USERNAME_ONLY, "a", null,
            form = read(page("example.com", node(id = "a", tag = "INPUT", attributes = attributes))),
        )
    }

    @Test
    fun `a login form with only types`() {
        assertForm(
            LOGIN, "a", "b",
            form = read(page("example.com", input("a", "email"), input("c"), input("b", "password", focused = true))),
        )
        assertForm(LOGIN, null, "b", form = read(page("example.com", input("b", "password", focused = true))))
    }

    @Test
    fun `a native form with hints, and one with only input types`() {
        assertForm(LOGIN, "user", "pass", host = null, form = read(Forms.trialNative()))
        assertForm(
            LOGIN, "a", "b", host = null,
            form = read(window(native("a", Forms.EMAIL, focused = true), native("b", Forms.PASSWORD))),
        )
        // A password that the user has made visible, and one that is only told by the hint.
        assertForm(
            LOGIN, "a", "passord", host = null,
            form = read(window(native("a", Forms.EMAIL), native("passord", Forms.VISIBLE_PASSWORD, focused = true))),
        )
        assertForm(
            LOGIN, "a", "b", host = null,
            form = read(window(native("a", 0, "emailAddress"), native("b", 0, "password", focused = true))),
        )
    }

    @Test
    fun `only a user name`() {
        for (hint in listOf("username", "email", "emailAddress")) {
            assertForm(
                USERNAME_ONLY, "a", null, form = read(page("example.com", input("a", "text", hint, focused = true))),
            )
        }
        // Neither the type nor the name is enough.
        assertNull(read(page("example.com", input("username", "email", focused = true))))
        assertNull(read(window(native("username", Forms.EMAIL, focused = true))))
        // Somebody wants to be written to.
        assertNull(
            read(page("example.com", input("a", "email", "email", focused = true), input("message", "textarea"))),
        )
        // The password is there, and visible.
        assertNull(
            read(page("example.com", input("a", "email", "username", focused = true), input("password", "text"))),
        )
    }

    @Test
    fun `a new password, and its repetition`() {
        assertForm(NEW_PASSWORD, "u", null, "p", "p2", form = read(Forms.trialSignup()))
        assertForm(
            NEW_PASSWORD, null, null, "a", form = read(page("example.com", input("a", "password", "new-password"))),
        )
        assertForm(
            NEW_PASSWORD, null, null, "a",
            form = read(page("example.com", input("a", "password", label = "Nytt passord"))),
        )
        // The hint is only on the repetition.
        assertForm(
            NEW_PASSWORD, null, null, "a", "b",
            form = read(
                page(
                    "example.com",
                    input("a", "password", focused = true),
                    input("b", "password", "new-password", label = "Gjenta passordet"),
                ),
            ),
        )
        // The user name may be last.
        assertForm(
            NEW_PASSWORD, "c", null, "a", "b",
            form = read(
                page(
                    "example.com", input("a", "password"), input("b", "password"), input("c", "email", focused = true),
                ),
            ),
        )
    }

    @Test
    fun `asking for the password once more isn't a new one`() {
        for (label in listOf("Confirm your password", "Bekreft passordet", "Skriv passordet på nytt")) {
            assertForm(
                LOGIN, null, "a",
                form = read(page("example.com", input("a", "password", label = label, focused = true))),
            )
        }
    }

    @Test
    fun `changing a password`() {
        assertForm(
            CHANGE_PASSWORD, null, "a", "b", "c",
            form = read(
                page(
                    "example.com",
                    input("a", "password", "current-password", focused = true),
                    input("b", "password", "new-password"),
                    input("c", "password", "new-password"),
                ),
            ),
        )
        assertForm(
            CHANGE_PASSWORD, null, "a", "b", "c",
            form = read(page("example.com", input("a", "password"), input("b", "password"), input("c", "password"))),
        )
        assertForm(
            CHANGE_PASSWORD, null, "a", "b", host = null,
            form = read(
                window(
                    native("a", Forms.PASSWORD, label = "NÅVÆRENDE PASSORD"),
                    native("b", Forms.PASSWORD, label = "Nytt passord"),
                ),
            ),
        )
        // What is before it may be anything here, such as the name that others see.
        assertForm(
            CHANGE_PASSWORD, null, "a", "b",
            form = read(
                page(
                    "example.com", input("nick"), input("a", "password", "current-password"),
                    input("b", "password", "new-password"),
                ),
            ),
        )
    }

    @Test
    fun `password fields that don't fit together are none`() {
        fun passwords(vararg autocomplete: String?) = read(
            page("example.com", *autocomplete.mapIndexed { i, it -> input("p$i", "password", it) }.toTypedArray()),
        )
        assertNull(passwords("current-password", "current-password"))
        assertNull(passwords(null, "current-password"))
        assertNull(passwords("new-password", "new-password", "new-password"))
        assertNull(passwords(null, null, null, null))
        // The last one may be the one that is used until now.
        assertNull(passwords("new-password", null))
        assertNull(passwords(null, "new-password", null))
        assertNull(passwords(null, null, "new-password"))
    }

    @Test
    fun `two password fields without hints are a new password`() {
        assertForm(
            NEW_PASSWORD, "u", null, "a", "b",
            form = read(
                page(
                    "example.com", input("u", "email"), input("a", "password", focused = true), input("b", "password"),
                ),
            ),
        )
    }

    @Test
    fun `a search field, a one-time code, a card number and a chat aren't logins`() {
        val others = listOf(
            input("q", "search", focused = true),
            input("a", "text", label = "Søk", focused = true),
            input("a", "text", "one-time-code", focused = true),
            input("a", "password", "one-time-code", focused = true),
            input("a", "password", label = "One-time password", focused = true),
            input("a", "password", label = "Engangskode", focused = true),
            input("a", "text", "cc-number", focused = true),
            input("a", "password", "cc-csc", focused = true),
            input("cvc", "password", focused = true),
            input("a", "tel", "tel", focused = true),
            input("a", "textarea", label = "Message", focused = true),
        )
        for (other in others) assertNull(read(page("example.com", other)), "${other.hints} ${other.label}")
        val natives = listOf(
            native("a", Forms.PHONE, "phone", focused = true),
            native("a", Forms.PIN, focused = true),
            native("a", Forms.PASSWORD, "smsOTPCode", focused = true),
            native("a", Forms.TEXT, "creditCardNumber", focused = true),
            native("a", 0x20041, label = "Message", focused = true),
            native("a", Forms.VISIBLE_PASSWORD, focused = true),
        )
        for (other in natives) assertNull(read(window(other)), "${other.hints} ${other.inputType}")
        // In the same form as a login, they aren't part of it, and nothing is offered while one of them is used.
        fun login(isCode: Boolean) = read(
            page(
                "example.com", input("u", "text"), input("search"), input("p", "password", focused = !isCode),
                input("code", "text", "one-time-code", focused = isCode),
            ),
        )
        assertForm(LOGIN, "u", "p", form = login(isCode = false))
        assertNull(login(isCode = true))
    }

    @Test
    fun `a hidden password field doesn't count`() {
        assertForm(
            USERNAME_ONLY, "a", null,
            form = read(
                page(
                    "example.com", input("a", "email", "username", focused = true),
                    input("b", "password", "current-password", visible = false),
                ),
            ),
        )
        // Nor does one in something that is hidden.
        assertNull(read(node(visible = false, children = listOf(page("example.com", input("b", "password"))))))
        assertNull(read(page("example.com", input("b", "hidden", "current-password"))))
    }

    @Test
    fun `a frame from another site has its own form, and only its fields`() {
        fun page(focused: String?) = window(
            document(
                "Example.com.",
                input("u", "text", focused = focused == "u"),
                node(
                    children = listOf(
                        document(
                            "other.example",
                            input("frameUser", "text", focused = focused == "frameUser"),
                            node(children = listOf(input("framePassword", "password"))),
                            secure = false,
                        ),
                    ),
                ),
                input("p", "password", focused = focused == "p"),
            ),
        )
        assertForm(LOGIN, "u", "p", form = read(page("u")))
        assertForm(LOGIN, "u", "p", form = read(page("p")))
        assertForm(
            LOGIN, "frameUser", "framePassword", host = "other.example", secure = false,
            form = read(page("frameUser")),
        )
        // It can't be told which one is meant.
        assertNull(read(page(null)))
    }

    @Test
    fun `the forms that Android was recorded with`() {
        assertForm(LOGIN, "u", "p", host = null, form = read(Forms.recordedNative()))
        for (focused in listOf("u", "p")) {
            assertForm(LOGIN, "u", "p", secure = false, form = read(Forms.recordedLogin(focused)))
        }
        assertForm(LOGIN, "mail", "p", secure = false, form = read(Forms.recordedPlain()))
        assertForm(LOGIN, "u", "p", secure = false, form = read(Forms.recordedFrame("example.com")))
        assertForm(
            LOGIN, "u", "p", host = "other.example", secure = false, form = read(Forms.recordedFrame("other.example")),
        )
        assertForm(USERNAME_ONLY, "u", null, secure = false, form = read(Forms.recordedSplit("u")))
        assertForm(
            LOGIN, null, "p", host = "other.example", secure = false, form = read(Forms.recordedSplit("p")),
        )
    }

    @Test
    fun `a field that doesn't say its host is of no site, as in a sandboxed frame`() {
        assertNull(read(Forms.recordedFrame(host = null)))
    }

    @Test
    fun `a field of another site between them is left out, also when only it has a host`() {
        assertForm(
            LOGIN, null, "p",
            form = read(
                page(
                    "example.com", input("u", "email", host = "other.example"), input("p", "password", focused = true),
                ),
            ),
        )
        // The same site, but anyone on the network can have changed it.
        assertForm(
            LOGIN, null, "p",
            form = read(
                document(
                    "example.com", document("example.com", input("u", "email"), secure = false),
                    input("p", "password", focused = true),
                ),
            ),
        )
    }

    @Test
    fun `a page without a host that can be used has no form`() {
        for (host in listOf("example.com:8443", "alice@example.com", "[2001:db8::1]", "", "exa mple.com")) {
            assertNull(read(page(host, input("p", "password", "current-password", focused = true))), host)
            // It isn't of the site around it.
            assertNull(
                read(document("example.com", page(host, input("p", "password", focused = true)))), "a frame of $host",
            )
        }
        // Such as a `data:` address, which has a scheme and no host.
        assertNull(
            read(document("example.com", page(null, input("p", "password", focused = true), secure = false))),
        )
        // Nor is it a form of the app.
        assertNull(read(page(null, input("p", "password", focused = true), secure = null)))
        assertForm(
            LOGIN, "user", "pass", host = null,
            form = read(window(page(null, input("p", "password"), secure = null), Forms.trialNative())),
        )
    }

    @Test
    fun `a native field beside a web view isn't part of the page`() {
        fun browser(address: Boolean) = window(
            native("address", Forms.URI, focused = address),
            native("find", Forms.EMAIL),
            page("example.com", input("p", "password", focused = !address)),
        )
        assertForm(LOGIN, null, "p", form = read(browser(address = false)))
        assertNull(read(browser(address = true)))
        // The other way around, the page has nothing for the app.
        assertForm(
            LOGIN, null, "pass", host = null,
            form = read(
                window(
                    page("example.com", input("u", "email", "username")),
                    native("pass", Forms.PASSWORD, focused = true),
                ),
            ),
        )
    }

    @Test
    fun `the page has the focus when none of its fields has`() {
        val native = native("pass", Forms.PASSWORD)
        assertForm(
            LOGIN, "u", "p",
            form = read(window(native, page("example.com", input("u"), input("p", "password"), focused = true))),
        )
        assertNull(
            read(
                window(
                    page(
                        "example.com", input("p", "password"), page("other.example", input("q", "password")),
                        focused = true,
                    ),
                ),
            ),
        )
        // Something else has it.
        assertNull(read(window(node(focused = true), native)))
    }

    @Test
    fun `each form and each window has its own fields`() {
        fun page(focused: String) = document(
            "example.com",
            form(input("a", "email"), input("b", "password", focused = focused == "b")),
            form(input("c", "email"), input("d", "password"), input("e", "password", focused = focused == "e")),
        )
        assertForm(LOGIN, "a", "b", form = read(page("b")))
        assertForm(NEW_PASSWORD, "c", null, "d", "e", form = read(page("e")))
        assertForm(
            LOGIN, null, "p", host = null,
            form = read(window(native("u", Forms.EMAIL)), window(native("p", Forms.PASSWORD, focused = true))),
        )
        assertNull(
            read(
                window(native("p", Forms.PASSWORD, focused = true)),
                window(native("q", Forms.PASSWORD, focused = true)),
            ),
        )
    }

    @Test
    fun `a login and a new account without a form around them are told apart`() {
        fun page(focused: String) = document(
            "example.com",
            input("a", "email", focused = focused == "a"), input("b", "password"),
            input("c", "email", focused = focused == "c"), input("d", "password"), input("e", "password"),
        )
        assertForm(LOGIN, "a", "b", form = read(page("a")))
        assertForm(NEW_PASSWORD, "c", null, "d", "e", form = read(page("c")))
        assertNull(read(page("")))
    }

    @Test
    fun `one form with a user name between its passwords stays one form`() {
        // With a form, in a frame that a web view reports as part of the form around it, and without any form.
        fun all(vararg fields: FormNode<String>) = listOf(
            "example.com" to page("example.com", *fields),
            "other.example" to page(
                "example.com", input("outer"), *fields.map { onOtherSite(it) }.toTypedArray(),
            ),
            "example.com" to document("example.com", *fields),
        )
        for (focused in listOf("a", "c", "d")) {
            fun password(name: String, hint: String) = input(name, "password", hint, focused = name == focused)
            val settings = all(
                password("a", "current-password"), input("b", "email"), password("c", "new-password"),
                password("d", "new-password"),
            )
            for ([host, page] in settings) {
                assertForm(CHANGE_PASSWORD, null, "a", "c", "d", host = host, form = read(page))
            }
        }
        for (focused in listOf("a", "b", "c")) {
            val signup = all(
                input("a", "password", "new-password", focused = focused == "a"),
                input("b", "email", focused = focused == "b"),
                input("c", "password", "new-password", focused = focused == "c"),
            )
            for ([host, page] in signup) {
                assertForm(NEW_PASSWORD, "b", null, "a", "c", host = host, form = read(page))
            }
        }
        for (hint in listOf(null, "new-password")) for (focused in listOf("b", "d")) {
            val signup = all(
                input("a", "email"), input("b", "password", focused = focused == "b"), input("username"),
                input("d", "password", hint, label = "Confirm password", focused = focused == "d"),
            )
            for ([host, page] in signup) {
                assertForm(NEW_PASSWORD, "a", null, "b", "d", host = host, form = read(page))
            }
        }
    }

    private fun onOtherSite(field: FormNode<String>) = input(
        checkNotNull(field.id), field.htmlAttributes["type"], field.hints.joinToString(" ").ifEmpty { null },
        label = field.label, focused = field.isFocused, host = "other.example", secure = true,
    )

    @Test
    fun `a login and a new account that a web view gives as one form are none`() {
        // A web view puts a form around what has none on the page.
        fun page(first: String?, second: String?, third: String?, focused: String) = window(
            page(
                "example.com",
                input("a", "email", focused = focused == "a"), input("b", "password", first, focused = focused == "b"),
                input("c", "email", focused = focused == "c"), input("d", "password", second, focused = focused == "d"),
                input("e", "password", third, focused = focused == "e"),
            ),
        )
        for (focused in listOf("a", "b", "c", "d", "e")) {
            assertNull(read(page(null, null, null, focused)), focused)
            assertNull(read(page("current-password", "new-password", "new-password", focused)), focused)
            assertNull(read(page(null, "new-password", "new-password", focused)), focused)
            assertNull(read(page("new-password", "new-password", "current-password", focused)), focused)
        }
        // The user name of the login doesn't say that it is one.
        for (focused in listOf("b", "d")) {
            assertNull(
                read(
                    page(
                        "example.com", input("nick"),
                        input("b", "password", "current-password", focused = focused == "b"), input("c", "email"),
                        input("d", "password", "new-password", focused = focused == "d"),
                        input("e", "password", "new-password"),
                    ),
                ),
                focused,
            )
        }
        assertNull(
            read(
                page(
                    "example.com", input("a", "password", focused = true), input("b", "email"), input("c", "password"),
                ),
            ),
        )
        assertNull(
            read(
                page(
                    "example.com", input("a", "password", "new-password", focused = true), input("b", "email"),
                    input("c", "password", "current-password"),
                ),
            ),
        )
    }

    @Test
    fun `words about messages and searches only count for a field with plain text`() {
        val labels = listOf("Password. Error message: required", "Search password", "Comment", "Query", "Chat")
        for (label in labels) {
            assertForm(
                LOGIN, "u", "p",
                form = read(
                    page(
                        "example.com", input("u", "email", label = label),
                        input("p", "password", label = label, focused = true),
                    ),
                ),
            )
        }
        // This type is often used just to get no suggestions from the keyboard.
        assertNull(read(window(native("a", Forms.VISIBLE_PASSWORD, label = "Search passwords, pass", focused = true))))
        // A code stays a code.
        val code = input("p", "password", label = "Password or one-time code", focused = true)
        assertNull(read(page("example.com", code)))
    }

    @Test
    fun `short names for the old and the new password`() {
        for ([old, new] in listOf("oldPwd" to "newPwd", "old_pass" to "new_pass", "currentPwd" to "passwordNew")) {
            assertForm(
                CHANGE_PASSWORD, null, old, new,
                form = read(page("example.com", input(old, "password", focused = true), input(new, "password"))),
            )
            assertForm(
                CHANGE_PASSWORD, null, old, new, "confirmPwd",
                form = read(
                    page(
                        "example.com", input(old, "password", focused = true), input(new, "password"),
                        input("confirmPwd", "password"),
                    ),
                ),
            )
        }
    }

    private fun passwordsNamed(vararg names: String, hint: String? = null) = read(
        page(
            "example.com",
            *names.mapIndexed { i, it -> input(it, "password", hint.takeIf { i == 0 }) }.toTypedArray(),
        ),
    )

    @Test
    fun `names in camel case tell the old and the new password and its repetition apart`() {
        for (names in listOf(
            listOf("currentPassword", "newPassword", "confirmNewPassword"),
            listOf("oldPassword", "newPassword", "newPasswordConfirm"),
            listOf("txtOldPassword", "txtNewPassword", "txtNewPasswordConfirmation"),
            listOf("userOldPwd1", "userNEWPwd1", "reEnterPwd1"),
            listOf("mittGammeltPassord", "mittNyttPassord", "gjentaNyttPassord"),
        )) {
            val [old, new, again] = names
            assertForm(CHANGE_PASSWORD, null, old, new, again, form = passwordsNamed(old, new, again))
            assertForm(CHANGE_PASSWORD, null, old, new, form = passwordsNamed(old, new))
            assertForm(NEW_PASSWORD, null, null, new, again, form = passwordsNamed(new, again))
            // It repeats the one before it, although it has the word for a new one too.
            assertForm(NEW_PASSWORD, null, null, "p", again, form = passwordsNamed("p", again))
            assertForm(LOGIN, null, old, form = passwordsNamed(old))
            assertForm(NEW_PASSWORD, null, null, new, form = passwordsNamed(new))
        }
        // The name of a field in an app.
        assertForm(
            CHANGE_PASSWORD, null, "txtOldPassword", "txtNewPassword", host = null,
            form = read(
                window(native("txtOldPassword", Forms.PASSWORD), native("txtNewPassword", Forms.PASSWORD)),
            ),
        )
        // There must be something to repeat.
        assertNull(passwordsNamed("currentPassword", "confirmNewPassword"))
    }

    @Test
    fun `parts of other words in a name don't tell what a password is`() {
        for (name in listOf("renewPassword", "passwordNewsletter", "goldPassword")) {
            assertForm(LOGIN, null, name, form = passwordsNamed(name))
            assertForm(LOGIN, null, "p", form = passwordsNamed("p", name, hint = "current-password"))
            assertNull(passwordsNamed("p", name, hint = "new-password"))
        }
        // Capitals only count for a password field.
        assertForm(
            USERNAME_ONLY, "a", null,
            form = read(
                page("example.com", input("a", "text", "username", focused = true), input("txtNewPassword")),
            ),
        )
    }

    @Test
    fun `a password with the number two repeats the new one right before it`() {
        for (name in listOf("password2", "pwd2", "new-password-2", "txtPassword2", "PASSWORD_2")) {
            assertForm(NEW_PASSWORD, null, null, "p", name, form = passwordsNamed("p", name, hint = "new-password"))
            assertForm(
                CHANGE_PASSWORD, null, "oldPassword", "newPassword", name,
                form = passwordsNamed("oldPassword", "newPassword", name),
            )
        }
        for (name in listOf("bypass2", "password3", "password22", "word2")) {
            assertNull(passwordsNamed("p", name, hint = "new-password"), name)
        }
        // Not when the one before it isn't new, or when something is between them.
        assertForm(LOGIN, null, "p", form = passwordsNamed("p", "password2", hint = "current-password"))
        assertNull(
            read(
                page(
                    "example.com", input("p", "password", "new-password", focused = true), input("u", "email"),
                    input("password2", "password"),
                ),
            ),
        )
    }

    @Test
    fun `what follows the current password is only a new one when it says so`() {
        fun page(vararg after: FormNode<String>, focused: Boolean = true) = read(
            page(
                "example.com", input("u", "email"), input("p", "password", "current-password", focused = focused),
                *after,
            ),
        )
        val word = input("w", "password", label = "Memorable word")
        assertForm(LOGIN, "u", "p", form = page(word))
        assertForm(LOGIN, "u", "p", form = page(word, input("x", "password")))
        assertNull(page(input("w", "password", label = "Memorable word", focused = true), focused = false))
        // The repetition says that the one before it is new.
        val repetition = input("r", "password", label = "Repeat password")
        assertForm(CHANGE_PASSWORD, "u", "p", "n", "r", form = page(input("n", "password"), repetition))
        // One is new, and it isn't clear what the other is.
        val new = input("n", "password", "new-password")
        assertForm(CHANGE_PASSWORD, "u", "p", "n", form = page(new))
        assertForm(CHANGE_PASSWORD, "u", "p", "n", "r", form = page(new, repetition))
        assertNull(page(new, word))
        assertNull(page(word, new))
    }

    @Test
    fun `a name that every field has doesn't make each of them a user name`() {
        fun username(vararg names: String) = read(
            page(
                "example.com", *names.map { input(it) }.toTypedArray(),
                input("user[password]", "password", focused = true),
            ),
        )?.username
        assertEquals("user[login]", username("user[login]", "user[company]"))
        assertEquals("user[login]", username("user[login]", "user[something]"))
        assertEquals("user[email]", username("user[email]", "user[first_name]", "user[pin]"))
        assertEquals("user", username("user", "x"))
        assertNull(username("user[first_name]"))
        // After a new password, it isn't enough.
        assertForm(
            NEW_PASSWORD, null, null, "a", "b",
            form = read(
                page(
                    "example.com", input("a", "password", focused = true), input("b", "password"),
                    input("user[something]"),
                ),
            ),
        )
    }

    @Test
    fun `a field that is named q is a search`() {
        assertForm(
            LOGIN, null, "p", form = read(page("example.com", input("q"), input("p", "password", focused = true))),
        )
        assertForm(
            LOGIN, "u", "p",
            form = read(page("example.com", input("u"), input("q"), input("p", "password", focused = true))),
        )
    }

    @Test
    fun `the password of a wireless network isn't a login`() {
        for (hints in listOf(arrayOf("wifiPassword"), arrayOf("wifiPassword", "password"))) {
            assertNull(
                read(window(native("network", Forms.TEXT), native("a", Forms.PASSWORD, *hints, focused = true))),
            )
        }
    }

    @Test
    fun `the name of a section says nothing about the field`() {
        for (section in listOf("section-footprint", "SECTION-otp")) {
            assertForm(
                LOGIN, "u", "p",
                form = read(
                    page(
                        "example.com", input("u", "text", "$section username"),
                        input("p", "password", "$section current-password", focused = true),
                    ),
                ),
            )
        }
    }

    @Test
    fun `the field before the password is the user name`() {
        assertForm(
            LOGIN, "b", "p",
            form = read(
                page("example.com", input("a"), input("b"), input("p", "password", focused = true), input("c")),
            ),
        )
        // Not one after it, such as that of a newsletter.
        assertForm(
            LOGIN, null, "p",
            form = read(page("example.com", input("p", "password", focused = true), input("a", "email", "email"))),
        )
        assertForm(
            LOGIN, "a", "p",
            form = read(page("example.com", input("a", "tel"), input("p", "password", focused = true))),
        )
    }

    @Test
    fun `names and labels count as whole words, in both languages`() {
        fun username(name: String, label: String? = null) = read(
            page("example.com", input(name, label = label), input("x"), input("p", "password", focused = true)),
        )?.username
        for (name in listOf("userName", "USER", "login[email]", "user_1", "brukernavn", "user2")) {
            assertEquals(name, username(name))
        }
        for (label in listOf("E-post", "BRUKERNAVN", "Fødselsnummer", "FØDSELSNUMMER", "Your e-mail address")) {
            assertEquals("a", username("a", label), label)
        }
        for (name in listOf("userAgent", "user-agent", "superuser", "blogin", "post")) assertEquals("x", username(name))

        // `bypass` is no password, so this is a page with only a user name.
        assertForm(
            USERNAME_ONLY, "a", null,
            form = read(page("example.com", input("a", "text", "username", focused = true), input("bypass"))),
        )
        // With the letter and its ring apart.
        assertForm(
            CHANGE_PASSWORD, null, "a", "b", "c",
            form = read(
                page(
                    "example.com", input("a", "password", label = "Na\u030Aværende passord"),
                    input("b", "password"), input("c", "password", label = "Gjenta passordet"),
                ),
            ),
        )
    }

    @Test
    fun `what was typed is given, but never written`() {
        val user = input("u", "email", text = "alice", focused = true)
        val password = input("p", "password", text = "typed-secret")
        val form = read(page("example.com", user, password))
        assertEquals("alice", form?.typedUsername)
        assertNull(read(page("example.com", input("u", text = " "), password))?.typedUsername)
        for (it in listOf(user, password, page("example.com", user, password), form)) {
            assertFalse("alice" in it.toString() || "secret" in it.toString(), it.toString())
        }
    }

    @Test
    fun `a typed password is given as it is, and only that of the site that the form is of`() {
        fun password(id: String, text: String, focused: Boolean = false) =
            input(id, "password", "current-password", text = text, focused = focused)
        val login = page("example.com", input("u", "email", text = "alice"), password("p", " a b ", focused = true))
        val frame = page("other.example", input("fu", "email", text = "eve"), password("fp", "theirs"))
        val form = assertNotNull(read(login, frame))
        assertEquals(
            listOf("alice", " a b ", null), listOf(form.typedUsername, form.typedPassword, form.typedNewPassword),
        )
        // In an empty form, what another site has isn't taken for it.
        val empty = page("example.com", input("u", "email", focused = true), password("p", ""))
        val none = assertNotNull(read(empty, frame))
        assertEquals("example.com" to null, none.host to none.typedPassword)
        assertNull(none.typedUsername)

        val change = assertNotNull(
            read(
                page(
                    "example.com", password("old", "before", focused = true),
                    input("n1", "password", "new-password", text = "after"), input("n2", "password", "new-password"),
                ),
            ),
        )
        assertEquals("before" to "after", change.typedPassword to change.typedNewPassword)
    }

    @Test
    fun `the time to read a page with many nodes and a hundred levels grows no faster than the page`() {
        fun pageWith(nodes: Int): FormNode<String> {
            var branch = input("p", "password", focused = true)
            repeat(100) {
                branch = node(tag = "div", children = listOf(input("a$it", label = "Name ".repeat(1_000)), branch))
            }
            val rest = List(nodes / 100) { i ->
                node(tag = "div", children = List(100) { input("b$i-$it", if (it % 2 == 0) "email" else "text") })
            }
            return window(document("example.com", *rest.toTypedArray(), branch))
        }
        // How long it takes depends on the computer and on what else it does, so only two pages are compared, and the
        // quickest of some readings counts. The first ones are slower, and don't.
        fun timeFor(page: FormNode<String>) = (1..5).minOf { measureTime { assertNotNull(read(page)) } }
        val [smallPage, largePage] = pageWith(2_000) to pageWith(40_000)
        repeat(3) { timeFor(smallPage) }
        val small = timeFor(smallPage)
        val large = timeFor(largePage)
        // Twenty times as many nodes. It took 6 times as long, and 104 times with a loop that looked at all fields for
        // each user name.
        assertTrue(large < small * 30, "$small and $large")
    }

    @Test
    fun `a page that is nested without end doesn't end the app`() {
        var page = input("p", "password", host = "example.com", secure = true, focused = true)
        repeat(200_000) { page = node(tag = "div", children = listOf(page)) }
        assertForm(LOGIN, null, "p", form = read(node(children = listOf(page))))
    }
}
