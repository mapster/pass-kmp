package no.rosbach.pass.app.fill

import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import kotlin.test.Test
import kotlin.test.assertEquals

class FillTargetTest {
    private fun form(host: String?, isSecure: Boolean?) =
        LoginForm(FormKind.LOGIN, host, isSecure, "u", "p", emptyList(), typedUsername = null)

    @Test
    fun `only a trusted browser says which site it is`() {
        val [name, certificates] = Browsers.CERTIFICATES.entries.first()
        val browser = AppId(name, certificates.first())
        val fake = AppId(name, "0".repeat(64))
        fun target(app: AppId, host: String?, isSecure: Boolean? = true) =
            fillTarget(app, form(host, isSecure), Browsers())

        assertEquals(FillTarget.Website("example.com", isSecure = true, browser), target(browser, "example.com"))
        assertEquals(FillTarget.Claimed(fake, "example.com", isSecure = true), target(fake, "example.com"))
        assertEquals(FillTarget.App(browser), target(browser, host = null, isSecure = null))
        // Not known is no better than not encrypted.
        for (isSecure in listOf(false, null)) {
            assertEquals(
                FillTarget.Website("example.com", isSecure = false, browser), target(browser, "example.com", isSecure),
            )
        }
    }
}
