package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.dircache.DirCacheCheckout
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.TreeFormatter
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The remote is the branch `remote` in the same repository, as if it had been fetched. */
class IntegratorTest {
    @TempDir
    lateinit var directory: Path

    private val target get() = directory.resolve("store")
    private val identity = CommitIdentity("pass-kmp test", "test@example.invalid")
    private val credentials = object : GitCredentialProvider {
        override fun sshSigners(remote: RemoteUrl) = error("not used")
    }
    private lateinit var store: GitStoreRepository
    private lateinit var git: Git
    private val repository: Repository get() = git.repository

    @AfterEach
    fun close() {
        if (::store.isInitialized) store.close()
        if (::git.isInitialized) git.close()
    }

    /** A clone where both sides have [files]. */
    private fun start(vararg files: RemoteFile) {
        GitEnvironment.install()
        git = Git.init().setInitialBranch("main").setDirectory(target.toFile()).call()
        repository.config.setString("remote", "origin", "url", "ssh://git@example.com/store.git")
        repository.config.save()
        val base = repository.commitFiles("main", *files)
        val access = GitAccess(credentials, KnownHosts(directory.resolve("hosts")))
        store = GitStoreRepository.open(target, identity, access).throwIfError()
        git.close()
        git = Git.open(target.toFile())
        val checkout = DirCacheCheckout(repository, null, repository.lockDirCache(), tree(base))
        assertTrue(checkout.checkout())
        val _ = repository.updateRef("refs/heads/remote").apply { setNewObjectId(base) }.update()
        assertClean()
    }

    private fun parse(id: ObjectId): RevCommit = RevWalk(repository).use { it.parseCommit(id) }

    private fun tree(id: ObjectId): ObjectId = parse(id).tree

    private val head: ObjectId get() = repository.resolve("HEAD")

    private val remote: ObjectId get() = repository.resolve("refs/heads/remote")

    private fun person(at: Long) =
        PersonIdent("pass-kmp test", "test@example.invalid", java.time.Instant.ofEpochSecond(at), ZoneOffset.ofHours(2))

    /** Commits [changes] on the remote. Null deletes the file. */
    @IgnorableReturnValue
    private fun remote(vararg changes: Pair<String, String?>, at: Long = 2_000_000_000): ObjectId {
        val files = files(remote).toMutableMap()
        for ([path, content] in changes) if (content == null) files.remove(path) else files[path] = content
        val all = files.map { [path, content] -> file(path, content) }
        return repository.commitFiles("remote", *all.toTypedArray(), author = person(at))
    }

    /** Commits [changes] in the clone. Null deletes the file. */
    @IgnorableReturnValue
    private fun local(
        vararg changes: Pair<String, String?>,
        message: String = "Change files",
        at: Long? = null,
    ): ObjectId {
        write(*changes)
        if (at == null) {
            commitWithGit(target, message)
        } else {
            val _ = git.add().addFilepattern(".").call()
            val _ = git.add().addFilepattern(".").setUpdate(true).call()
            val _ = git.commit().setMessage(message).setAuthor(person(at)).setCommitter(person(at)).call()
        }
        return head
    }

    private fun write(vararg changes: Pair<String, String?>) {
        for ([path, content] in changes) {
            val file = target.resolve(path)
            if (content == null) {
                file.deleteExisting()
                generateSequence(file.parent) { it.parent }.takeWhile { it != target }
                    .takeWhile { parent -> Files.list(parent).use { it.count() } == 0L }
                    .forEach { it.deleteExisting() }
            } else {
                file.apply { parent.createDirectories() }.writeText(content)
            }
        }
    }

    /** Whether the system that this runs on takes names that differ only in case for the same. */
    private val ignoresCase get() = repository.isWorkTreeCaseInsensitive

    private fun integrate(caseInsensitive: Boolean = false, tip: ObjectId = remote) =
        Integrator(repository, identity, caseInsensitive).integrate(tip)

    private fun files(commit: ObjectId): Map<String, String> = buildMap {
        TreeWalk(repository).use { walk ->
            val _ = walk.addTree(tree(commit))
            walk.isRecursive = true
            while (walk.next()) put(walk.pathString, repository.open(walk.getObjectId(0)).bytes.decodeToString())
        }
    }

    /** What is on disk, except in `.git`. */
    private fun disk(): Map<String, String> = Files.walk(target).use { paths ->
        paths.toList().filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
            .associate { it.relativeTo(target).invariantSeparatorsPathString to it.readText() }
            .filterKeys { !it.startsWith(".git/") }
    }

    /** The commits after the first, oldest first. */
    private fun history(): List<RevCommit> = git.log().call().toList().reversed().drop(1)

    private fun assertClean() {
        val status = git.status().call()
        assertTrue(status.isClean, "${status.uncommittedChanges} ${status.untracked}")
        assertEquals("refs/heads/main", repository.fullBranch)
    }

    private fun assertStore(vararg expected: Pair<String, String>) {
        assertEquals(mapOf(*expected), files(head).toSortedMap())
        assertEquals(mapOf(*expected), disk().toSortedMap())
        assertClean()
    }

    /** Runs [block], and checks that it changes neither history, index nor files. */
    private fun <T> unchanged(block: () -> T): T {
        val index = target.resolve(".git/index")
        val before = Triple(head, index.readBytes(), disk())
        val result = block()
        assertEquals(before.first, head)
        assertContentEquals(before.second, index.readBytes())
        assertEquals(before.third, disk())
        return result
    }

    /** What is in conflict, as integrating finds, and as is found without that. */
    private fun conflicts(): List<ConflictedFile> {
        val files = assertIs<Integration.Conflicted>(unchanged { integrate() }.throwIfError()).files
        val integrator = Integrator(repository, identity, caseInsensitive = false)
        assertEquals(files.ok(), unchanged { integrator.conflicts(remote) })
        return files
    }

    private fun edited(content: String, at: Long): ConflictVersion {
        val id = ObjectInserter.Formatter().use { it.idFor(Constants.OBJ_BLOB, content.encodeToByteArray()) }
        return ConflictVersion(id.name, Instant.fromEpochSeconds(at))
    }

    private fun deleted(at: Long) = ConflictVersion(id = null, Instant.fromEpochSeconds(at))

    private fun assertDone(pulled: Int, result: Outcome<Integration, *> = integrate()) =
        assertEquals(Integration.Done(pulled).ok(), result)

    @Test
    fun `fast-forward`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"), file("personal/c.gpg", "c"))
        remote("a.gpg" to "a2", "b.gpg" to null)
        remote("personal/c.gpg" to null, "work/d.gpg" to "d")

        assertDone(2)

        assertEquals(remote, head)
        assertStore("a.gpg" to "a2", "work/d.gpg" to "d")
        assertTrue(Files.notExists(target.resolve("personal")))
    }

    @Test
    fun `nothing new changes nothing`() {
        start(file("a.gpg", "a"))
        unchanged { assertDone(0) }
        val behind = remote
        local("a.gpg" to "a2")
        unchanged { assertDone(0, integrate(tip = behind)) }
    }

    @Test
    fun `disjoint changes are replayed`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"), file("c.gpg", "c"))
        val messages = listOf("Edit password for a using passkmp.", "Rename c to d.\n\nWith a body,\nå.\n")
        local("a.gpg" to "a2", message = messages[0], at = 1_500_000_000)
        local("c.gpg" to null, "d.gpg" to "c", message = messages[1], at = 1_600_000_000)
        val tip = remote("b.gpg" to "b2")

        assertDone(1)

        val [pulled, first, second] = history()
        assertEquals(tip, pulled.id)
        assertEquals(listOf(pulled.id), first.parents.map { it.id })
        assertEquals(listOf(first.id), second.parents.map { it.id })
        assertEquals(messages, listOf(first, second).map { it.fullMessage })
        assertEquals(listOf(person(1_500_000_000), person(1_600_000_000)), listOf(first, second).map { it.authorIdent })
        assertEquals(listOf(identity, identity), listOf(first, second).map {
            CommitIdentity(it.committerIdent.name, it.committerIdent.emailAddress)
        })
        assertEquals(mapOf("a.gpg" to "a2", "b.gpg" to "b2", "c.gpg" to "c"), files(first))
        assertStore("a.gpg" to "a2", "b.gpg" to "b2", "d.gpg" to "c")
    }

    @Test
    fun `the same change on both sides is no conflict`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"), file("c.gpg", "c"))
        local("a.gpg" to "same", "b.gpg" to null, "new.gpg" to "same")
        val tip = remote("a.gpg" to "same", "b.gpg" to null, "new.gpg" to "same", "c.gpg" to "c2")

        assertDone(1)

        assertEquals(tip, head, "no empty commit is left")
        assertStore("a.gpg" to "same", "c.gpg" to "c2", "new.gpg" to "same")
    }

    @Test
    fun `edited on both sides`() {
        start(file("a.gpg", "a"), file("personal/.gpg-id", "one\ntwo\nthree\n"), file(".passkmp/sites.json", "{}"))
        local("a.gpg" to "local 1", at = 1_000)
        local("a.gpg" to "local 2", at = 2_000)
        // Git would merge these line by line.
        local("personal/.gpg-id" to "zero\none\ntwo\nthree\n", ".passkmp/sites.json" to "{1}", at = 3_000)
        remote("a.gpg" to "remote", at = 4_000)
        remote("personal/.gpg-id" to "one\ntwo\nthree\nfour\n", at = 5_000)
        remote(".passkmp/sites.json" to "{2}", "other.gpg" to "other", at = 6_000)

        val expected = listOf(
            ConflictedFile(".passkmp/sites.json", edited("{1}", 3_000), edited("{2}", 6_000)),
            ConflictedFile("a.gpg", edited("local 2", 2_000), edited("remote", 4_000)),
            ConflictedFile(
                "personal/.gpg-id",
                edited("zero\none\ntwo\nthree\n", 3_000), edited("one\ntwo\nthree\nfour\n", 5_000),
            ),
        )
        assertEquals(expected, conflicts())
        assertEquals(listOf(null, "a", null), expected.map { it.entry?.path })
    }

    @Test
    fun `a conflict with a commit that has no valid committer`() {
        start(file("a.gpg", "a"))
        local("a.gpg" to "local", at = 1_000)
        val valid = parse(remote("a.gpg" to "remote", at = 2_000))
        val lines = valid.rawBuffer.decodeToString().lines()
        val malformed = lines.joinToString("\n") { if (it.startsWith("committer ")) "committer nobody" else it }
        val tip = repository.newObjectInserter().use { inserter ->
            inserter.insert(Constants.OBJ_COMMIT, malformed.encodeToByteArray()).also { inserter.flush() }
        }

        val result = assertIs<Integration.Conflicted>(unchanged { integrate(tip = tip) }.throwIfError())

        assertEquals(listOf(ConflictedFile("a.gpg", edited("local", 1_000), edited("remote", 0))), result.files)
    }

    @Test
    fun `added on both sides`() {
        start(file("a.gpg", "a"))
        local("new.gpg" to "local", at = 1_000)
        remote("new.gpg" to "remote", at = 2_000)

        assertEquals(listOf(ConflictedFile("new.gpg", edited("local", 1_000), edited("remote", 2_000))), conflicts())
    }

    @Test
    fun `deleted here and edited there`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        local("a.gpg" to null, at = 1_000)
        remote("a.gpg" to "remote", at = 2_000)

        assertEquals(listOf(ConflictedFile("a.gpg", deleted(1_000), edited("remote", 2_000))), conflicts())
    }

    @Test
    fun `edited here and deleted there`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        local("a.gpg" to "local", at = 1_000)
        remote("a.gpg" to null, at = 2_000)

        assertEquals(listOf(ConflictedFile("a.gpg", edited("local", 1_000), deleted(2_000))), conflicts())
    }

    @Test
    fun `renamed here and edited there is a conflict on the old name`() {
        start(file("old.gpg", "a"), file("b.gpg", "b"))
        local("old.gpg" to null, "new.gpg" to "a", at = 1_000)
        remote("old.gpg" to "remote", at = 2_000)

        val renamed = deleted(1_000).copy(renamedTo = "new.gpg")
        assertEquals(listOf(ConflictedFile("old.gpg", renamed, edited("remote", 2_000))), conflicts())
    }

    @Test
    fun `a file on one side and a directory of that name on the other is a conflict`() {
        start(file("a.gpg", "a"))
        local("name.gpg" to "file", at = 1_000)
        remote("name.gpg/deep/one.gpg" to "1", "name.gpg/two.gpg" to "2", at = 2_000)

        val expected = listOf(
            ConflictedFile("name.gpg", edited("file", 1_000), deleted(2_000)),
            ConflictedFile("name.gpg/deep/one.gpg", deleted(1_000), edited("1", 2_000)),
            ConflictedFile("name.gpg/two.gpg", deleted(1_000), edited("2", 2_000)),
        )
        assertEquals(expected, conflicts())
    }

    @Test
    fun `a directory here and a file of that name there is a conflict`() {
        start(file("a.gpg", "a"))
        local("name.gpg/one.gpg" to "1", at = 1_000)
        remote("name.gpg" to "file", at = 2_000)

        val expected = listOf(
            ConflictedFile("name.gpg", deleted(1_000), edited("file", 2_000)),
            ConflictedFile("name.gpg/one.gpg", edited("1", 1_000), deleted(2_000)),
        )
        assertEquals(expected, conflicts())
    }

    @Test
    fun `a file that only one side replaced by a directory is no conflict`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"), file("dir.gpg/c.gpg", "c"))
        local("b.gpg" to "b2")
        remote("a.gpg" to null, "a.gpg/inside.gpg" to "new", "dir.gpg/c.gpg" to null, "dir.gpg" to "file")

        assertDone(1)

        assertStore("a.gpg/inside.gpg" to "new", "b.gpg" to "b2", "dir.gpg" to "file")
    }

    @Test
    fun `an unpushed merge commit survives`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"), file("c.gpg", "c"))
        val mine = local("a.gpg" to "local")
        val theirs = remote("a.gpg" to "remote")
        // As resolving a conflict does, keeping the local version.
        val merge = repository.newObjectInserter().use { inserter ->
            val commit = CommitBuilder().apply {
                setTreeId(tree(mine))
                setParentIds(mine, theirs)
                author = person(1_000)
                committer = author
                message = "Resolve sync conflict."
            }
            inserter.insert(commit).also { inserter.flush() }
        }
        val _ = repository.updateRef("HEAD").apply { setNewObjectId(merge) }.update()
        local("c.gpg" to "c2")
        val last = head
        remote("b.gpg" to "b2")

        assertDone(1)

        assertEquals(listOf(last, remote), parse(head).parents.map { it.id })
        assertEquals(listOf(mine, theirs), parse(merge).parents.map { it.id })
        assertTrue(merge in history().map { it.id })
        assertStore("a.gpg" to "local", "b.gpg" to "b2", "c.gpg" to "c2")
    }

    private fun assertMerged(local: ObjectId) = assertEquals(listOf(local, remote), parse(head).parents.map { it.id })

    @Test
    fun `an edit that was reverted here loses to the edit there, and stays in history`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        local("a.gpg" to "local")
        val tip = local("a.gpg" to "a", "b.gpg" to "b2")
        remote("a.gpg" to "remote")

        assertDone(1)

        assertMerged(tip)
        assertStore("a.gpg" to "remote", "b.gpg" to "b2")
    }

    @Test
    fun `the same edit on both sides, but reverted here, stays`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        local("a.gpg" to "same")
        // Replayed on its own, this would undo what the remote did.
        val tip = local("a.gpg" to "a")
        remote("a.gpg" to "same")

        assertDone(1)

        assertMerged(tip)
        assertStore("a.gpg" to "same", "b.gpg" to "b")
    }

    @Test
    fun `the same result through different steps is merged`() {
        start(file("a.gpg", "a"))
        local("a.gpg" to "step")
        val tip = local("a.gpg" to "same")
        remote("a.gpg" to "same")

        assertDone(1)

        assertMerged(tip)
        assertStore("a.gpg" to "same")
    }

    @Test
    fun `merge attributes from the remote change nothing`() {
        val rules = "* merge=union text eol=crlf\n*.gpg merge=union text\n"
        start(file(".gitattributes", rules), file("a.gpg", "1\r\n2\n"), file("b.gpg", "b\r\n"), file("c.gpg", "c"))
        local("a.gpg" to "0\r\n1\r\n2\n", at = 1_000)
        remote("b.gpg" to "b\r\nb\n")
        assertDone(1)
        val entries = mapOf("a.gpg" to "0\r\n1\r\n2\n", "b.gpg" to "b\r\nb\n", "c.gpg" to "c")
        assertEquals(entries + (".gitattributes" to rules), files(head))
        assertEquals(entries, disk() - ".gitattributes") // that one isn't an entry, so its own rule applies
        assertClean()

        remote("a.gpg" to "1\r\n2\n3\n", at = 2_000)
        assertEquals(listOf("a.gpg"), conflicts().map { it.path })
    }

    @Test
    fun `another mode is no conflict for the same content`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        local("a.gpg" to "same")
        repository.commitFiles(
            "remote", RemoteFile("a.gpg", "same".encodeToByteArray(), FileMode.EXECUTABLE_FILE), file("b.gpg", "b"),
        )

        assertDone(1)

        assertEquals(remote, head)
        assertStore("a.gpg" to "same", "b.gpg" to "b")
    }

    @Test
    fun `a submodule, or a git repository in a directory, is no uncommitted change`() {
        val submodule = RemoteFile("sub", "any".encodeToByteArray(), FileMode.GITLINK)
        start(file("a.gpg", "a"), file("dir/b.gpg", "b"), submodule)
        Git.init().setDirectory(target.resolve("dir").toFile()).call().close()
        for (step in 1..2) {
            repository.commitFiles("remote", file("a.gpg", "a$step"), file("dir/b.gpg", "b$step"), submodule)
            assertDone(1)
            assertEquals(remote, head)
            assertEquals("a$step" to "b$step", disk()["a.gpg"] to disk()["dir/b.gpg"])
            Git.init().setDirectory(target.resolve("sub").toFile()).call().close()
        }
    }

    @Test
    fun `the remote can add, change and remove a submodule`() {
        start(file("a.gpg", "a"))
        fun submodule(id: String) = RemoteFile("sub", id.encodeToByteArray(), FileMode.GITLINK)
        for (files in listOf(listOf(submodule("1")), listOf(submodule("2")), emptyList())) {
            repository.commitFiles("remote", file("a.gpg", "a"), *files.toTypedArray())

            assertDone(1)

            assertEquals(remote, head)
            tryCommit().throwIfError()
            assertEquals(remote, head, "nothing is left to commit")
        }
        // The directory is an ordinary one from now on.
        local("sub/b.gpg" to "b")
        assertEquals(mapOf("a.gpg" to "a", "sub/b.gpg" to "b"), files(head))
    }

    @Test
    fun `names differing only in case`() {
        start(file("a.gpg", "a"))
        remote("Example.com.gpg" to "1", "example.com.gpg" to "2")

        val expected = UnrepresentableNames(listOf("Example.com.gpg", "example.com.gpg"))
        assertEquals(expected.err(), unchanged { integrate(caseInsensitive = true) })

        if (ignoresCase) return
        assertDone(1, integrate(caseInsensitive = false))
        assertStore("Example.com.gpg" to "1", "a.gpg" to "a", "example.com.gpg" to "2")
    }

    @Test
    fun `other names that are the same on a case-insensitive system`() {
        val cases = listOf(
            listOf("Personal/a.gpg", "personal/b.gpg") to listOf("Personal", "personal"),
            listOf("deep/Dir/a.gpg", "deep/dir/a.gpg") to listOf("deep/Dir", "deep/dir"),
            listOf("Name.gpg", "name.gpg/a.gpg") to listOf("Name.gpg", "name.gpg"),
            listOf("cafe\u0301.gpg", "caf\u00e9.gpg") to listOf("cafe\u0301.gpg", "caf\u00e9.gpg"),
            listOf("CAFE\u0301.gpg", "caf\u00e9.gpg") to listOf("CAFE\u0301.gpg", "caf\u00e9.gpg"),
        )
        start(file("a.gpg", "a"))
        for ([names, expected] in cases) {
            val files = listOf(file("a.gpg", "a")) + names.map { file(it, "new") }
            val tip = repository.commitFiles("remote", *files.toTypedArray())
            val result = unchanged { integrate(caseInsensitive = true, tip) }
            assertEquals(UnrepresentableNames(expected).err(), result)
        }
    }

    @Test
    fun `a name here and one there that differ in case`() {
        start(file("a.gpg", "a"))
        local("Example.com.gpg" to "local")
        remote("example.com.gpg" to "remote")

        val expected = UnrepresentableNames(listOf("Example.com.gpg", "example.com.gpg"))
        assertEquals(expected.err(), unchanged { integrate(caseInsensitive = true) })
    }

    @Test
    fun `a rename to another case is pulled`() {
        start(file("Example.com.gpg", "1"), file("Personal/a.gpg", "a"))
        remote("Example.com.gpg" to null, "example.com.gpg" to "1", "Personal/a.gpg" to null, "personal/a.gpg" to "a")

        assertDone(1, integrate(caseInsensitive = true))
        assertStore("example.com.gpg" to "1", "personal/a.gpg" to "a")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows can't have such a name")
    fun `a name this system can't store`() {
        start(file("a.gpg", "a"))
        remote("aux.gpg" to "1", "personal/what?.gpg" to "2", "b.gpg" to "b")
        repository.config.setBoolean("core", null, "protectNTFS", true)

        val expected = UnrepresentableNames(listOf("aux.gpg", "personal/what?.gpg"))
        assertEquals(expected.err(), unchanged { integrate() })

        repository.config.setBoolean("core", null, "protectNTFS", false)
        assertDone(1)
    }

    @Test
    fun `a path into the git directory is refused`() {
        start(file("a.gpg", "a"))
        val tip = repository.commitFiles("remote", file("a.gpg", "a"), file(".git/hooks/post-commit", "evil"))

        assertEquals(UnrepresentableNames(listOf(".git/hooks/post-commit")).err(), unchanged { integrate(tip = tip) })
    }

    /**
     * Integrates the remote, and then makes it look as if the app had been killed before the branch moved from where it
     * is now: only [changes] have been made to the files, unless [everything] has. Returns the tip it was to get.
     */
    @IgnorableReturnValue
    private fun interrupt(vararg changes: Pair<String, String?>, everything: Boolean = false): ObjectId {
        val before = head
        val old = disk()
        assertIs<Integration.Done>(integrate(ignoresCase).throwIfError())
        val tip = head
        if (everything) {
            moveHead(before)
        } else {
            goTo(before, old)
            write(*changes)
        }
        InterruptedIntegration(repository, caseInsensitive = false).begin(before, tip)
        assertEquals(tip, interrupted)
        assertEquals(before, head)
        return tip
    }

    private fun moveHead(commit: ObjectId) {
        val _ = repository.updateRef("HEAD").apply {
            setNewObjectId(commit)
            isForceUpdate = true
        }.update()
    }

    /** Makes the clone what it was at [commit], with these [files]. */
    private fun goTo(commit: ObjectId, files: Map<String, String> = files(commit)) {
        moveHead(commit)
        replaceIndex(repository, tree(commit))
        for (path in disk().keys - files.keys) write(path to null)
        write(*files.toList().toTypedArray())
        assertClean()
    }

    /** The tip of an integration that has begun and not ended. */
    private val interrupted: ObjectId? get() = repository.exactRef("refs/passkmp/integrating")?.objectId

    private fun reopen() {
        store.close()
        val access = GitAccess(credentials, KnownHosts(directory.resolve("hosts")))
        store = GitStoreRepository.open(target, identity, access).throwIfError()
        assertNull(store.unfinished)
    }

    private fun tryCommit(message: String = "Save uncommitted changes.") =
        runBlocking { store.commitWritten(message) }

    @Test
    fun `what the remote undid after an interruption stays undone`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        remote("new.gpg" to "new", "b.gpg" to "b2")
        interrupt(everything = true)
        remote("new.gpg" to null, "b.gpg" to "b")

        reopen()
        local(message = "Save uncommitted changes.")

        assertDone(1)
        assertEquals(remote, head)
        assertStore("a.gpg" to "a", "b.gpg" to "b")
    }

    @Test
    fun `an interrupted integration is finished, however far it came`() {
        val steps = listOf<Pair<String, String?>>(
            "b.gpg" to null, "dir.gpg/x.gpg" to null, "personal/c.gpg" to null, "dir.gpg" to "file",
            "e.gpg" to "e2", "work/new.gpg" to "new",
        )
        start(
            file("a.gpg", "a"), file("b.gpg", "b"), file("dir.gpg/x.gpg", "x"), file("e.gpg", "e"),
            file("personal/c.gpg", "c"),
        )
        val base = head
        remote(*steps.toTypedArray())
        for (count in 0..steps.size) {
            goTo(base)
            val mine = local("a.gpg" to "a$count", message = "Edit a")
            val tip = interrupt(*steps.take(count).toTypedArray())

            // Both ways: at the start of a block, and when opening.
            if (count % 2 == 0) tryCommit().throwIfError() else reopen()

            assertEquals(tip, head, "$count")
            assertNull(interrupted, "$count")
            assertEquals(listOf("Edit a", "Change files"), git.log().call().take(2).map { it.fullMessage })
            assertEquals(parse(mine).authorIdent, parse(head).authorIdent, "the local commit survives")
            assertStore("a.gpg" to "a$count", "dir.gpg" to "file", "e.gpg" to "e2", "work/new.gpg" to "new")
            assertDone(0)
        }
    }

    @Test
    fun `a file where the remote has a directory now is finished`() {
        start(file("a.gpg", "a"), file("name.gpg", "file"))
        val base = head
        remote("name.gpg" to null, "name.gpg/deep/x.gpg" to "x")
        for (steps in listOf(emptyList(), listOf<Pair<String, String?>>("name.gpg" to null))) {
            goTo(base)
            val tip = interrupt(*steps.toTypedArray())
            reopen()
            assertEquals(tip, head)
            assertStore("a.gpg" to "a", "name.gpg/deep/x.gpg" to "x")
        }
    }

    @Test
    fun `interrupted after the branch moved`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        val before = head
        remote("b.gpg" to "b2")
        assertDone(1)
        val tip = head
        InterruptedIntegration(repository, caseInsensitive = false).begin(before, tip)

        write("a.gpg" to "mine", "b.gpg" to "b")
        reopen()

        assertEquals(tip, head)
        assertNull(interrupted)
        // Those are the user's changes, also the one that goes back to an older version.
        assertEquals("mine" to "b", disk()["a.gpg"] to disk()["b.gpg"])
    }

    @Test
    fun `a commit on top of a finished integration is kept`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        val before = head
        remote("b.gpg" to "b2")
        assertDone(1)
        val tip = head
        val mine = local("a.gpg" to "a2")
        InterruptedIntegration(repository, caseInsensitive = false).begin(before, tip)

        reopen()

        assertEquals(mine, head)
        assertNull(interrupted)
        assertStore("a.gpg" to "a2", "b.gpg" to "b2")
    }

    @Test
    fun `what was changed after the interruption is kept, and committed on top`() {
        val names = listOf("deleted", "edited", "gone", "other", "pulled")
        start(*names.map { file("$it.gpg", it) }.toTypedArray())
        remote(
            "deleted.gpg" to "2", "edited.gpg" to "2", "gone.gpg" to null, "pulled.gpg" to "2", "new.gpg" to "2",
        )
        val tip = interrupt("pulled.gpg" to "2")
        write(
            "deleted.gpg" to null, "edited.gpg" to "mine", "gone.gpg" to "mine", "other.gpg" to "mine",
            "new.gpg" to "mine", "untracked.gpg" to "mine",
        )

        reopen()

        // Where JGit deletes a file before it writes the new one, it can't be told who deleted it. So it comes back.
        val deleted = listOfNotNull(("deleted.gpg" to "2").takeIf { ignoresCase })
        val expected = (deleted + listOf(
            "edited.gpg" to "mine", "gone.gpg" to "mine", "new.gpg" to "mine", "other.gpg" to "mine",
            "pulled.gpg" to "2", "untracked.gpg" to "mine",
        )).toTypedArray()
        assertEquals(tip, head)
        assertEquals(mapOf(*expected), disk().toSortedMap())
        val status = git.status().call()
        assertEquals(setOf("edited.gpg", "new.gpg", "other.gpg"), status.modified)
        assertEquals(setOf("gone.gpg", "untracked.gpg"), status.untracked)
        assertEquals(setOf("deleted.gpg") - deleted.map { it.first }, status.missing)

        local(message = "Save uncommitted changes.")
        assertEquals(listOf(tip), parse(head).parents.map { it.id })
        assertStore(*expected)
    }

    @Test
    fun `untracked files in the way are kept`() {
        start(file("a.gpg", "a"), file(".gitignore", "*.log\n"))
        remote("trace.log" to "remote", "x.log/new.gpg" to "remote", "notes" to "remote", "z.gpg" to "z")
        val tip = interrupt()
        write("trace.log" to "mine", "x.log" to "mine", "notes/y.log" to "mine")

        reopen()

        assertEquals(tip, head)
        val expected = mapOf(
            ".gitignore" to "*.log\n", "a.gpg" to "a", "notes/y.log" to "mine", "trace.log" to "mine",
            "x.log" to "mine", "z.gpg" to "z",
        )
        assertEquals(expected, disk().toSortedMap())
    }

    @Test
    fun `line endings that git converted are not taken for a change`() {
        start(file(".gitattributes", "* text eol=crlf\n"), file("a.txt", "1\n2\n"), file("b.txt", "1\n2\n"))
        assertEquals("1\r\n2\r\n", disk()["a.txt"])
        remote(".gitattributes" to "* -text\n", "a.txt" to "3\n4\n", "b.txt" to null, "c.gpg" to "\r\n\n")
        val tip = interrupt(".gitattributes" to "* -text\n")

        reopen()

        assertEquals(tip, head)
        assertStore(".gitattributes" to "* -text\n", "a.txt" to "3\n4\n", "c.gpg" to "\r\n\n")
    }

    @Test
    fun `renames to another case are finished on a case-insensitive system`() {
        start(file("Example.com.gpg", "1"), file("Other.gpg", "1"), file("b.gpg", "b"))
        remote(
            "Example.com.gpg" to null, "example.com.gpg" to "1", "Other.gpg" to null, "other.gpg" to "2",
            "b.gpg" to "b2",
        )
        val tip = interrupt("Example.com.gpg" to null, "b.gpg" to null) // JGit deletes before it writes there

        assertEquals(Unit.ok(), InterruptedIntegration(repository, caseInsensitive = true).finish())

        assertEquals(tip, head)
        assertStore("b.gpg" to "b2", "example.com.gpg" to "1", "other.gpg" to "2")
    }

    @Test
    fun `a directory renamed to another case has no old file left when the new ones are written`() {
        start(file("Personal/Deep/c.gpg", "c"), file("Personal/a.gpg", "a"), file("Personal/b.gpg", "b"))
        val old = head
        remote(
            "Personal/a.gpg" to null, "Personal/b.gpg" to null, "Personal/Deep/c.gpg" to null,
            "personal/a.gpg" to "a2", "personal/b.gpg" to "b2", "personal/deep/c.gpg" to "c",
        )
        val tip = interrupt()
        // Without its content, the first file can't be written, so this stops there.
        val first = checkNotNull(repository.resolve("${tip.name}:personal/a.gpg"))
        deleteObject(first)
        val result = InterruptedIntegration(repository, caseInsensitive = true).finish()

        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(result).error)
        // If one were left, a case-insensitive system would keep the old name of the directory for the new files.
        assertEquals(emptyMap(), disk())
        assertTrue(Files.notExists(target.resolve("Personal")))
        assertEquals(old, head)

        // It is finished the next time, although neither the old nor the new files are there.
        repository.newObjectInserter().use {
            assertEquals(first, it.insert(Constants.OBJ_BLOB, "a2".encodeToByteArray()))
            it.flush()
        }
        assertEquals(Unit.ok(), InterruptedIntegration(repository, caseInsensitive = true).finish())
        assertEquals(tip, head)
        assertStore("personal/a.gpg" to "a2", "personal/b.gpg" to "b2", "personal/deep/c.gpg" to "c")
    }

    @Test
    fun `a file changed since keeps its old name when its directory is renamed to another case`() {
        start(file("Personal/a.gpg", "a"), file("Personal/b.gpg", "b"))
        remote(
            "Personal/a.gpg" to null, "Personal/b.gpg" to null, "personal/a.gpg" to "a2", "personal/b.gpg" to "b2",
        )
        interrupt()
        write("Personal/a.gpg" to "mine")

        assertEquals(Unit.ok(), InterruptedIntegration(repository, caseInsensitive = true).finish())

        // The directory is still there, and where its name is the same, it keeps the one that it has.
        val b = if (ignoresCase) "Personal/b.gpg" else "personal/b.gpg"
        assertEquals(mapOf("Personal/a.gpg" to "mine", b to "b2"), disk())
    }

    @Test
    fun `an integration with a file that is too large to load is finished`() {
        val size = 50 * 1024 * 1024 + 1 // more than JGit loads at once
        start(file(".gitattributes", "*.txt text eol=crlf\n"), file("a.gpg", "a"))
        val text = ByteArray(size) { 'a'.code.toByte() }
        val big = mapOf("big.gpg" to ByteArray(size), "big.txt" to text + "\n".encodeToByteArray())
        val tip = repository.commitFiles(
            "remote", file(".gitattributes", "*.txt text eol=crlf\n"), file("a.gpg", "a2"),
            *big.map { [path, content] -> RemoteFile(path, content) }.toTypedArray(),
        )
        // They were written before the interruption.
        target.resolve("big.gpg").writeBytes(big.getValue("big.gpg"))
        target.resolve("big.txt").writeBytes(text + "\r\n".encodeToByteArray())
        InterruptedIntegration(repository, caseInsensitive = false).begin(head, tip)

        reopen()

        assertEquals(tip, head)
        assertEquals("a2", target.resolve("a.gpg").readText())
        assertClean()
    }

    @Test
    fun `a branch that can't be moved is GitIoFailure, and the next block finishes`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        val before = local("a.gpg" to "a2")
        remote("b.gpg" to "b2")
        val lock = target.resolve(".git/refs/heads/main.lock").createFile()

        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrate()).error)
        assertEquals(before, head)
        assertTrue(interrupted != null)

        // It can't be finished yet, so nothing is committed.
        write("a.gpg" to "a3")
        assertIs<Outcome.Err<*>>(tryCommit())
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrate()).error)
        assertEquals(before, head)
        lock.deleteExisting()

        tryCommit("Edit a").throwIfError()
        assertNull(interrupted)
        assertEquals(listOf("Change files", "Change files", "Edit a"), history().map { it.fullMessage })
        assertEquals(mapOf("a.gpg" to "a2", "b.gpg" to "b2"), files(history()[1]))
        assertStore("a.gpg" to "a3", "b.gpg" to "b2")
        assertDone(0)
    }

    @Test
    fun `a block whose integration can't be finished commits nothing, even when it could be later`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        remote("b.gpg" to "b2")
        interrupt()
        val before = head
        val lock = target.resolve(".git/refs/heads/main.lock").createFile()

        val result = runBlocking {
            store.exclusive {
                lock.deleteExisting()
                change("Edit a", listOf(FileChange("a.gpg", Ciphertext("a2".encodeToByteArray()))))
            }
        }

        assertIs<NotChanged>(assertIs<Outcome.Err<*>>(result).error)
        assertEquals(before, head)
    }

    @Test
    fun `an integration that can't be finished when opening is finished later, without opening again`() {
        assumeTrue("posix" in target.fileSystem.supportedFileAttributeViews())
        start(file("a.gpg", "a"), file("personal/b.gpg", "b"))
        val before = head
        remote("a.gpg" to "a2", "personal/b.gpg" to "b2", "personal/new.gpg" to "new")
        val personal = target.resolve("personal")
        val access = GitAccess(credentials, KnownHosts(directory.resolve("hosts")))
        personal.setPosixFilePermissions(PosixFilePermissions.fromString("r-x------"))
        try {
            assumeFalse(Files.isWritable(personal))
            // Like a full disk, this stops the checkout halfway.
            assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrate()).error)
            assertEquals("a2" to "b", disk()["a.gpg"] to disk()["personal/b.gpg"])
            store.close()
            store = GitStoreRepository.open(target, identity, access).throwIfError()
            assertFalse(checkNotNull(store.unfinished).isChange)
            // Not to be taken for deleted files.
            personal.setPosixFilePermissions(PosixFilePermissions.fromString("---------"))
            assertIs<Outcome.Err<*>>(tryCommit())
            assertEquals(before, head)
        } finally {
            personal.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }

        assertEquals(Unit.ok(), runBlocking { store.finishInterrupted() })
        assertEquals(remote, head)
        assertStore("a.gpg" to "a2", "personal/b.gpg" to "b2", "personal/new.gpg" to "new")
    }

    @Test
    fun `a commit made with git after an interruption never leaves the branch`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        val before = local("a.gpg" to "a2")
        remote("b.gpg" to "b2")
        val lock = target.resolve(".git/refs/heads/main.lock").createFile()
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrate()).error)
        lock.deleteExisting()
        assertEquals(before, repository.exactRef("refs/passkmp/before")?.objectId, "the old tip is kept")
        val mine = local("mine.gpg" to "mine")

        store.close()
        val access = GitAccess(credentials, KnownHosts(directory.resolve("hosts")))
        store = GitStoreRepository.open(target, identity, access).throwIfError()

        assertEquals(mine, head)
        assertStore("a.gpg" to "a2", "b.gpg" to "b2", "mine.gpg" to "mine")
        val why = assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrate()).error)
        assertTrue("git merge --no-ff --no-edit -X no-renames refs/passkmp/integrating" in why.detail, why.detail)
        assertEquals(mine, head)
    }

    /** As one that a version of the app began which didn't keep the old tip. */
    @Test
    fun `without the old tip, only what loses no commit is finished`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        remote("b.gpg" to "b2")
        val tip = interrupt()
        fun forgetOldTip() {
            val _ = repository.updateRef("refs/passkmp/before").apply { isForceUpdate = true }.delete()
        }
        forgetOldTip()
        reopen()
        assertEquals(tip, head)

        local("a.gpg" to "a2")
        remote("b.gpg" to "b3")
        val replayed = interrupt()
        forgetOldTip()
        val before = head
        assertIs<Outcome.Err<*>>(InterruptedIntegration(repository, caseInsensitive = false).finish())
        assertEquals(before to replayed, head to interrupted)
    }

    @Test
    fun `an integration leaves no ref behind`() {
        start(file("a.gpg", "a"))
        remote("a.gpg" to "a2")
        assertDone(1)
        assertEquals(emptyList(), repository.refDatabase.getRefsByPrefix("refs/passkmp/"))
    }

    private fun deleteObject(id: ObjectId) =
        // Not by its path, as it is read-only, and Windows wouldn't.
        assertTrue(target.resolve(".git/objects/${id.name.take(2)}/${id.name.drop(2)}").toFile().delete())

    @Test
    fun `a missing commit is GitIoFailure`() {
        start(file("a.gpg", "a"))
        val missing = remote("a.gpg" to "a2")
        remote("a.gpg" to "a3")
        deleteObject(missing)
        git.close()
        git = Git.open(target.toFile())

        val error = assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(unchanged { integrate() }).error)
        assertTrue(missing.name in error.detail, error.detail)
    }

    @Test
    fun `unpushed commits with one missing is GitIoFailure`() {
        start(file("a.gpg", "a"))
        val missing = local("a.gpg" to "a2")
        local("a.gpg" to "a3")
        deleteObject(missing)
        reopen()

        val error = assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(store.unpushedCommits()).error)
        assertTrue(missing.name in error.detail, error.detail)
    }

    private fun assertRefused(what: String) {
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(unchanged { integrate() }, what).error, what)
    }

    @Test
    fun `uncommitted changes are never overwritten`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        remote("a.gpg" to "a2", "new.gpg" to "new", "work" to "file", "dir/new.gpg" to "new")
        val changes = listOf<Pair<String, String?>>(
            "a.gpg" to "mine", "b.gpg" to "mine", "b.gpg" to null, "new.gpg" to "mine", "other.gpg" to "mine",
        )
        for (change in changes) {
            write(change)
            assertRefused("$change")
            write("a.gpg" to "a", "b.gpg" to "b")
            for (path in listOf("new.gpg", "other.gpg")) Files.deleteIfExists(target.resolve(path))
            assertClean()
        }
        assertDone(1)
    }

    @Test
    fun `an ignored file in the way is never overwritten`() {
        start(file("a.gpg", "a"), file(".gitignore", "*.log\nbuild\n"))
        remote("trace.log" to "remote", "build/x" to "remote", "notes" to "remote")

        write("trace.log" to "mine")
        assertRefused("the same name")
        write("trace.log" to null, "build" to "mine")
        assertRefused("a file where a directory is needed")
        write("build" to null, "notes/x.log" to "mine")
        assertRefused("a directory where a file is needed")
        write("notes/x.log" to null, "trace.log" to "remote")

        assertDone(1) // with the same content, nothing is lost
        assertStore(
            ".gitignore" to "*.log\nbuild\n", "a.gpg" to "a", "build/x" to "remote", "notes" to "remote",
            "trace.log" to "remote",
        )
    }

    @Test
    fun `unrelated histories are GitIoFailure`() {
        start(file("a.gpg", "a"))
        val other = repository.commitFiles("other", file("b.gpg", "b"))

        val error = assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(unchanged { integrate(tip = other) }).error)
        assertTrue("no common" in error.detail, error.detail)
    }

    /** Makes a commit with [parents] and [files]. */
    private fun commit(parents: List<ObjectId>, vararg files: RemoteFile): ObjectId {
        val tree = tree(repository.commitFiles("scratch", *files))
        return repository.newObjectInserter().use { inserter ->
            val commit = CommitBuilder().apply {
                setTreeId(tree)
                setParentIds(parents)
                author = person(1_000)
                committer = author
                message = "Merge"
            }
            inserter.insert(commit).also { inserter.flush() }
        }
    }

    @Test
    fun `with several merge bases, a file is changed when it differs from any of them`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        val left = local("a.gpg" to "left")
        val right = remote("b.gpg" to "right")
        // Each side merged the two, so both are merge bases.
        val both = arrayOf(file("a.gpg", "left"), file("b.gpg", "right"))
        val ours = commit(listOf(left, right), *both, file("ours.gpg", "ours"))
        val theirs = commit(listOf(right, left), *both, file("theirs.gpg", "theirs"))
        val theirsWithout = commit(listOf(right, left), file("a.gpg", "a"), file("b.gpg", "right"))
        val _ = git.reset().setMode(ResetCommand.ResetType.HARD).setRef(ours.name).call()

        val result = assertIs<Integration.Conflicted>(unchanged { integrate(tip = theirsWithout) }.throwIfError())
        assertEquals(listOf("a.gpg"), result.files.map { it.path })

        assertDone(1, integrate(tip = theirs))
        assertEquals(listOf(ours, theirs), parse(head).parents.map { it.id })
        assertStore("a.gpg" to "left", "b.gpg" to "right", "ours.gpg" to "ours", "theirs.gpg" to "theirs")
    }

    @Test
    fun `a conflict is resolved when one of the merge bases has a file for its directory`() {
        start(file("a.gpg", "a"), file("name.gpg", "file"))
        val base = head
        for ([side, kept] in listOf(ConflictSide.LOCAL to "ours", ConflictSide.REMOTE to "theirs")) {
            val withFile = commit(listOf(base), file("a.gpg", "a2"), file("name.gpg", "file"))
            val withDirectory = commit(listOf(base), file("a.gpg", "a"), file("name.gpg/x.gpg", "x"))
            // Both orders, as the merge starts from the first base.
            for (parents in listOf(listOf(withFile, withDirectory), listOf(withDirectory, withFile))) {
                val ours = commit(parents, file("a.gpg", "a2"), file("name.gpg/x.gpg", "ours"))
                val theirs = commit(parents.reversed(), file("a.gpg", "a2"), file("name.gpg/x.gpg", "theirs"))
                val _ = git.reset().setMode(ResetCommand.ResetType.HARD).setRef(ours.name).call()
                val conflict = assertIs<Integration.Conflicted>(integrate(tip = theirs).throwIfError())
                assertEquals(listOf("name.gpg/x.gpg"), conflict.files.map { it.path })

                val resolution = Resolution(conflict.files.associateWith { side })
                assertDone(1, Integrator(repository, identity, caseInsensitive = false).integrate(theirs, resolution))

                assertEquals(listOf(ours, theirs), parse(head).parents.map { it.id })
                assertStore("a.gpg" to "a2", "name.gpg/x.gpg" to kept)
            }
        }
    }

    private fun insert(tree: ObjectId, vararg parents: ObjectId): ObjectId =
        repository.newObjectInserter().use { inserter ->
            val author = person(at = 2_000_000_000)
            insertCommit(inserter, tree, parents.toList(), "Change files", author, author).also { inserter.flush() }
        }

    @Test
    fun `a malformed tree in a commit of the remote is an error`() {
        start(file("a.gpg", "a"))
        val base = head
        val malformed = insert(repository.insertMalformedTree(), base)
        local("a.gpg" to "mine")
        val tip = insert(tree(remote("a.gpg" to "theirs")), malformed)

        // The tip itself, and one that is only read to find out when a file was changed.
        for (remoteTip in listOf(malformed, tip)) {
            val conflicts = Integrator(repository, identity, caseInsensitive = false).conflicts(remoteTip)
            assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(conflicts).error)
            assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrate(tip = remoteTip)).error)
        }

        assertEquals("mine", target.resolve("a.gpg").readText())
        assertClean()
    }

    @Test
    fun `a malformed tree that both sides have deleted since is an error`() {
        start(file("a.gpg", "a"))
        val base = repository.newObjectInserter().use { inserter ->
            val tree = TreeFormatter()
            tree.append("a.gpg", FileMode.REGULAR_FILE, files(repository, tree(head)).single().id)
            tree.append("old", FileMode.TREE, repository.insertMalformedTree())
            inserter.insert(tree).also { inserter.flush() }
        }.let { insert(it, head) }
        val theirs = insert(tree(remote("a.gpg" to "theirs")), base)
        val other = insert(tree(remote("a.gpg" to "a", "b.gpg" to "b")), base)
        val mine = insert(tree(local("a.gpg" to "mine")), base)
        val _ = repository.updateRef("HEAD").apply { setNewObjectId(mine) }.forceUpdate()
        val integrator = Integrator(repository, identity, caseInsensitive = false)

        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrator.integrate(other)).error)
        val conflicts = integrator.conflicts(theirs).throwIfError()
        assertEquals(listOf("a.gpg"), conflicts.map { it.path })
        val resolution = Resolution(conflicts.associateWith { ConflictSide.REMOTE })
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrator.integrate(theirs, resolution)).error)

        assertEquals(mine, head)
        assertEquals("mine", target.resolve("a.gpg").readText())
        assertClean()
    }

    @Test
    fun `a clone that disappeared is an error`() {
        start(file("a.gpg", "a"))
        val tip = remote("a.gpg" to "a2")
        val files = disk()
        assertTrue(target.resolve(".git").toFile().deleteRecursively())

        val integrator = Integrator(repository, identity, caseInsensitive = false)
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrator.integrate(tip)).error)
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrator.conflicts(tip)).error)
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(store.conflicts()).error)
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(store.unpushedCommits()).error)
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(store.hasUncommittedFiles()).error)
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(runBlocking { store.sync() }).error)
        val change = listOf(FileChange("a.gpg", Ciphertext("a3".encodeToByteArray())))
        val result = runBlocking { store.exclusive { change("Edit a", change) } }
        assertIs<NotChanged>(assertIs<Outcome.Err<*>>(result).error)

        assertEquals(files, disk())
        assertTrue(Files.notExists(target.resolve(".git")))
    }

    @Test
    fun `hooks are not run`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        val marker = directory.resolve("hook-was-run")
        val hooks = target.resolve(".git/hooks").createDirectories()
        for (hook in listOf("pre-commit", "post-commit", "post-checkout", "post-merge", "post-rewrite", "pre-rebase")) {
            hooks.resolve(hook).writeText("#!/bin/sh\necho $hook >> '$marker'\n")
            assertTrue(hooks.resolve(hook).toFile().setExecutable(true))
        }
        local("a.gpg" to "a2")
        remote("b.gpg" to "b2")

        assertDone(1)
        assertTrue(Files.notExists(marker))
        assertNull(target.toFile().list()!!.find { it.endsWith(".tmp") })
    }
}

/** Adds a tree that ends in the middle of an entry. */
internal fun Repository.insertMalformedTree(): ObjectId = newObjectInserter().use { inserter ->
    inserter.insert(Constants.OBJ_TREE, "100644 a".encodeToByteArray()).also { inserter.flush() }
}
