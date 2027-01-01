package no.rosbach.pass.git

import kotlin.test.assertTrue
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.errors.CorruptObjectException
import org.eclipse.jgit.lib.ConfigConstants
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.SystemReader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.PathWalkOption
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

@OptIn(ExperimentalPathApi::class)
class GitEnvironmentTest {
    private val identity = PersonIdent("pass-kmp test", "test@example.invalid")
    private val originalHome: String? = System.getProperty("user.home")
    private val originalJGitHome = FS.DETECTED.userHome()
    private lateinit var root: Path
    private lateinit var home: Path

    @BeforeEach
    fun setTrapHome() {
        root = createTempDirectory("git-environment")
        home = root.resolve("home").createDirectory()
        home.resolve(".gitconfig").writeText("[user]\n\tname = trap\n[core]\n\tautocrlf = true\n")
        System.setProperty("user.home", home.toString())
        // JGit caches the home directory, so another test may have made it look up the original one already.
        FS.DETECTED.setUserHome(home.toFile())
        GitEnvironment.install()
    }

    @AfterEach
    fun restoreHome() {
        if (originalHome == null) System.clearProperty("user.home") else System.setProperty("user.home", originalHome)
        FS.DETECTED.setUserHome(originalJGitHome)
        // Not by its path, as git makes files read-only, and Windows wouldn't.
        assertTrue(root.toFile().deleteRecursively())
    }

    @Test
    fun `the user's git config is not read`() {
        newRepository().use { git ->
            val config = git.repository.config

            assertNotEquals("trap", config.getString("user", null, "name"))
            assertFalse(config.getBoolean(ConfigConstants.CONFIG_CORE_SECTION, "autocrlf", false))
        }
    }

    @Test
    fun `the user's global ignore file is not read`() {
        home.resolve(".config/git").createDirectories().resolve("ignore").writeText("*.gpg\n")
        newRepository().use { git ->
            root.resolve("store/example.com.gpg").writeText("entry")

            assertEquals(setOf("example.com.gpg"), git.status().call().untracked)
        }
    }

    @Test
    fun `git environment variables are not visible to JGit`() {
        assertNull(SystemReader.getInstance().getenv("GIT_DIR"))
        // The test process has no GIT_DIR, but it always has a PATH.
        assertNull(SystemReader.getInstance().getenv("PATH"))
    }

    @Test
    fun `nothing is written to the home directory`() {
        newRepository().use { git ->
            root.resolve("store/example.com.gpg").writeText("entry")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("Add an entry").setAuthor(identity).setCommitter(identity).call()
        }

        // JGit saves measured file system properties like this, but only once per process, so don't rely on it here.
        for (config in with(SystemReader.getInstance()) { listOf(userConfig(), jGitConfig()) }) {
            config.setString("test", null, "key", "value")
            config.save()
        }

        val files = home.walk(PathWalkOption.INCLUDE_DIRECTORIES).filter { it != home }
        assertEquals(listOf(".gitconfig"), files.map { it.relativeTo(home).toString() }.toList())
    }

    @Test
    fun `paths inside the git directory are rejected`() {
        assertFailsWith<CorruptObjectException> { SystemReader.getInstance().checkPath(".git/config") }
    }

    @Test
    fun `installing again keeps the installed reader`() {
        val installed = SystemReader.getInstance()

        List(4) { thread { GitEnvironment.install() } }.forEach { it.join() }

        assertSame(installed, SystemReader.getInstance())
    }

    private fun SystemReader.userConfig() = openUserConfig(null, FS.DETECTED)

    private fun SystemReader.jGitConfig() = openJGitConfig(null, FS.DETECTED)

    private fun newRepository(): Git =
        Git.init().setInitialBranch("main").setDirectory(root.resolve("store").toFile()).call()
}
