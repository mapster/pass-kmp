package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.SyncResult.Conflicted
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.lib.FileMode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The git command line and the app work on the same store. Git runs with a home directory and settings of its own,
 * never the user's, and only with remotes that are local directories.
 */
@Tag("git")
class GitCliCompatibilityTest {
    @TempDir
    lateinit var directory: Path

    private val home by lazy { directory.resolve("home").createDirectory() }
    private val bare get() = directory.resolve("remote.git")
    private lateinit var server: GitTestServer
    private lateinit var mine: TestDevice
    private lateinit var theirs: TestDevice

    @BeforeEach
    fun startServer(): Unit = runBlocking {
        assumeTrue(gitWorks(), "git is not available")
        server = GitTestServer(bare, sshPublicKey(testKey))
        server.repository.commitFiles(
            "main",
            // What git would do to the entries, if the clone's own settings didn't say otherwise.
            file(".gitattributes", "* text eol=crlf\n"),
            file(".gpg-id", "test@example.invalid\n"),
            file(A, "a\n"),
            file(CRLF, "one\r\ntwo\r\n"),
            file(MIXED, "one\r\ntwo\n"),
            RemoteFile(LINK, "example.com.gpg".encodeToByteArray(), FileMode.SYMLINK),
        )
        mine = TestDevice(directory, "mine", server, testKey)
        theirs = TestDevice(directory, "theirs", server, testKey)
    }

    @AfterEach
    fun close() {
        if (::mine.isInitialized) mine.store.close()
        if (::theirs.isInitialized) theirs.store.close()
        if (::server.isInitialized) server.close()
    }

    /** Git finds nothing wrong with the objects and refs in [repository]. Unreachable objects are fine. */
    private fun assertSound(repository: Path) {
        val result = run(repository, "fsck", "--strict", "--full", "--no-progress")
        assertEquals(0, result.exitCode, result.stderr)
        val complaints = (result.stdout.decodeToString() + result.stderr).lines()
            .filterNot { it.isEmpty() || it.startsWith("dangling ") || it == DEPRECATED_SETTING }
        assertEquals(emptyList(), complaints)
    }

    private fun assertUnchanged(clone: Path) = assertEquals("", git(clone, "status", "--porcelain"))

    /** The app's setup leaves a file of its own in `.git` for a while. */
    @Test
    fun `a file in the git directory is never committed, and git doesn't mind it`() = runBlocking {
        val marker = Files.createFile(mine.target.resolve(".git/passkmp-setup"))
        assertUnchanged(mine.target)

        mine.reopen()
        mine.save(B, "b\n")
        mine.syncAll()

        assertTrue(Files.exists(marker))
        assertSound(mine.target)
        assertFalse("passkmp-setup" in git(mine.target, "log", "--name-only", "--format=", "origin/main"))
    }

    @Test
    fun `git finds nothing wrong after commits, a replay and a resolved conflict`() = runBlocking<Unit> {
        for (device in listOf(mine, theirs)) assertUnchanged(device.target)

        // A replay: both have a commit of their own.
        theirs.save(B, "b from theirs\r\n")
        theirs.syncAll()
        mine.save(CRLF, "one\r\nedited\r\n")
        assertEquals(Synced(pulled = 1, pushed = 1).ok(), mine.sync())
        assertUnchanged(mine.target)

        theirs.syncAll()
        theirs.save(A, "theirs\n")
        theirs.syncAll()
        mine.save(A, "mine\r\n")
        assertIs<Conflicted>(mine.sync().throwIfError())
        assertEquals(Synced(pulled = 1, pushed = 2).ok(), mine.resolve(A to ConflictSide.LOCAL))
        theirs.syncAll()

        for (device in listOf(mine, theirs)) {
            assertUnchanged(device.target)
            assertSound(device.target)
            for ([path, content] in listOf(A to "mine\r\n", CRLF to "one\r\nedited\r\n", MIXED to "one\r\ntwo\n")) {
                assertEquals(content, device.target.resolve(path).readText(), path)
                assertEquals(content, git(device.target, "cat-file", "blob", "HEAD:$path"), path)
            }
            val link = git(device.target, "ls-tree", "HEAD", LINK)
            assertEquals("${FileMode.SYMLINK}", link.substringBefore(' '))
        }
        assertSound(bare)
        assertEquals("1", git(bare, "rev-list", "--count", "--merges", "main").trim())
    }

    @Test
    fun `commits go both ways between git and the app`() = runBlocking<Unit> {
        val cli = directory.resolve("cli")
        git(directory, "clone", "--quiet", "$bare", "$cli")
        val entry = byteArrayOf(0x85.toByte(), 0, 13, 10, 0xFF.toByte(), 10)
        // The store's own attributes would otherwise change what git commits.
        cli.resolve(".git/info/attributes").writeBytes("*.gpg -text\n".encodeToByteArray())
        cli.resolve(B).writeBytes(entry)
        git(cli, "add", B)
        git(cli, *AUTHOR, "commit", "--quiet", "-m", "Add given password for personal/b to store.")
        git(cli, "push", "--quiet", "origin", "main")

        assertEquals(Synced(pulled = 1, pushed = 0).ok(), mine.sync())

        assertContentEquals(entry, mine.target.resolve(B).readBytes())
        assertEquals("Add given password for personal/b to store.", mine.messages.first().trim())
        assertUnchanged(mine.target)

        mine.save(B, "from the app\r\n")
        mine.syncAll()
        git(cli, "pull", "--quiet", "--ff-only")
        assertEquals("from the app\r\n", cli.resolve(B).readText())
        val by = git(cli, "log", "-1", "--format=%an <%ae> %s").trim()
        assertEquals("pass-kmp test <test@example.invalid> Save $B", by)
    }

    /** Runs the commands that [advice] has, and returns whether all of them worked. */
    private fun follow(advice: String): Boolean {
        assertTrue("${mine.target}" in advice, advice)
        val commands = Regex("\"git ([^\"]+)\"").findAll(advice).map { it.groupValues[1].split(' ') }.toList()
        assertEquals(listOf("add", "commit", "merge"), commands.map { it.first() })
        return commands.all { run(mine.target, *AUTHOR, *it.toTypedArray()).exitCode == 0 }
    }

    @Test
    fun `the advice after a commit from outside works, however far a change of the app came`() = runBlocking<Unit> {
        val changes = mapOf(
            "an edit" to mapOf(A to "new\n", CRLF to "new\r\n"),
            "a rename" to mapOf(A to null, B to "a\n"),
        )
        for ([kind, change] in changes) for (steps in 0..2) for (isAllTaken in listOf(false, true)) {
            val what = "$kind, after $steps steps, with everything in the commit: $isAllTaken"
            var files = 0
            mine.reopen {
                if (it == ChangeStep.CHANGE_FILE && ++files > steps || it == ChangeStep.MOVE_BRANCH) throw Killed()
            }
            assertFailsWith<Killed> {
                mine.store.exclusive {
                    change("Change", change.map { [path, text] ->
                        FileChange(path, text?.let { Ciphertext(it.encodeToByteArray()) })
                    })
                }
            }
            mine.write("outside.txt", what)
            git(mine.target, "add", if (isAllTaken) "-A" else "outside.txt")
            git(mine.target, *AUTHOR, "commit", "--quiet", "-m", "Outside")
            mine.store.close()
            val unfinished = mine.tryOpen().throwIfError().use { checkNotNull(it.unfinished, { what }) }

            assertTrue(follow(unfinished.why.detail), what)

            mine.reopen()
            for ([path, text] in change) assertEquals(text, mine.files[path], what)
            assertEquals(what, mine.files["outside.txt"])
            assertUnchanged(mine.target)
            assertEquals(1, mine.messages.count { it.trim() == "Outside" }, what)
            git(mine.target, "reset", "--quiet", "--hard", "origin/main")
            mine.reopen()
        }
    }

    /** Why the app can't finish what it had begun. */
    private suspend fun whyUnfinished(): String {
        mine.store.close()
        return mine.tryOpen().throwIfError().use { checkNotNull(it.unfinished) }.why.detail
    }

    @Test
    fun `when the merge that it advises has conflicts, it says how to settle those, and not to merge again`() =
        runBlocking<Unit> {
            // The merge must work with this too.
            git(mine.target, "config", "merge.ff", "only")
            for ([side, kept] in listOf("theirs" to "new\n", "ours" to "outside\n")) {
                mine.reopen { if (it == ChangeStep.CHANGE_FILE) throw Killed() }
                assertFailsWith<Killed> {
                    mine.store.exclusive {
                        change("Change", listOf(FileChange(A, Ciphertext("new\n".encodeToByteArray()))))
                    }
                }
                mine.write(A, "outside\n")
                git(mine.target, *AUTHOR, "commit", "--quiet", "-a", "-m", "Outside")
                assertFalse(follow(whyUnfinished()), "it is a conflict")

                val settle = whyUnfinished()
                assertTrue(A in settle, settle)
                assertFalse("git merge" in settle, settle)
                assertTrue("\"git checkout --$side <file>\"" in settle, settle)
                git(mine.target, "checkout", "--$side", A)
                git(mine.target, "add", "-A")

                val end = whyUnfinished()
                assertFalse("git merge" in end || "checkout" in end, end)
                assertTrue("\"git commit --no-edit\"" in end, end)
                git(mine.target, *AUTHOR, "commit", "--no-edit")

                mine.reopen()
                assertEquals(kept, mine.files[A]?.replace("\r\n", "\n"))
                assertUnchanged(mine.target)
                assertEquals(1, mine.messages.count { it.trim() == "Outside" })
                git(mine.target, "reset", "--quiet", "--hard", "origin/main")
                mine.reopen()
            }
        }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "JGit still has an old pack open, which Windows then doesn't delete")
    fun `the advice after a commit from outside works for a sync too`() = runBlocking<Unit> {
        theirs.save(B, "b\n")
        theirs.save(CRLF, "theirs\r\n")
        theirs.syncAll()
        mine.save(A, "mine\n")
        val lock = mine.target.resolve(".git/refs/heads/main.lock")
        server.beforeCommand = { if (Files.notExists(lock)) Files.createFile(lock) }
        assertIs<Outcome.Err<*>>(mine.sync())
        server.beforeCommand = {}
        Files.delete(lock)
        mine.write("outside.txt", "outside")
        git(mine.target, "add", "outside.txt")
        git(mine.target, *AUTHOR, "commit", "--quiet", "-m", "Outside")
        mine.store.close()
        val unfinished = mine.tryOpen().throwIfError().use { checkNotNull(it.unfinished) }

        assertTrue(follow(unfinished.why.detail))

        mine.reopen()
        mine.syncAll()
        val expected = mapOf(A to "mine\n", B to "b\n", CRLF to "theirs\r\n", "outside.txt" to "outside")
        for ([path, text] in expected) {
            assertEquals(text, mine.files[path])
            assertEquals(text, git(bare, "cat-file", "blob", "main:$path"))
        }
        assertUnchanged(mine.target)
    }

    private class Killed : Error()

    private fun gitWorks(): Boolean =
        try {
            run(directory, "--version").exitCode == 0
        } catch (_: IOException) {
            false
        }

    /** Runs git in [workingDirectory], and returns what it wrote to stdout. */
    @IgnorableReturnValue
    private fun git(workingDirectory: Path, vararg args: String): String {
        val result = run(workingDirectory, *args)
        assertEquals(0, result.exitCode, "git ${args.joinToString(" ")} failed:\n${result.stderr}")
        return result.stdout.decodeToString()
    }

    private class ProcessResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    private fun run(workingDirectory: Path, vararg args: String): ProcessResult {
        // stderr goes to a file, so that neither stream can fill up and block the process.
        val stderr = home.resolve("stderr.txt")
        val process = ProcessBuilder("git", *args)
            .directory(workingDirectory.toFile())
            .redirectError(stderr.toFile())
            .apply {
                val path = System.getenv("PATH")
                environment().clear()
                environment() += mapOf(
                    "PATH" to path,
                    "HOME" to "$home",
                    "XDG_CONFIG_HOME" to "${home.resolve("config")}",
                    "GIT_CONFIG_GLOBAL" to "${home.resolve("gitconfig")}",
                    "GIT_CONFIG_NOSYSTEM" to "1",
                    "GIT_TERMINAL_PROMPT" to "0",
                )
            }
            .start()
        process.outputStream.close()
        val stdout = process.inputStream.use { it.readBytes() }
        return ProcessResult(process.waitFor(), stdout, stderr.readText())
    }

    private companion object {
        const val A = "personal/example.com.gpg"
        const val B = "personal/b.gpg"
        const val CRLF = "personal/crlf.gpg"
        const val MIXED = "personal/mixed.gpg"
        const val LINK = "personal/link.gpg"

        /** About the clone's settings, not its content. JGit knows only the old name. */
        const val DEPRECATED_SETTING = "warning: core.fsyncObjectFiles is deprecated; use core.fsync instead"
        val AUTHOR = arrayOf("-c", "user.name=pass-kmp test", "-c", "user.email=test@example.invalid")
        val testKey = TestKeys.rsa()
    }
}
