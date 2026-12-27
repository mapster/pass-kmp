package no.rosbach.pass.phone.fill

import no.rosbach.pass.core.site.PublicSuffixes
import no.rosbach.pass.phone.PhoneApp

/**
 * Reads the list that is in both apps, from the resources of this module. It has 10,000 rules, so keep what this gives,
 * and don't call it on the main thread. scripts/update-fill-data.sh replaces it.
 */
fun loadPublicSuffixes(): PublicSuffixes {
    val file = PhoneApp::class.java.getResourceAsStream(PUBLIC_SUFFIX_LIST)
    return checkNotNull(file) { "The app has no list of sites" }.bufferedReader().useLines(PublicSuffixes::parse)
}

private const val PUBLIC_SUFFIX_LIST = "/no/rosbach/pass/phone/public_suffix_list.dat"
