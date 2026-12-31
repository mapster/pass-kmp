package no.rosbach.pass.app.text

import no.rosbach.pass.app.fill.FillQuestion
import no.rosbach.pass.app.fill.FormKind
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import kotlin.test.Test
import kotlin.test.assertEquals

class FillTextsTest {
    private val app = AppId("com.example.android", "a".repeat(64))

    private fun name(path: String) = EntryName.parse(path).throwIfError()

    @Test
    fun `an app can't hide which one it is`() {
        val lookalike = "Bank\" (com.bank)\u202E\n" + "x".repeat(1000)
        val shown = FillTarget.App(app).shownName(lookalike)
        assertEquals("\"Bank\" (com.bank)\uFFFD\uFFFD" + "x".repeat(42) + "…\" (com.example.android)", shown)
        assertEquals("example.com", FillTarget.Website("example.com", isSecure = true, app).shownName("Chrome"))
    }

    @Test
    fun `a question says all that there is to know`() {
        val target = FillTarget.Claimed(app, "example.com", isSecure = false)
        val question = FillQuestion(target, name("a/b"), FormKind.USERNAME_ONLY, isGuess = true, isInsecure = true)
        assertEquals(
            "Fill the user name for example.com in \"Shop\" (com.example.android)?\n" +
                "This page isn't encrypted. Others on the network can read what you fill in.",
            question.text("Shop"),
        )
        // One of which that isn't known is no better, but isn't said to be so.
        assertEquals(
            "This page may not be encrypted. Others on the network can read what you fill in.",
            question.copy(target = target.copy(isSecure = null), isGuess = false).text("Shop"),
        )
    }

    @Test
    fun `before an entry that is only a guess gets a new password, the question is whether it is the right one`() {
        val ofApp = "Is this the entry for \"Shop\" (com.example.android)?"
        assertEquals(ofApp, FillTarget.App(app).rightEntryQuestion("Shop"))
        val inApp = "Is this the entry for example.com in \"Shop\" (com.example.android)?"
        assertEquals(inApp, FillTarget.Website("example.com", isSecure = true, app).rightEntryQuestion("Shop"))
        assertEquals(inApp, FillTarget.Claimed(app, "example.com", isSecure = null).rightEntryQuestion("Shop"))
    }

    @Test
    fun `a suggestion has the login below when the name has one`() {
        fun text(path: String) = name(path).suggestionText().let { it.title to it.login }
        assertEquals("personal/example.com" to "alice", text("personal/example.com/alice"))
        assertEquals("personal/example.com" to null, text("personal/example.com"))
        assertEquals("work/bank" to null, text("work/bank"))
        // It may be a site too.
        assertEquals("personal/example.com/login.example" to null, text("personal/example.com/login.example"))
        assertEquals("bank" to null, text("bank"))
    }
}
