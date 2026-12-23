package no.rosbach.pass.git.ssh

import kotlin.io.path.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An SSH agent will reuse the `ssh` package without git, so it must stay free of JGit and MINA. */
class SshPackageTest {
    @Test
    fun `the ssh package uses neither JGit nor MINA`() {
        // The tests may run from the module or from the project root.
        val directory = listOf(Path("src/ssh"), Path("git/src/ssh")).firstOrNull { it.isDirectory() }
        val sources = directory?.walk()?.filter { it.extension == "kt" }?.toList().orEmpty()

        assertTrue(sources.isNotEmpty(), "no sources found from ${Path("").toAbsolutePath()}")
        for (source in sources) {
            for (forbidden in listOf("org.eclipse.jgit", "org.apache.sshd")) {
                assertFalse(forbidden in source.readText(), "$source contains $forbidden")
            }
        }
    }
}
