package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.dircache.DirCacheCheckout
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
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
            runBlocking { store.exclusive { commit(message) } }.throwIfError()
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
                val parent = file.parent
                if (parent != target && Files.list(parent).use { it.count() } == 0L) parent.deleteExisting()
            } else {
                file.apply { parent.createDirectories() }.writeText(content)
            }
        }
    }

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

    private fun conflicts(): List<ConflictedFile> =
        assertIs<Integration.Conflicted>(unchanged { integrate() }.throwIfError()).files

    private fun edited(at: Long) = ConflictVersion(deleted = false, Instant.fromEpochSeconds(at))

    private fun deleted(at: Long) = ConflictVersion(deleted = true, Instant.fromEpochSeconds(at))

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
            ConflictedFile(".passkmp/sites.json", edited(3_000), edited(6_000)),
            ConflictedFile("a.gpg", edited(2_000), edited(4_000)),
            ConflictedFile("personal/.gpg-id", edited(3_000), edited(5_000)),
        )
        assertEquals(expected, conflicts())
        assertEquals(listOf(null, "a", null), expected.map { it.entry?.path })
    }

    @Test
    fun `added on both sides`() {
        start(file("a.gpg", "a"))
        local("new.gpg" to "local", at = 1_000)
        remote("new.gpg" to "remote", at = 2_000)

        assertEquals(listOf(ConflictedFile("new.gpg", edited(1_000), edited(2_000))), conflicts())
    }

    @Test
    fun `deleted here and edited there`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        local("a.gpg" to null, at = 1_000)
        remote("a.gpg" to "remote", at = 2_000)

        assertEquals(listOf(ConflictedFile("a.gpg", deleted(1_000), edited(2_000))), conflicts())
    }

    @Test
    fun `edited here and deleted there`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        local("a.gpg" to "local", at = 1_000)
        remote("a.gpg" to null, at = 2_000)

        assertEquals(listOf(ConflictedFile("a.gpg", edited(1_000), deleted(2_000))), conflicts())
    }

    @Test
    fun `renamed here and edited there is a conflict on the old name`() {
        start(file("old.gpg", "a"), file("b.gpg", "b"))
        local("old.gpg" to null, "new.gpg" to "a", at = 1_000)
        remote("old.gpg" to "remote", at = 2_000)

        assertEquals(listOf(ConflictedFile("old.gpg", deleted(1_000), edited(2_000))), conflicts())
    }

    @Test
    fun `a file on one side and a directory of that name on the other is a conflict`() {
        start(file("a.gpg", "a"))
        local("name.gpg" to "file", at = 1_000)
        remote("name.gpg/deep/one.gpg" to "1", "name.gpg/two.gpg" to "2", at = 2_000)

        val expected = listOf(
            ConflictedFile("name.gpg", edited(1_000), deleted(2_000)),
            ConflictedFile("name.gpg/deep/one.gpg", deleted(1_000), edited(2_000)),
            ConflictedFile("name.gpg/two.gpg", deleted(1_000), edited(2_000)),
        )
        assertEquals(expected, conflicts())
    }

    @Test
    fun `a directory here and a file of that name there is a conflict`() {
        start(file("a.gpg", "a"))
        local("name.gpg/one.gpg" to "1", at = 1_000)
        remote("name.gpg" to "file", at = 2_000)

        val expected = listOf(
            ConflictedFile("name.gpg", deleted(1_000), edited(2_000)),
            ConflictedFile("name.gpg/one.gpg", edited(1_000), deleted(2_000)),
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
    fun `names differing only in case`() {
        start(file("a.gpg", "a"))
        remote("Example.com.gpg" to "1", "example.com.gpg" to "2")

        val expected = UnrepresentableNames(listOf("Example.com.gpg", "example.com.gpg"))
        assertEquals(expected.err(), unchanged { integrate(caseInsensitive = true) })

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

    /** Checks out what integrating gives, as if the app had been killed before the branch moved. */
    private fun crashBeforeTheBranchMoves(before: ObjectId) {
        val _ = repository.updateRef("HEAD").apply {
            setNewObjectId(before)
            isForceUpdate = true
        }.update()
        assertEquals(before, head)
    }

    @Test
    fun `a crash before the branch moved is recovered`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"), file("c.gpg", "c"), file("d.gpg", "d"))
        val before = local("a.gpg" to "a2")
        val tip = remote("b.gpg" to "b2", "c.gpg" to null, "new.gpg" to "new")
        assertDone(1)
        crashBeforeTheBranchMoves(before)

        // Saved after the restart, before the next sync.
        write("d.gpg" to "d2")
        local(message = "Save uncommitted changes.")

        assertDone(1)
        assertStore("a.gpg" to "a2", "b.gpg" to "b2", "d.gpg" to "d2", "new.gpg" to "new")
        assertEquals(tip, history().first().id)
        assertEquals(listOf("Change files", "Save uncommitted changes."), history().drop(1).map { it.fullMessage })
    }

    @Test
    fun `a crash halfway through the files is recovered`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"), file("c.gpg", "c"))
        val tip = remote("a.gpg" to "a2", "b.gpg" to null, "c.gpg" to "c2")
        write("a.gpg" to "a2", "b.gpg" to null)
        local(message = "Save uncommitted changes.")

        assertDone(1)
        assertEquals(tip, head)
        assertStore("a.gpg" to "a2", "c.gpg" to "c2")
    }

    @Test
    fun `a branch that can't be moved is GitIoFailure, and nothing is lost`() {
        start(file("a.gpg", "a"), file("b.gpg", "b"))
        val before = local("a.gpg" to "a2")
        remote("b.gpg" to "b2")
        val lock = target.resolve(".git/refs/heads/main.lock").createFile()

        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(integrate()).error)
        assertEquals(before, head)
        lock.deleteExisting()

        local(message = "Save uncommitted changes.")
        assertDone(1)
        assertStore("a.gpg" to "a2", "b.gpg" to "b2")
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
