package no.rosbach.pass.app.fill

import no.rosbach.pass.core.site.AppId

/**
 * The browsers that are believed when they say which site they show. Any other app that says so is a
 * [Claimed][no.rosbach.pass.core.site.FillTarget.Claimed], and the user is asked.
 */
class Browsers {
    /** Whether [app] is one of them, by its name **and** certificate, as anyone can give an app any name. */
    fun isTrusted(app: AppId): Boolean = app.certificate in CERTIFICATES[app.packageName].orEmpty()

    companion object {
        /**
         * The certificates for the releases of each, by the name of the package. They come from the list that Google
         * keeps of the apps that may ask for passkeys for any site. Don't change them by hand.
         */
        val CERTIFICATES: Map<String, Set<String>> = mapOf(
            // From scripts/update-fill-data.sh:
            "com.android.chrome" to setOf(
                "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83",
            ),
            "com.chrome.beta" to setOf(
                "3d7a1223019aa39d9ea0e3436ab7c0896bfb4fb679f4de5fe7c23f326c8f994a",
                "da633d34b69e63ae2103b49d53ce052fc5f7f3c53aab94fdc2a208bdfd14249c",
            ),
            "com.chrome.dev" to setOf(
                "3d7a1223019aa39d9ea0e3436ab7c0896bfb4fb679f4de5fe7c23f326c8f994a",
                "9044ee5fee4bbc5e21dd44665431c4eb1f1f71a32716a0bc927bcbb39233cabf",
            ),
            "com.chrome.canary" to setOf(
                "2019dfa1fb23efbf70c5bcd1443c5beab04f3f2ff4366e9ac1e3457639a24cfc",
            ),
            "org.mozilla.firefox" to setOf(
                "a78b62a5165b4494b2fead9e76a280d22d937fee6251aece599446b2ea319b04",
            ),
            "org.mozilla.firefox_beta" to setOf(
                "a78b62a5165b4494b2fead9e76a280d22d937fee6251aece599446b2ea319b04",
            ),
            "org.mozilla.fenix" to setOf(
                "5004779088e7f988d5bc5cc5f8798febf4f8cd084a1b2a46efd4c8ee4aeaf211",
            ),
            "org.mozilla.focus" to setOf(
                "6203a473be36d64ee37f87fa500edbc79eab930610ab9b9fa4ca7d5c1f1b4ffc",
            ),
            "org.mozilla.klar" to setOf(
                "6203a473be36d64ee37f87fa500edbc79eab930610ab9b9fa4ca7d5c1f1b4ffc",
            ),
            "com.microsoft.emmx" to setOf(
                "01e1999710a82c2749b4d50c445dc85d670b6136089d0a766a73827c82a1eac9",
            ),
            "com.microsoft.emmx.beta" to setOf(
                "01e1999710a82c2749b4d50c445dc85d670b6136089d0a766a73827c82a1eac9",
            ),
            "com.microsoft.emmx.dev" to setOf(
                "01e1999710a82c2749b4d50c445dc85d670b6136089d0a766a73827c82a1eac9",
            ),
            "com.microsoft.emmx.canary" to setOf(
                "01e1999710a82c2749b4d50c445dc85d670b6136089d0a766a73827c82a1eac9",
            ),
            "com.brave.browser" to setOf(
                "9c2db70513515fdbfbbc585b3edf3d7123d4dc67c94ffd306361c1d79bbf18ac",
            ),
            "com.brave.browser_beta" to setOf(
                "9c2db70513515fdbfbbc585b3edf3d7123d4dc67c94ffd306361c1d79bbf18ac",
            ),
            "com.brave.browser_nightly" to setOf(
                "9c2db70513515fdbfbbc585b3edf3d7123d4dc67c94ffd306361c1d79bbf18ac",
            ),
            "com.vivaldi.browser" to setOf(
                "e8a78544655ba8c09817f732768f5689b1662ec4b2bc5a0bc0ec138d33ca3d1e",
            ),
            "com.vivaldi.browser.snapshot" to setOf(
                "e8a78544655ba8c09817f732768f5689b1662ec4b2bc5a0bc0ec138d33ca3d1e",
            ),
            "com.vivaldi.browser.sopranos" to setOf(
                "e8a78544655ba8c09817f732768f5689b1662ec4b2bc5a0bc0ec138d33ca3d1e",
            ),
            "com.opera.browser" to setOf(
                "5d6afbf87f652af04647ada0df634cf22370900b164b09d50bd23aa2cb5285b8",
            ),
            "com.opera.browser.beta" to setOf(
                "5d6afbf87f652af04647ada0df634cf22370900b164b09d50bd23aa2cb5285b8",
            ),
            "com.sec.android.app.sbrowser" to setOf(
                "34df0e7a9f1cf1892e45c056b4973cd81ccf148a4050d11aea4ac5a65f900a42",
            ),
            "com.sec.android.app.sbrowser.beta" to setOf(
                "34df0e7a9f1cf1892e45c056b4973cd81ccf148a4050d11aea4ac5a65f900a42",
            ),
            "com.duckduckgo.mobile.android" to setOf(
                "bb7bb31c573c46a1da7fc5c528a6acf432108456feec50810c7f33694eb3d2d4",
            ),
            "app.vanadium.browser" to setOf(
                "c6adb8b83c6d4c17d292afde56fd488a51d316ff8f2c11c5410223bff8a7dbb3",
            ),
            // Until here.
        )
    }
}
