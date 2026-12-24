package no.rosbach.pass.git

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CloneTargetNotEmpty
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.RemoteHasNoBranch
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.ssh.SshPublicKey
import no.rosbach.pass.git.ssh.SshSignatureAlgorithm
import no.rosbach.pass.git.ssh.SshSigner
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectIdRef
import org.eclipse.jgit.lib.Ref
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.SymbolicRef
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.transport.UploadPack
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class GitStoreRepositoryTest {
    @TempDir
    lateinit var directory: Path

    private val identity = CommitIdentity("pass-kmp test", "test@example.invalid")
    private val credentials = object : GitCredentialProvider {
        override fun sshSigners(remote: RemoteUrl) = signers
    }

    /** What there is to log in with. */
    @Volatile
    private var signers: Outcome<List<SshSigner>, GitIoFailure> = listOf(softwareSigner).ok()
    private val access by lazy { GitAccess(credentials, KnownHosts(directory.resolve("known_hosts"))) }

    /** The only thing in [parent], when there is one. */
    private val target get() = parent.resolve("store")
    private val parent by lazy { directory.resolve("stores").createDirectory() }
    private lateinit var server: GitTestServer

    @BeforeEach
    fun startServer() {
        server = GitTestServer(directory.resolve("remote.git"), softwareSigner.publicKey)
        trust(server)
    }

    @AfterEach
    fun stopServer() = server.close()

    private fun trust(server: GitTestServer) = access.knownHosts.trust(server.hostKey("ssh-ed25519")).throwIfError()

    private suspend fun tryClone(server: GitTestServer = this.server, target: Path = this.target) =
        GitStoreRepository.clone(server.remote, target, identity, access)

    private suspend fun clone() = tryClone().throwIfError()

    private fun open() = GitStoreRepository.open(target, identity, access)

    private suspend fun GitStoreRepository.commit(message: String) = exclusive { commit(message) }.throwIfError()

    /** Looks at the clone from the outside. */
    @IgnorableReturnValue
    private fun <T> inspect(block: Git.() -> T): T = Git.open(target.toFile()).use(block)

    private fun Git.commits(): List<RevCommit> = log().call().toList()

    private fun assertClean() = inspect {
        val status = status().call()
        assertTrue(status.isClean, "${status.uncommittedChanges} ${status.untracked}")
    }

    @Test
    fun `clone checks out the remote's default branch`() = runBlocking {
        for (branch in listOf("main", "team/store")) {
            GitTestServer(directory.resolve("$branch.git"), softwareSigner.publicKey, branch).use { server ->
                trust(server)
                val other = server.repository.commitFiles("another", file("other.gpg", "other"))
                val tip = server.repository.commitFiles(branch, file("personal/example.com.gpg", "entry"))
                val target = parent.resolve(branch)

                tryClone(server, target).throwIfError().use { store ->
                    assertEquals(target, store.directory)
                    assertEquals("entry", target.resolve("personal/example.com.gpg").readText())
                    assertFalse(target.resolve("other.gpg").exists())
                    assertEquals(0.ok(), store.unpushedCommits())
                }
                Git.open(target.toFile()).use { git ->
                    assertEquals("refs/heads/$branch", git.repository.fullBranch)
                    assertEquals(tip, git.repository.resolve("HEAD"))
                    assertNotEquals(other, tip)
                    assertEquals(tip, git.repository.resolve("refs/remotes/origin/$branch"))
                    assertTrue(git.status().call().isClean)
                    val config = git.repository.config
                    assertEquals(server.remote.ok(), RemoteUrl.parse(config.getString("remote", "origin", "url")))
                    // Without a "+", so that a rewritten remote can't replace the tracking branch.
                    assertEquals(
                        listOf("refs/heads/$branch:refs/remotes/origin/$branch"),
                        config.getStringList("remote", "origin", "fetch").toList(),
                    )
                }
            }
        }
    }

    @Test
    fun `an existing empty directory is used`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        target.createDirectory()

        clone().close()

        assertEquals("entry", target.resolve("example.com.gpg").readText())
        assertEquals(listOf(target), parent.listDirectoryEntries())
    }

    @Test
    fun `missing parent directories are created`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        val nested = parent.resolve("a/b/store")

        tryClone(target = nested).throwIfError().close()

        assertEquals("entry", nested.resolve("example.com.gpg").readText())
    }

    @Test
    fun `a failed clone leaves nothing behind`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        var during = emptyList<Path>()
        server.beforeCommand = {
            // The first command only looks at the branches.
            if (server.commands.size == 2) {
                during = parent.listDirectoryEntries().filter { it.resolve(".git/HEAD").exists() }
                server.dropConnections()
            }
        }

        assertEquals(RemoteUnreachable("127.0.0.1").err(), tryClone())
        assertEquals(1, during.size, "the clone had begun")
        assertEquals(emptyList(), parent.listDirectoryEntries())

        val stranger = GitAccess(credentials, KnownHosts(directory.resolve("no_hosts")))
        val result = GitStoreRepository.clone(server.remote, target, identity, stranger)
        assertIs<UnknownHostKey>(assertIs<Outcome.Err<*>>(result).error)
        assertEquals(emptyList(), parent.listDirectoryEntries())
    }

    @Test
    fun `a name that can't be checked out is UnrepresentableNames, and leaves nothing behind`() = runBlocking {
        // No system may have a file inside a git directory.
        server.repository.commitFiles("main", file("a/.git/config", "[core]"), file("example.com.gpg", "entry"))

        assertEquals(UnrepresentableNames(listOf("a/.git/config")).err(), tryClone())
        assertEquals(emptyList(), parent.listDirectoryEntries())
    }

    @Test
    fun `a cancelled clone leaves nothing behind`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        val started = CompletableDeferred<Unit>()
        val done = CountDownLatch(1)
        server.beforeCommand = {
            started.complete(Unit)
            done.await()
        }

        val call = async(Dispatchers.Default) { tryClone() }
        withTimeout(5.seconds) {
            started.await()
            call.cancelAndJoin()
        }
        done.countDown()

        assertEquals(emptyList(), parent.listDirectoryEntries())
    }

    @Test
    fun `an existing non-empty directory is CloneTargetNotEmpty and is untouched`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        target.createDirectory().resolve("notes.txt").writeText("mine")
        val aFile = parent.resolve("file").createFile()
        val aLink = Files.createSymbolicLink(parent.resolve("link"), directory.resolve("missing"))

        for (existing in listOf(target, aFile, aLink)) {
            assertEquals(CloneTargetNotEmpty.err(), tryClone(target = existing), existing.name)
        }

        assertEquals("mine", target.resolve("notes.txt").readText())
        assertEquals(setOf(target, aFile, aLink), parent.listDirectoryEntries().toSet())
        assertEquals(0, server.connections)
    }

    @Test
    fun `what appears in the target while cloning is untouched`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        server.beforeCommand = { target.writeText("mine") }

        assertEquals(CloneTargetNotEmpty.err(), tryClone())
        assertEquals("mine", target.readText())
        assertEquals(listOf(target), parent.listDirectoryEntries())
    }

    @Test
    fun `an empty remote is RemoteHasNoBranch`() = runBlocking {
        assertEquals(RemoteHasNoBranch.err(), tryClone())

        // A default branch that doesn't exist, and none at all.
        val commit = server.repository.commitFiles("another", file("example.com.gpg", "entry"))
        assertEquals(RemoteHasNoBranch.err(), tryClone())
        server.repository.commitFiles("another", file("example.com.gpg", "later"))
        server.repository.updateRef("HEAD", true).apply { setNewObjectId(commit) }.forceUpdate()
        assertEquals(RemoteHasNoBranch.err(), tryClone())

        assertEquals(emptyList(), parent.listDirectoryEntries())
    }

    /** Advertises [refs] with `HEAD` as a link to [head], which may be any name. */
    private fun UploadPack.advertise(refs: List<Ref>, head: String) {
        val target = refs.find { it.name == head } ?: unpeeled(head, refs.first().objectId)
        setAdvertisedRefs((refs + SymbolicRef(Constants.HEAD, target)).associateBy { it.name })
    }

    private fun unpeeled(name: String, id: ObjectId) = ObjectIdRef.Unpeeled(Ref.Storage.LOOSE, name, id)

    @Test
    fun `the server can't choose a file for the clone to write`() = runBlocking {
        val tip = server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        val refs = listOf("refs/heads/main", "refs/tags/v1", "refs/other/x").map { unpeeled(it, tip) }
        // Next to the temp directory that the clone is made in.
        val victim = parent.resolve("victim").apply { writeText("mine") }
        val missing = parent.resolve("missing")
        val heads = listOf(
            "refs/heads/../../../../victim", "refs/heads/../../../../missing", "refs/../../../victim", "../../victim",
            "$victim", "refs/heads/", "refs/heads/a.lock", "refs/tags/v1", "refs/other/x",
        )
        for (head in heads) {
            server.configureUpload = { advertise(refs, head) }

            assertEquals(RemoteHasNoBranch.err(), tryClone(), head)
            assertEquals("mine", victim.readText(), head)
            assertFalse(missing.exists(), head)
            assertEquals(listOf(victim), parent.listDirectoryEntries(), head)
        }
    }

    @Test
    fun `a server that changes its mind about the default branch can't choose a file either`() = runBlocking {
        val tip = server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        val refs = listOf(unpeeled("refs/heads/main", tip))
        val victim = parent.resolve("victim").apply { writeText("mine") }
        for ([i, second] in listOf("refs/heads/../../../../victim", "refs/tags/v1").withIndex()) {
            val target = parent.resolve("store$i")
            var advertised = 0
            server.configureUpload = { advertise(refs, if (advertised++ == 0) "refs/heads/main" else second) }

            tryClone(target = target).throwIfError().close()

            assertEquals(2, advertised)
            assertEquals("mine", victim.readText())
            Git.open(target.toFile()).use { assertEquals("refs/heads/main", it.repository.fullBranch) }
        }
    }

    @Test
    fun `a remote HEAD that is no link gives a branch at its commit`() = runBlocking {
        val tip = server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        val later = server.repository.commitFiles("later", file("example.com.gpg", "later"))
        val victim = parent.resolve("victim").apply { writeText("mine") }
        // The names that must not be used come first.
        val refs = listOf(
            "refs/heads/../../../../victim" to tip, "refs/heads/later" to later, "refs/heads/work" to tip,
            "refs/tags/v1" to tip,
        ).map { [name, id] -> unpeeled(name, id) }
        server.configureUpload = {
            setAdvertisedRefs((refs + unpeeled(Constants.HEAD, tip)).associateBy { it.name })
        }

        clone().close()

        assertEquals("refs/heads/work" to tip, inspect { repository.fullBranch to repository.resolve("HEAD") })
        assertEquals("mine", victim.readText())
    }

    @Test
    fun `the clone is accessible only to its owner`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))

        clone().close()

        assertEquals("rwx------", PosixFilePermissions.toString(target.getPosixFilePermissions()))
    }

    @Test
    fun `entries keep their bytes whatever gitattributes says`() = runBlocking {
        val armored = "-----BEGIN PGP MESSAGE-----\r\n\r\nabc\ndef\r\n-----END PGP MESSAGE-----\r\n"
        val rules = listOf("* text eol=lf", "* text eol=crlf", "* text=auto", "*.gpg eol=crlf", "*.gpg crlf ident")
        for ([index, rule] in rules.withIndex()) {
            val target = parent.resolve("store$index")
            server.repository.commitFiles(
                "main",
                file(".gitattributes", "$rule\n"),
                file("personal/.gitattributes", "$rule\n"),
                file("personal/example.com.gpg", armored),
            )

            tryClone(target = target).throwIfError().use { store ->
                assertEquals(armored, target.resolve("personal/example.com.gpg").readText(), rule)
                target.resolve("personal/example.org.gpg").writeText(armored)
                store.commit("Add an entry")
            }

            Git.open(target.toFile()).use { git ->
                assertEquals(armored, git.repository.blob("personal/example.com.gpg").decodeToString(), rule)
                assertEquals(armored, git.repository.blob("personal/example.org.gpg").decodeToString(), rule)
                assertTrue(git.status().call().isClean, rule)
            }
        }
    }

    @Test
    fun `only files that aren't as committed are uncommitted`() = runBlocking {
        server.repository.commitFiles("main", file("a/b.gpg", "one"), file("a.txt", ""))
        clone().use { store ->
            assertEquals(false.ok(), store.hasUncommittedFiles())

            val nested = target.resolve("new").createDirectory().resolve("entry.gpg")
            nested.writeText("new")
            assertEquals(true.ok(), store.hasUncommittedFiles())
            store.commit("Add it")
            assertEquals(false.ok(), store.hasUncommittedFiles())

            nested.writeText("changed")
            assertEquals(true.ok(), store.hasUncommittedFiles())
            nested.deleteExisting()
            assertEquals(false.ok(), store.hasUncommittedFiles())

            target.resolve(".git/info/exclude").appendText("ignored\n")
            target.resolve("ignored").writeText("mine")
            assertEquals(true.ok(), store.hasUncommittedFiles())
        }
    }

    @Test
    fun `commit records additions, edits and deletions with the identity`() = runBlocking {
        val base = server.repository.commitFiles(
            "main",
            *listOf("edited.gpg", "deleted.gpg", "kept.gpg", "name.gpg").map { file(it, "old") }.toTypedArray(),
        )
        clone().use { store ->
            target.resolve("personal").createDirectory().resolve("added.gpg").writeText("new")
            target.resolve("edited.gpg").writeText("new")
            target.resolve("deleted.gpg").deleteExisting()
            // An entry becomes a directory of the same name.
            target.resolve("name.gpg").deleteExisting()
            target.resolve("name.gpg").createDirectory().resolve("inside.gpg").writeText("new")

            store.commit("Rename a to b.")

            assertEquals(1.ok(), store.unpushedCommits())
        }

        inspect {
            val commit = commits().first()
            assertEquals("Rename a to b.", commit.fullMessage)
            assertEquals(listOf(base), commit.parents.map { it.id })
            for (person in listOf(commit.authorIdent, commit.committerIdent)) {
                assertEquals(identity, CommitIdentity(person.name, person.emailAddress))
                assertTrue(System.currentTimeMillis() - person.whenAsInstant.toEpochMilli() in 0..60_000, "$person")
            }
            assertEquals(
                mapOf(
                    "edited.gpg" to "new",
                    "kept.gpg" to "old",
                    "name.gpg/inside.gpg" to "new",
                    "personal/added.gpg" to "new",
                ),
                repository.files().mapValues { it.value.decodeToString() },
            )
        }
        assertClean()
    }

    @Test
    fun `commit without changes makes no commit`() = runBlocking {
        val tip = server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            store.commit("Nothing")
            target.resolve("example.com.gpg").writeText("entry") // the same content, with a new time
            store.commit("Nothing")

            assertEquals(0.ok(), store.unpushedCommits())
        }
        assertEquals(tip, inspect { repository.resolve("HEAD") })
    }

    @Test
    fun `a leftover temp file is never committed`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            for (directory in listOf(target, target.resolve("personal").createDirectory())) {
                directory.resolve(".example.com.tmp-${UUID.randomUUID()}").writeText("partial")
            }
            target.resolve("personal/example.org.gpg").writeText("entry")
            store.commit("Add an entry")
        }

        assertEquals(setOf("example.com.gpg", "personal/example.org.gpg"), inspect { repository.files().keys })
        assertClean()
    }

    @Test
    fun `what a crashed checkout leaves behind is never committed`() = runBlocking<Unit> {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        val added = setOf("personal/._example.org.gpg", "personal/._example1.gpg", "personal/._.tmp", "personal/x1.tmp")
        clone().use { store ->
            for (directory in listOf("", "personal/", "._example.net1.tmp/", ".passkmp/")) {
                val path = target.resolve(directory).createDirectories()
                // As JGit makes them.
                for (name in listOf("example.com.gpg", ".gpg-id", "a\nb.gpg", "x".repeat(50))) {
                    Files.createTempFile(path, "._$name", null).writeText("partial")
                }
            }
            for (path in added + "._example.net1.tmp/a.gpg") target.resolve(path).writeText("new")
            store.commit("Add entries")
        }

        val expected = added + "._example.net1.tmp/a.gpg" + "example.com.gpg"
        assertEquals(expected, inspect { repository.files().keys })
        assertClean()
    }

    @Test
    fun `entries are committed whatever the ignore rules say`() = runBlocking {
        val rules = listOf("*", "personal/", "*.gpg\n.*", "*\n!.*.tmp-*")
        for ([index, rule] in rules.withIndex()) {
            val target = parent.resolve("store$index")
            server.repository.commitFiles(
                "main",
                file(".gitignore", "$rule\n"),
                file("personal/edited.gpg", "old"),
                file("personal/deleted.gpg", "old"),
            )
            val added = listOf(
                "example.com.gpg", "personal/example.com.gpg", "personal/new/.gpg-id", ".gpg-id",
                ".gpg-identities/test.asc", ".passkmp/sites/example.json",
            )

            tryClone(target = target).throwIfError().use { store ->
                // As if another tool had written it.
                target.resolve(".git/info/exclude").appendText("*.gpg\n")
                for (path in added) target.resolve(path).apply { parent.createDirectories() }.writeText("new")
                target.resolve("personal/edited.gpg").writeText("new")
                target.resolve("personal/deleted.gpg").deleteExisting()
                for (directory in listOf("", "personal/", ".passkmp/")) {
                    target.resolve("$directory.example.com.tmp-${UUID.randomUUID()}").writeText("partial")
                }
                store.commit("Change entries")
                assertEquals(1.ok(), store.unpushedCommits(), rule)
            }

            Git.open(target.toFile()).use { git ->
                val expected = (added + "personal/edited.gpg").associateWith { "new" } + (".gitignore" to "$rule\n")
                assertEquals(expected, git.repository.files().mapValues { it.value.decodeToString() }, rule)
            }
        }
    }

    @Test
    fun `other files follow the ignore rules`() = runBlocking {
        server.repository.commitFiles(
            "main", file(".gitignore", "build/\n*.log\n"), file("personal/.gitignore", "notes\n"),
        )
        clone().use { store ->
            val files = listOf(
                "build/a/output", "build/a/example.com.gpg", "trace.log", "personal/notes", "personal/other", "readme",
            )
            for (path in files) target.resolve(path).apply { parent.createDirectories() }.writeText("new")
            store.commit("Add files")
        }

        val expected = setOf(".gitignore", "personal/.gitignore", "build/a/example.com.gpg", "personal/other", "readme")
        assertEquals(expected, inspect { repository.files().keys })
    }

    @Test
    fun `symbolic links from the remote become plain files`() = runBlocking {
        val outside = directory.resolve("outside").createDirectory()
        outside.resolve("secret").writeText("untouched")
        val links = listOf(
            RemoteFile("personal/example.com.gpg", "$outside/secret".encodeToByteArray(), FileMode.SYMLINK),
            RemoteFile("work", "$outside".encodeToByteArray(), FileMode.SYMLINK),
        )
        server.repository.commitFiles("main", *links.toTypedArray())

        clone().use { store ->
            for (link in links) {
                val path = target.resolve(link.path)
                assertTrue(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), link.path)
                assertContentEquals(link.content, path.readBytes(), link.path)
            }
            assertClean()
            target.resolve("example.org.gpg").writeText("entry")
            store.commit("Add an entry")
        }

        inspect {
            for (link in links) {
                TreeWalk.forPath(repository, link.path, repository.resolve("HEAD^{tree}")).use {
                    assertEquals(FileMode.SYMLINK, it.getFileMode(0), link.path)
                }
                assertContentEquals(link.content, repository.blob(link.path), link.path)
            }
        }
        assertClean()
        assertEquals("untouched", outside.resolve("secret").readText())
        assertEquals(1, outside.listDirectoryEntries().size)
    }

    /** The modes of what is in the last commit, by path. */
    private fun Git.modes(): Map<String, FileMode> =
        files(repository, repository.resolve("HEAD^{tree}")).associate { it.path to it.mode }

    @Test
    fun `an entry saved over a symbolic link is committed as a file`() = runBlocking {
        val links = listOf("changed.gpg", "kept.gpg", "touched.gpg")
            .map { RemoteFile(it, "elsewhere".encodeToByteArray(), FileMode.SYMLINK) }
        server.repository.commitFiles("main", *links.toTypedArray())

        clone().use { store ->
            target.resolve("changed.gpg").writeText("entry")
            target.resolve("touched.gpg").writeText("elsewhere") // the same content, with a new time
            store.commit("Edit an entry")
            assertEquals(1.ok(), store.unpushedCommits())
            store.commit("Nothing")
            assertEquals(1.ok(), store.unpushedCommits())
        }

        val expected = mapOf(
            "changed.gpg" to FileMode.REGULAR_FILE, "kept.gpg" to FileMode.SYMLINK, "touched.gpg" to FileMode.SYMLINK,
        )
        assertEquals(expected, inspect { modes() })
        assertEquals("entry", inspect { repository.blob("changed.gpg").decodeToString() })
        assertClean()
    }

    @Test
    fun `entries in a directory with a git repository of its own are committed`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            Git.init().setDirectory(target.resolve("team").toFile()).call().close()
            target.resolve("empty/.git").createDirectories()
            target.resolve("worktree").createDirectory().resolve(".git").writeText("gitdir: elsewhere\n")
            val added = listOf("team/a.gpg", "team/deep/b.gpg", "empty/c.gpg", "worktree/d.gpg")
            for (path in added) target.resolve(path).apply { parent.createDirectories() }.writeText("entry")

            store.commit("Add entries")

            val expected = (added + "example.com.gpg").associateWith { FileMode.REGULAR_FILE }
            assertEquals(expected, inspect { modes() })
            store.commit("Nothing")
            assertEquals(1.ok(), store.unpushedCommits())
            target.resolve("team/a.gpg").deleteExisting()
            store.commit("Remove an entry")
            assertEquals(expected - "team/a.gpg", inspect { modes() })
        }
    }

    @Test
    fun `a submodule from the remote stays as it is`() = runBlocking {
        val submodule = RemoteFile("sub", "any".encodeToByteArray(), FileMode.GITLINK)
        server.repository.commitFiles("main", file("example.com.gpg", "entry"), submodule)
        fun link() = inspect { files(repository, repository.resolve("HEAD^{tree}")).single { it.path == "sub" } }

        clone().use { store ->
            val original = link()
            assertEquals(FileMode.GITLINK, original.mode)
            store.commit("Nothing")
            assertEquals(0.ok(), store.unpushedCommits())

            target.resolve("a.gpg").writeText("new")
            store.commit("Add an entry")
            assertEquals(original, link())

            // As when another git program has checked it out.
            Git.init().setDirectory(target.resolve("sub").toFile()).call().close()
            store.commit("Nothing")
            assertEquals(1.ok(), store.unpushedCommits())
            target.resolve("b.gpg").writeText("new")
            store.commit("Add an entry")
            assertEquals(original, link())
        }
    }

    @Test
    fun `hooks in the clone are not run`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        val marker = directory.resolve("hook-was-run")
        clone().use { store ->
            val hooks = target.resolve(".git/hooks").createDirectories()
            for (hook in listOf("pre-commit", "prepare-commit-msg", "commit-msg", "post-commit")) {
                hooks.resolve(hook).apply {
                    writeText("#!/bin/sh\necho $hook >> '$marker'\n")
                    setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
                }
            }
            target.resolve("example.com.gpg").writeText("edited")

            store.commit("Edit an entry")

            assertEquals(1.ok(), store.unpushedCommits())
        }
        assertFalse(marker.exists())
    }

    @Test
    fun `filters named by the remote are not run`() = runBlocking {
        server.repository.commitFiles("main", file(".gitattributes", "* filter=evil\n"), file(".gpg-id", "test\n"))
        val marker = directory.resolve("filter-was-run")
        clone().close()
        inspect {
            for (command in listOf("clean", "smudge", "process")) {
                repository.config.setString("filter", "evil", command, "tee '$marker'")
            }
            repository.config.save()
        }

        open().throwIfError().use { store ->
            target.resolve(".gpg-id").writeText("edited\n")
            target.resolve("example.com.gpg").writeText("entry")
            store.commit("Add an entry")
            assertEquals(1.ok(), store.unpushedCommits())
        }
        assertFalse(marker.exists())
    }

    @Test
    fun `exclusive serializes callers`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            val inside = AtomicInteger()
            val calls = List(8) { index ->
                async(Dispatchers.Default) {
                    store.exclusive {
                        assertEquals(1, inside.incrementAndGet())
                        target.resolve("entry$index.gpg").writeText("entry")
                        Thread.sleep(5)
                        val result = commit("Add entry $index")
                        inside.decrementAndGet()
                        result
                    }.throwIfError()
                }
            }
            calls.awaitAll()

            assertEquals(8.ok(), store.unpushedCommits())
        }
        assertClean()
    }

    @Test
    fun `exclusive runs its block on Dispatchers IO`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            val caller = Thread.currentThread()
            val thread = store.exclusive { Thread.currentThread() }

            assertNotEquals(caller, thread)
            assertTrue(thread.name.startsWith("DefaultDispatcher-worker"), thread.name)
        }
    }

    @Test
    fun `cancelling lets a change and its commit finish, and releases the lock`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            val started = CompletableDeferred<Unit>()
            val cancelled = CountDownLatch(1)
            val call = async(Dispatchers.Default) {
                store.exclusive {
                    target.resolve("example.com.gpg").writeText("edited")
                    started.complete(Unit)
                    cancelled.await()
                    commit("Edit an entry")
                }
            }
            started.await()
            val waiting = async(Dispatchers.Default) { store.exclusive { error("cancelled before its turn") } }
            waiting.cancelAndJoin()
            call.cancel()
            cancelled.countDown()
            call.join()

            assertTrue(call.isCancelled)
            assertEquals(1.ok(), store.unpushedCommits())
            assertClean()
            withTimeout(5.seconds) { store.commit("Nothing") }
        }
    }

    @Test
    fun `a block that throws releases the lock`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            assertFailsWith<IllegalStateException> { store.exclusive { error("bug") } }

            withTimeout(5.seconds) { store.commit("Nothing") }
        }
    }

    @Test
    fun `a commit that can't be made is GitIoFailure, and the next one has the change`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            target.resolve("example.com.gpg").writeText("edited")
            for (lock in listOf("index.lock", "refs/heads/main.lock")) {
                val file = target.resolve(".git/$lock").createFile()
                val result = store.exclusive { commit("Edit an entry") }
                assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(result, lock).error)
                assertEquals(0.ok(), store.unpushedCommits())
                file.deleteExisting()
            }

            store.commit("Edit an entry")
            assertEquals(1.ok(), store.unpushedCommits())
        }
        assertClean()
    }

    /**
     * Runs [block] while [path] has only these POSIX [permissions]. Skips the test where they don't keep us out, as
     * for root.
     */
    private fun withPermissions(path: Path, permissions: String, block: () -> Unit) {
        assumeTrue("posix" in path.fileSystem.supportedFileAttributeViews())
        val original = path.getPosixFilePermissions()
        path.setPosixFilePermissions(PosixFilePermissions.fromString(permissions))
        try {
            assumeFalse(Files.isReadable(path) && Files.isExecutable(path))
            block()
        } finally {
            path.setPosixFilePermissions(original)
        }
    }

    @Test
    fun `a directory that can't be read fails the commit, and nothing is staged`() = runBlocking {
        val tip = server.repository.commitFiles(
            "main", file("a.gpg", "a"), file("personal/b.gpg", "b"), file("personal/deep/c.gpg", "c"),
        )
        clone().use { store ->
            target.resolve("a.gpg").writeText("edited")
            val index = target.resolve(".git/index").readBytes()
            val cases = listOf(
                "" to "-wx------", // .git can still be reached by its name
                "personal" to "---------",
                "personal" to "r--------", // names, but nothing about the files
                "personal/deep" to "---------",
            )
            for ([directory, permissions] in cases) {
                withPermissions(target.resolve(directory), permissions) {
                    val result = runBlocking { store.exclusive { commit("Edit an entry") } }

                    val what = "'$directory' $permissions"
                    assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(result, what).error, what)
                    assertEquals(tip, inspect { repository.resolve("HEAD") }, what)
                    assertContentEquals(index, target.resolve(".git/index").readBytes(), what)
                }
            }

            store.commit("Edit an entry")
            assertEquals(1.ok(), store.unpushedCommits())
        }
        val expected = mapOf("a.gpg" to "edited", "personal/b.gpg" to "b", "personal/deep/c.gpg" to "c")
        assertEquals(expected, inspect { repository.files().mapValues { it.value.decodeToString() } })
    }

    @Test
    fun `a git directory that can't be read is GitIoFailure`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().close()

        withPermissions(target.resolve(".git/refs/remotes"), "---------") {
            assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(open()).error)
        }
        open().throwIfError().close()
    }

    @Test
    fun `open rebuilds a damaged index, and the next commit has what changed`() = runBlocking {
        val link = RemoteFile("link.gpg", "elsewhere".encodeToByteArray(), FileMode.SYMLINK)
        server.repository.commitFiles("main", file("a.gpg", "a"), file("b.gpg", "b"), file("kept.gpg", "kept"), link)
        clone().close()
        val indexFile = target.resolve(".git/index")
        val valid = indexFile.readBytes()
        val random = Random(1)
        val damages = mapOf<String, () -> Unit>(
            "empty" to { indexFile.writeBytes(ByteArray(0)) },
            "garbage" to { indexFile.writeBytes(random.nextBytes(500)) },
            "zeros" to { indexFile.writeBytes(ByteArray(valid.size)) },
            "cut short" to { indexFile.writeBytes(valid.copyOf(valid.size / 2)) },
            // JGit would make room for as many entries as the header says.
            "garbage after the header" to {
                indexFile.writeBytes(valid.copyOf(8) + byteArrayOf(0x7F, -1, -1, -1) + random.nextBytes(500))
            },
            "one flipped bit" to {
                indexFile.writeBytes(valid.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() })
            },
            "missing" to { indexFile.deleteExisting() },
        )
        for ([what, damage] in damages) {
            val tip = inspect { repository.resolve("HEAD") }
            target.resolve("a.gpg").writeText("edited, $what")
            target.resolve("new $what.gpg").writeText("new")
            damage()

            open().throwIfError().use { store ->
                assertEquals(tip, inspect { repository.resolve("HEAD") }, what)
                assertEquals("edited, $what", target.resolve("a.gpg").readText())
                val status = inspect { status().call() }
                assertEquals(setOf("a.gpg"), status.modified, what)
                assertEquals(setOf("new $what.gpg"), status.untracked, what)
                assertEquals(emptySet(), status.added + status.changed + status.removed + status.missing, what)

                store.commit("Edit an entry")
            }

            assertClean()
            inspect {
                assertEquals("edited, $what", repository.blob("a.gpg").decodeToString())
                assertEquals("new", repository.blob("new $what.gpg").decodeToString())
                TreeWalk.forPath(repository, link.path, repository.resolve("HEAD^{tree}")).use {
                    assertEquals(FileMode.SYMLINK, it.getFileMode(0), what)
                }
            }
        }
        assertEquals(damages.size, inspect { commits().size } - 1)
    }

    @Test
    fun `open keeps an index that is only out of date`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().close()
        target.resolve("example.com.gpg").writeText("edited")
        target.resolve("staged.gpg").writeText("new")
        inspect { add().addFilepattern("staged.gpg").call() }
        val index = target.resolve(".git/index").readBytes()

        open().throwIfError().close()

        assertContentEquals(index, target.resolve(".git/index").readBytes())
    }

    @Test
    fun `open continues with an existing clone`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            target.resolve("example.com.gpg").writeText("edited")
            store.commit("Edit an entry")
        }

        open().throwIfError().use { store ->
            assertEquals(target, store.directory)
            assertEquals(1.ok(), store.unpushedCommits())
            target.resolve("example.com.gpg").deleteExisting()
            store.commit("Remove example.com from store.")
            assertEquals(2.ok(), store.unpushedCommits())
        }
        assertClean()
    }

    @Test
    fun `open writes missing settings and keeps the rest`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().close()
        val config = target.resolve(".git/config")
        val attributes = target.resolve(".git/info/attributes")
        val exclude = target.resolve(".git/info/exclude")
        val files = listOf(config, attributes, exclude)
        val written = files.map { it.readText() }
        assertSyncsToDisk()
        assertEquals("false", inspect { repository.config.getString("fetch", null, "autogc") })

        open().throwIfError().close()
        assertEquals(written, files.map { it.readText() }, "nothing was missing")

        inspect {
            for (name in listOf("autocrlf", "filemode", "symlinks")) {
                repository.config.setBoolean("core", null, name, true)
            }
            for (name in listOf("fsyncObjectFiles", "fsyncRefFiles")) repository.config.unset("core", null, name)
            repository.config.unset("fetch", null, "autogc")
            repository.config.unset("gc", null, "autoDetach")
            repository.config.unset("commit", null, "gpgsign")
            repository.config.setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*")
            repository.config.setString("test", null, "key", "kept")
            repository.config.save()
        }
        attributes.writeText("*.gpg text")
        exclude.deleteExisting()
        open().throwIfError().close()

        assertSyncsToDisk()
        inspect {
            for (name in listOf("autocrlf", "filemode", "symlinks")) {
                assertEquals("false", repository.config.getString("core", null, name), name)
            }
            assertEquals("false", repository.config.getString("commit", null, "gpgsign"))
            assertEquals("false", repository.config.getString("fetch", null, "autogc"))
            assertEquals("false", repository.config.getString("gc", null, "autoDetach"))
            assertEquals("kept", repository.config.getString("test", null, "key"))
            assertEquals(
                listOf("refs/heads/main:refs/remotes/origin/main"),
                repository.config.getStringList("remote", "origin", "fetch").toList(),
            )
        }
        assertEquals("*.gpg text\n" + written[1], attributes.readText())
        assertTrue(exclude.readText().lines().containsAll(listOf(".*.tmp-*", "._*[0-9].tmp")))
    }

    /** Whether the data survives a power loss can't be tested, only that JGit is told to sync it. */
    private fun assertSyncsToDisk() = inspect {
        for (name in listOf("fsyncObjectFiles", "fsyncRefFiles")) {
            assertEquals("true", repository.config.getString("core", null, name), name)
        }
    }

    @Test
    fun `open removes the locks of a crashed commit`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().close()
        val locks = listOf(
            "index.lock", "HEAD.lock", "config.lock", "packed-refs.lock", "gc.pid", "refs/heads/main.lock",
            "refs/remotes/origin/main.lock",
        ).map { target.resolve(".git/$it").createFile() }

        open().throwIfError().use { store ->
            assertEquals(emptyList(), locks.filter { it.exists() })
            target.resolve("example.com.gpg").writeText("edited")
            store.commit("Edit an entry")
        }
        assertClean()
    }

    @Test
    fun `open refuses what isn't a clone`() = runBlocking {
        assertNotAClone("a missing directory")
        target.createDirectory()
        assertNotAClone("an empty directory")
        target.resolve(".git").createDirectory()
        assertNotAClone("an empty git directory")
        target.resolve(".git").deleteExisting()
        Git.init().setBare(true).setDirectory(target.toFile()).call().close()
        assertNotAClone("a bare repository")
        target.toFile().deleteRecursively()

        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().close()
        val config = target.resolve(".git/config").readText()
        val lock = target.resolve(".git/index.lock").createFile()
        inspect {
            val head = repository.resolve("HEAD")
            repository.updateRef("HEAD", true).apply { setNewObjectId(head) }.forceUpdate()
        }
        assertNotAClone("a detached HEAD")
        inspect { repository.updateRef("HEAD").link("refs/heads/unborn") }
        assertNotAClone("a branch without commits")
        inspect { repository.updateRef("HEAD").link("refs/heads/main") }
        target.resolve(".git/config").writeText(config.replace("[core]", "[core]\n\tbare = true"))
        assertNotAClone("a repository that says it is bare")
        val withoutOrigin = config.replace("[remote \"origin\"]", "[remote \"other\"]")
        target.resolve(".git/config").writeText(withoutOrigin)
        assertNotAClone("no origin")

        assertEquals(withoutOrigin, target.resolve(".git/config").readText())
        assertTrue(lock.exists(), "what is refused is left alone")
    }

    private fun assertNotAClone(what: String) {
        assertIs<NotAClone>(assertIs<Outcome.Err<*>>(open(), what).error, what)
    }

    @Test
    fun `open refuses an origin that isn't SSH`() = runBlocking<Unit> {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().close()
        inspect {
            repository.config.setString("remote", "origin", "url", "https://example.com/store.git")
            repository.config.save()
        }

        assertIs<UnsupportedRemote>(assertIs<Outcome.Err<*>>(open()).error)
    }

    @Test
    fun `without anything to log in with, a sync is that error and the commit stays local`() = runBlocking {
        server.repository.commitFiles("main", file("example.com.gpg", "entry"))
        clone().use { store ->
            target.resolve("example.com.gpg").writeText("edited")
            val error = GitIoFailure("log in", "no key")
            signers = error.err()

            assertEquals(error.err(), store.sync())
            assertEquals(1.ok(), store.unpushedCommits())
        }
    }

    /** The clone after its [remote commits][GitTestServer] came in packs of their own, of which few are too many. */
    private suspend fun cloneWithPacks(): GitStoreRepository {
        server.repository.commitFiles("main", file("0.gpg", "0"))
        clone().close()
        inspect {
            repository.config.setInt("gc", null, "autoPackLimit", 1)
            repository.config.save()
        }
        val store = open().throwIfError()
        for (count in 1..3) {
            val files = (0..count).map { file("$it.gpg", "$it") }
            server.repository.commitFiles("main", *files.toTypedArray())
            assertEquals(Synced(pulled = 1, pushed = 0).ok(), store.sync())
        }
        assertEquals(4, packs().size)
        return store
    }

    private fun packs(): List<String> =
        target.resolve(".git/objects/pack").listDirectoryEntries("*.pack").map { it.name }.sorted()

    /** Makes everything in the object database older than any of the ages at which git deletes something. */
    private fun ageObjects() {
        val longAgo = FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(60)))
        val files = Files.walk(target.resolve(".git/objects")).use { it.toList() }
        for (file in files) if (Files.isRegularFile(file)) Files.setLastModifiedTime(file, longAgo)
    }

    @Test
    fun `after many syncs the packs become one, and every commit is still there`() = runBlocking {
        cloneWithPacks().use { store ->
            target.resolve("mine.gpg").writeText("mine")
            store.commit("Not pushed")
            val commits = inspect { commits().map { it.name } }
            ageObjects()

            assertEquals(Unit.ok(), store.tidy())

            assertEquals(1, packs().size)
            assertEquals(5, commits.size)
            assertEquals(commits, inspect { commits().map { it.name } })
            assertEquals("mine", inspect { repository.blob("mine.gpg").decodeToString() })
            assertClean()
            assertEquals(Synced(pulled = 0, pushed = 1).ok(), store.sync())
        }
    }

    @Test
    fun `tidying when little has piled up does nothing`() = runBlocking {
        server.repository.commitFiles("main", file("0.gpg", "0"))
        clone().use { store ->
            server.repository.commitFiles("main", file("1.gpg", "1"))
            assertEquals(Synced(pulled = 1, pushed = 0).ok(), store.sync())
            ageObjects()
            val before = packs()

            assertEquals(Unit.ok(), store.tidy())

            assertEquals(2, before.size)
            assertEquals(before, packs())
        }
    }

    @Test
    fun `an interrupted integration survives it`() = runBlocking {
        cloneWithPacks().use { store ->
            // As if the last three commits had been fetched, and nothing but the interrupted integration knew them.
            val [tip, first, garbage] = inspect {
                val [tip, _, _, first] = commits()
                for (ref in listOf("HEAD", "refs/remotes/origin/main")) {
                    val _ = repository.updateRef(ref).apply {
                        setNewObjectId(first)
                        isForceUpdate = true
                    }.update()
                }
                replaceIndex(repository, first.tree)
                InterruptedIntegration(repository, caseInsensitive = false).begin(tip)
                val garbage = repository.newObjectInserter().use { inserter ->
                    inserter.insert(Constants.OBJ_BLOB, "garbage".encodeToByteArray()).also { inserter.flush() }
                }
                Triple(tip.id, first.id, garbage)
            }
            for (count in 1..3) target.resolve("$count.gpg").deleteExisting()
            target.resolve(".git/logs").toFile().deleteRecursively()
            ageObjects()

            // Something that keeps it from being finished first.
            withPermissions(target, "--x------") { assertEquals(Unit.ok(), runBlocking { store.tidy() }) }

            inspect {
                assertEquals(first, repository.resolve("HEAD"))
                assertEquals(tip, repository.exactRef("refs/passkmp/integrating")?.objectId)
                assertFalse(repository.objectDatabase.has(garbage), "nothing was deleted")
            }
            store.commit("Nothing new")
            assertEquals("3", target.resolve("3.gpg").readText())
            assertEquals(tip, inspect { repository.resolve("HEAD") })
            assertClean()
        }
    }

    @Test
    fun `while a sync runs, tidying leaves everything and doesn't wait`() = runBlocking {
        cloneWithPacks().use { store ->
            ageObjects()
            val before = packs()
            val during = AtomicReference<Pair<Outcome<Unit, GitIoFailure>, List<String>>>()
            server.beforeCommand = {
                during.set(runBlocking { withTimeout(5.seconds) { store.tidy() } } to packs())
            }

            assertEquals(Synced(pulled = 0, pushed = 0).ok(), store.sync())

            assertEquals(Unit.ok() to before, during.get())
            assertEquals(Unit.ok(), store.tidy())
            assertEquals(1, packs().size)
        }
    }

    private companion object {
        val softwareSigner: SshSigner by lazy {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val public = pair.public as RSAPublicKey
            object : SshSigner {
                override val publicKey = SshPublicKey.rsa(public.modulus, public.publicExponent)

                override suspend fun sign(
                    data: ByteArray,
                    algorithm: SshSignatureAlgorithm,
                ): Outcome<ByteArray, CardFailure> {
                    val name = when (algorithm) {
                        SshSignatureAlgorithm.RSA_SHA2_512 -> "SHA512withRSA"
                        SshSignatureAlgorithm.RSA_SHA2_256 -> "SHA256withRSA"
                    }
                    return Signature.getInstance(name).run {
                        initSign(pair.private)
                        update(data)
                        sign()
                    }.ok()
                }
            }
        }
    }
}

/** The content of [path] in the last commit. */
internal fun Repository.blob(path: String): ByteArray = open(checkNotNull(resolve("HEAD:$path")) { path }).bytes

/** The files of the last commit. */
internal fun Repository.files(): Map<String, ByteArray> = buildMap {
    TreeWalk(this@files).use { walk ->
        walk.addTree(resolve("HEAD^{tree}"))
        walk.isRecursive = true
        while (walk.next()) put(walk.pathString, open(walk.getObjectId(0)).bytes)
    }
}
