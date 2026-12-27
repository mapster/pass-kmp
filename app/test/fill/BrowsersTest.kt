package no.rosbach.pass.app.fill

import no.rosbach.pass.core.site.AppId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowsersTest {
    private val browsers = Browsers()

    private fun isTrusted(packageName: String, certificate: String) =
        browsers.isTrusted(AppId(packageName, certificate))

    @Test
    fun `these browsers are trusted`() {
        assertEquals(
            setOf(
                "com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
                "org.mozilla.firefox", "org.mozilla.firefox_beta", "org.mozilla.fenix", "org.mozilla.focus",
                "org.mozilla.klar",
                "com.microsoft.emmx", "com.microsoft.emmx.beta", "com.microsoft.emmx.dev", "com.microsoft.emmx.canary",
                "com.brave.browser", "com.brave.browser_beta", "com.brave.browser_nightly",
                "com.vivaldi.browser", "com.vivaldi.browser.snapshot", "com.vivaldi.browser.sopranos",
                "com.opera.browser", "com.opera.browser.beta",
                "com.sec.android.app.sbrowser", "com.sec.android.app.sbrowser.beta",
                "com.duckduckgo.mobile.android", "app.vanadium.browser",
            ),
            Browsers.CERTIFICATES.keys,
        )
        assertEquals(27, Browsers.CERTIFICATES.values.sumOf { it.size }, "two have two certificates")
        for ([packageName, certificates] in Browsers.CERTIFICATES) {
            for (certificate in certificates) assertTrue(isTrusted(packageName, certificate), packageName)
        }
    }

    /** These were compared with the list by eye. */
    @Test
    fun `their certificates are those of the list`() {
        assertTrue(isTrusted("com.android.chrome", "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"))
        assertTrue(isTrusted("com.chrome.beta", "da633d34b69e63ae2103b49d53ce052fc5f7f3c53aab94fdc2a208bdfd14249c"))
        assertTrue(isTrusted("com.chrome.beta", "3d7a1223019aa39d9ea0e3436ab7c0896bfb4fb679f4de5fe7c23f326c8f994a"))
        assertTrue(isTrusted("com.chrome.dev", "9044ee5fee4bbc5e21dd44665431c4eb1f1f71a32716a0bc927bcbb39233cabf"))
    }

    @Test
    fun `a browser with another certificate, or another app with that of a browser, isn't`() {
        val chrome = Browsers.CERTIFICATES.getValue("com.android.chrome").single()
        assertFalse(isTrusted("org.mozilla.firefox", chrome))
        assertFalse(isTrusted("com.example.browser", chrome))
        assertFalse(isTrusted("com.android.chrome", "0".repeat(64)))
        assertFalse(isTrusted("com.android.chrome", AppId.UNKNOWN))
        // What Chrome is signed with when someone builds it for debugging.
        assertFalse(isTrusted("com.android.chrome", "1975b2f17177bc89a5dff31f9e64a6cae281a53dc1d1d59b1d147fe1c82afa00"))
        assertTrue(Browsers.CERTIFICATES.keys.none { "debug" in it })
    }
}
