package no.rosbach.pass.test

import android.content.pm.ApplicationInfo
import no.rosbach.pass.core.site.normalizedHost
import no.rosbach.pass.phone.fill.loadPublicSuffixes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/** Android has its own regular expressions, Unicode tables and way to find resources. */
fun TestPhone.`the list of sites is in the app and works as on a computer`() {
    val [suffixes, time] = measureTimedValue { loadPublicSuffixes() }
    // Autofill has a second for its answer. Android runs all of a debug build slowly, just after it was installed.
    val isDebug = application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    check(isDebug || time < 1.seconds) { "Reading the list took $time" }
    val domains = mapOf(
        "www.example.co.uk" to "example.co.uk",
        "co.uk" to null,
        "login.alice.github.io" to "alice.github.io",
        "a.www.ck" to "www.ck",
        "www.\u98df\u72ee.\u516c\u53f8.cn" to "xn--85x722f.xn--55qx5d.cn",
        "192.0.2.1" to null,
        "localhost" to null,
    )
    for ([host, domain] in domains) {
        check(suffixes.registrable(host) == domain) { "$host: ${suffixes.registrable(host)}" }
    }
    val hosts = mapOf(
        "BL\u00c5Ba\u030ar.example." to "xn--blbr-roab.example",
        "stra\u00dfe.example" to "xn--strae-oqa.example",
        "\uff45xample.com" to null,
        "exam\u200dple.com" to null,
        "xn--example-.com" to null,
        "127.1" to null,
        "example.com:443" to null,
    )
    for ([text, host] in hosts) check(normalizedHost(text) == host) { "$text: ${normalizedHost(text)}" }
}
