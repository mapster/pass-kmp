package no.rosbach.pass

import kotlinx.coroutines.runBlocking
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AboutDesktopTest {
    @Test
    fun `the app knows what it contains, and where the licences of its Java are`() = runBlocking {
        val about = aboutDesktop()
        val licences = about.licences()
        val names = licences.components.map { it.name }
        assertTrue(names.containsAll(listOf("Bouncy Castle", "JGit", "Logback", "Java")), "$names")
        assertFalse("yubikit-android" in names)
        assertTrue(licences.texts.any { it.name == "Apache License 2.0" && it.paragraphs.size > 20 })
        assertTrue(checkNotNull(about.javaLicences).resolve("java.base/LICENSE").exists())
    }
}
