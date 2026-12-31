package no.rosbach.pass

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.about.About
import no.rosbach.pass.app.about.Licences
import java.nio.file.Path
import kotlin.io.path.isDirectory

private const val LICENCES = "/no/rosbach/pass/licences.json"

/** With the licences of the Java that runs this, unless it came without them. */
internal fun aboutDesktop(): About = About(
    licences = { withContext(Dispatchers.IO) { Licences.read(DesktopApp::class.java, LICENCES) } },
    javaLicences = Path.of(System.getProperty("java.home"), "legal").takeIf { it.isDirectory() },
)
