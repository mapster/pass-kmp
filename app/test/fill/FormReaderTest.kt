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
import kotlin.time.Duration.Companion.milliseconds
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
            CHANGE_PASSWORD, null, "a", "b",
            form = read(
                page(
                    "example.com", input("a", "password", label = "Na\u030Aværende passord"), input("b", "password"),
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
    fun `ten thousand nodes, and a hundred levels, are read in less than 100 ms`() {
        var branch = input("p", "password", focused = true)
        repeat(100) {
            branch = node(tag = "div", children = listOf(input("a$it", label = "Name ".repeat(1_000)), branch))
        }
        val rest = List(100) { i -> node(tag = "div", children = List(100) { input("b$i-$it", label = "Address") }) }
        val page = window(document("example.com", *rest.toTypedArray(), branch))
        // Other tests run at the same time, so the quickest one counts.
        val time = (1..5).minOf { measureTime { assertNotNull(read(page)) } }
        assertTrue(time < 100.milliseconds, "$time")
    }

    @Test
    fun `a page that is nested without end doesn't end the app`() {
        var page = input("p", "password", host = "example.com", secure = true, focused = true)
        repeat(200_000) { page = node(tag = "div", children = listOf(page)) }
        assertForm(LOGIN, null, "p", form = read(node(children = listOf(page))))
    }
}
