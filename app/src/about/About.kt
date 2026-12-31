package no.rosbach.pass.app.about

import java.nio.file.Path

/** As in packaging/version, which scripts/check-manifests.py compares it with. */
const val VERSION = "0.4.0"
const val COPYRIGHT = "Copyright 2026 Alexander Hoem Rosbach"
const val LICENCE = "Apache License 2.0"
const val PROJECT_PAGE = "https://github.com/mapster/pass-kmp"

/**
 * [licences] reads what this app contains from others. [javaLicences] has those of the Java in it, or is null on
 * a phone.
 */
class About(val licences: suspend () -> Licences, val javaLicences: Path? = null)
