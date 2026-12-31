package no.rosbach.pass.phone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.about.About
import no.rosbach.pass.app.about.Licences

private const val LICENCES = "/no/rosbach/pass/phone/licences.json"

internal fun aboutPhone(): About =
    About(licences = { withContext(Dispatchers.IO) { Licences.read(PhoneApp::class.java, LICENCES) } })
