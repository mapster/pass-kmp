package no.rosbach.pass.git

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CloneError
import no.rosbach.pass.core.errors.CloneTargetNotEmpty
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.RemoteHasNoBranch
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.StoreHistory
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.git.transport.printable
import no.rosbach.pass.git.transport.withSshConnection
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.errors.GitAPIException
import org.eclipse.jgit.api.errors.JGitInternalException
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheCheckout
import org.eclipse.jgit.dircache.InvalidPathException
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.RepositoryCache
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.util.FS
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.name

/**
 * The app's own clone of a store, in [directory]. The app is the only one to change it, through at most one instance at
 * a time. Close it when nothing uses it any more.
 *
 * What the remote has committed is untrusted: symbolic links become plain files, and neither hooks nor filters run.
 */
class GitStoreRepository private constructor(
    val directory: Path,
    private val repository: Repository,
    private val branch: String,
    private val identity: CommitIdentity,
    @Suppress("unused") private val access: GitAccess, // for syncing
) : StoreHistory, AutoCloseable {
    private val mutex = Mutex()

    private val scope = object : StoreHistory.Scope {
        override fun commit(message: String): Outcome<Unit, GitIoFailure> = commitAll(message)
    }

    // A block that has started isn't interrupted, and withContext waits for it, so the lock is held until it has ended.
    override suspend fun <T> exclusive(block: StoreHistory.Scope.() -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { scope.block() } }

    /** Commits that aren't known to be on the remote. */
    fun unpushedCommits(): Outcome<Int, GitIoFailure> = git("unpushed commits") {
        RevWalk(repository).use { walk ->
            repository.resolve(Constants.HEAD)?.let { walk.markStart(walk.parseCommit(it)) }
            repository.resolve(trackingRef(branch))?.let { walk.markUninteresting(walk.parseCommit(it)) }
            walk.count()
        }
    }

    override fun close() = repository.close()

    /**
     * Stages everything and commits it, unless that gives the tree of the last commit. This makes the commit from its
     * parts, because JGit's `CommitCommand` always runs the `post-commit` hook.
     *
     * When this returns, the commit is on disk. JGit syncs the objects and the ref, as [writeSettings] tells it to.
     */
    private fun commitAll(message: String): Outcome<Unit, GitIoFailure> {
        val result = git("commit") {
            val index = Git(repository).add().setAll(true).setWorkingTreeIterator(StoreTreeIterator(repository)).call()
            force(repository.indexFile.toPath())
            val head = repository.resolve(Constants.HEAD)
            repository.newObjectInserter().use { inserter ->
                val tree = index.writeTree(inserter)
                if (tree == repository.resolve("${Constants.HEAD}^{tree}")) return Unit.ok()
                val person = PersonIdent(identity.name, identity.email)
                val commit = insertCommit(inserter, tree, listOf(head), message, author = person, committer = person)
                inserter.flush()
                moveBranch(repository, from = head, to = commit, reason = "commit")
            }
        }.ifError { return it.err() }
        return if (result == RefUpdate.Result.FAST_FORWARD) Unit.ok()
        else GitIoFailure("commit", "the branch could not be updated: $result").err()
    }

    companion object {
        /**
         * Clones the default branch of [remote] into [directory], which must be missing or empty. Missing parents are
         * created. It becomes accessible only to its owner.
         *
         * The clone is made in a directory next to it, and moved into place when complete. When this fails or is
         * cancelled, [directory] is as it was.
         */
        suspend fun clone(
            remote: RemoteUrl,
            directory: Path,
            identity: CommitIdentity,
            access: GitAccess,
        ): Outcome<GitStoreRepository, CloneError> {
            GitEnvironment.install()
            val url = remote.toUrl()
            val target = directory.toAbsolutePath()
            val temp = target.resolveSibling(".${target.name}.tmp-${UUID.randomUUID()}")
            try {
                withContext(Dispatchers.IO) { prepare(target, temp) }.ifError { return it.err() }
                val hasBranch = withSshConnection(remote, access) { connection ->
                    // JGit's clone doesn't tell this from other refusals by the remote.
                    val refs = Git.lsRemoteRepository().setRemote(url).setTransportConfigCallback(connection)
                    val hasHead = Constants.HEAD in refs.callAsMap()
                    if (hasHead) {
                        Git.cloneRepository().setURI(url).setRemote(ORIGIN).setDirectory(temp.toFile())
                            .setNoCheckout(true).setNoTags().setTransportConfigCallback(connection).call().close()
                    }
                    hasHead
                }.ifError { return it.err() }
                if (!hasBranch) return RemoteHasNoBranch.err()

                // Not cancellable, or a clone could be left in place without anyone having been given it.
                return withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { complete(temp, url, directory, identity, access) }
                }
            } finally {
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { deleteQuietly(temp) }
                }
            }
        }

        /**
         * Opens the clone in [directory]. Settings that are missing are written again, locks left by a crash are
         * removed, and a damaged index is replaced. The files of the store are left as they are. What isn't a clone
         * made by [clone] is an error, and left alone.
         */
        fun open(
            directory: Path,
            identity: CommitIdentity,
            access: GitAccess,
        ): Outcome<GitStoreRepository, OpenError> {
            GitEnvironment.install()
            if (!isRepository(directory)) return NotAClone("There is no repository.").err()
            val repository = git("open") { build(directory) }.ifError { return it.err() }
            var opened = false
            try {
                val branch = git("open") { branchOf(repository) }.ifError { return it.err() }
                    .ifError { return it.err() }
                val url = repository.config.getString(REMOTE_SECTION, ORIGIN, "url")
                    ?: return NotAClone("There is no remote called origin.").err()
                val _ = RemoteUrl.parse(url).ifError { return it.err() }

                git("open") {
                    removeLocks(directory)
                    writeSettings(repository, branch)
                    if (!isIndexReadable(repository)) rebuildIndex(repository)
                }.ifError { return it.err() }
                opened = true
                return GitStoreRepository(directory, repository, branch, identity, access).ok()
            } finally {
                if (!opened) repository.close()
            }
        }

        /** Checks that [target] can be cloned to, and creates [temp]. */
        private fun prepare(target: Path, temp: Path): Outcome<Unit, CloneError> = git("clone") {
            if (!isFree(target)) return CloneTargetNotEmpty.err()
            val parent = temp.parent
            if (!Files.isDirectory(parent)) Files.createDirectories(parent, *ownerOnly(parent))
            Files.createDirectory(temp, *ownerOnly(parent))
        }

        /** Checks out what was fetched into [temp], and moves it to [directory]. */
        private fun complete(
            temp: Path,
            url: String,
            directory: Path,
            identity: CommitIdentity,
            access: GitAccess,
        ): Outcome<GitStoreRepository, CloneError> {
            val branch = git("clone") {
                build(temp).use { repository ->
                    // Detached when no branch is at the remote's HEAD.
                    val branch = branchOf(repository).ifError { return RemoteHasNoBranch.err() }
                    repository.config.setString(REMOTE_SECTION, ORIGIN, "url", url)
                    repository.config.save()
                    writeSettings(repository, branch)
                    val tree = repository.resolve("${Constants.HEAD}^{tree}")
                    val names = unrepresentableNames(repository, tree, repository.isWorkTreeCaseInsensitive)
                    if (names.isNotEmpty()) return UnrepresentableNames(names).err()
                    // Only now, since the settings decide what the files become.
                    checkOut(repository)
                    forceGitFiles(repository.directory.toPath())
                    branch
                }
            }.ifError { return it.err() }

            return git("clone") {
                // Again, since the user may have taken a while to enter the PIN.
                if (!isFree(directory)) return CloneTargetNotEmpty.err()
                try {
                    Files.deleteIfExists(directory)
                    Files.move(temp, directory, StandardCopyOption.ATOMIC_MOVE)
                    forceDirectory(temp.parent)
                } catch (_: DirectoryNotEmptyException) {
                    return CloneTargetNotEmpty.err()
                } catch (_: FileAlreadyExistsException) {
                    return CloneTargetNotEmpty.err()
                }
                GitStoreRepository(directory, build(directory), branch, identity, access)
            }
        }

        private fun checkOut(repository: Repository) {
            val tree = repository.resolve("${Constants.HEAD}^{tree}")
            val checkout = DirCacheCheckout(repository, null, repository.lockDirCache(), tree)
            checkout.setFailOnConflict(true)
            if (!checkout.checkout()) throw IOException("Not everything could be checked out")
        }

        /** Adds a commit to [inserter], which the caller flushes. JGit's own commands would run hooks. */
        internal fun insertCommit(
            inserter: ObjectInserter,
            tree: ObjectId,
            parents: List<ObjectId>,
            message: String,
            author: PersonIdent,
            committer: PersonIdent,
        ): ObjectId = inserter.insert(
            CommitBuilder().apply {
                setTreeId(tree)
                setParentIds(parents)
                this.author = author
                this.committer = committer
                this.message = message
            },
        )

        /**
         * Moves the branch that is checked out, if it still is at [from], and makes that durable. The caller checks
         * the result, as JGit doesn't throw when it refuses. With [force], [to] needn't build on [from].
         */
        internal fun moveBranch(
            repository: Repository,
            from: ObjectId,
            to: ObjectId,
            reason: String,
            force: Boolean = false,
        ): RefUpdate.Result {
            val gitDirectory = repository.directory.toPath()
            // Also makes the renames in it durable, before a ref needs what they put in place.
            forceDirectory(gitDirectory)
            val result = repository.updateRef(Constants.HEAD).apply {
                setExpectedOldObjectId(from)
                setNewObjectId(to)
                isForceUpdate = force
                setRefLogMessage(reason, false)
            }.update()
            forceDirectory(gitDirectory.resolve(checkNotNull(repository.fullBranch)).parent)
            return result
        }

        /** Whether [target] is missing or an empty directory. A link is neither, wherever it leads. */
        private fun isFree(target: Path): Boolean = when {
            Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) ->
                Files.newDirectoryStream(target).use { !it.iterator().hasNext() }
            else -> Files.notExists(target, LinkOption.NOFOLLOW_LINKS)
        }

        private fun isRepository(directory: Path): Boolean {
            val gitDirectory = directory.resolve(Constants.DOT_GIT)
            return Files.isDirectory(gitDirectory, LinkOption.NOFOLLOW_LINKS) &&
                RepositoryCache.FileKey.isGitRepository(gitDirectory.toFile(), FS.DETECTED)
        }

        private fun build(directory: Path): Repository =
            FileRepositoryBuilder().setGitDir(directory.resolve(Constants.DOT_GIT).toFile()).setMustExist(true).build()

        /** The short name of the branch that is checked out. */
        private fun branchOf(repository: Repository): Outcome<String, NotAClone> {
            if (repository.isBare) return NotAClone("The repository has no working tree.").err()
            val name = repository.fullBranch
            if (name == null || !name.startsWith(Constants.R_HEADS)) return NotAClone("No branch is checked out.").err()
            if (repository.resolve(Constants.HEAD) == null) return NotAClone("The branch has no commits.").err()
            return name.removePrefix(Constants.R_HEADS).ok()
        }

        /**
         * Makes git keep files as they are, start no other program and sync what it writes to disk. Writes only what is
         * missing.
         */
        private fun writeSettings(repository: Repository, branch: String) {
            val config = repository.config
            var changed = false
            for ([key, value] in SETTINGS) {
                val [section, name] = key
                if (config.getString(section, null, name) == "$value") continue
                config.setBoolean(section, null, name, value)
                changed = true
            }
            // Without a leading `+`, so that a rewritten remote can't replace the tracking branch.
            val refSpec = "${Constants.R_HEADS}$branch:${trackingRef(branch)}"
            if (config.getStringList(REMOTE_SECTION, ORIGIN, "fetch").toList() != listOf(refSpec)) {
                config.setString(REMOTE_SECTION, ORIGIN, "fetch", refSpec)
                changed = true
            }
            if (changed) {
                config.save()
                force(repository.directory.toPath().resolve(Constants.CONFIG))
            }

            val info = Files.createDirectories(repository.directory.toPath().resolve("info"))
            appendIfMissing(info.resolve("attributes"), ATTRIBUTES)
            appendIfMissing(info.resolve("exclude"), EXCLUDE)
        }

        /** Makes [file] end with [lines]. The last line that matches a path is the one that counts. */
        private fun appendIfMissing(file: Path, lines: String) {
            val existing = if (Files.exists(file)) Files.readAllBytes(file).decodeToString() else ""
            if (existing == lines || existing.endsWith("\n$lines")) return
            val separator = if (existing.isEmpty() || existing.endsWith('\n')) "" else "\n"
            val _ = Files.write(
                file, (separator + lines).encodeToByteArray(), StandardOpenOption.CREATE, StandardOpenOption.APPEND,
            )
        }

        /** Git locks a file by creating `<file>.lock`. No one else uses the clone, so any lock is from a crash. */
        private fun removeLocks(directory: Path) {
            val gitDirectory = directory.resolve(Constants.DOT_GIT)
            val inside = Files.list(gitDirectory).use { it.toList() }
            val refs = Files.walk(gitDirectory.resolve("refs")).use { it.toList() }
            for (file in inside + refs) {
                val isLock = file.name.endsWith(".lock") && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                if (isLock) Files.delete(file)
            }
        }

        /**
         * Whether git can use the index, however out of date. The checksum comes first, since JGit trusts the number of
         * entries in a damaged index, and could run out of memory. Git may leave the checksum out, as zeros.
         */
        private fun isIndexReadable(repository: Repository): Boolean = try {
            val content = Files.readAllBytes(repository.indexFile.toPath())
            val checksumAt = content.size - Constants.OBJECT_ID_LENGTH
            if (checksumAt < 0) {
                false
            } else {
                val checksum = content.copyOfRange(checksumAt, content.size)
                val expected = MessageDigest.getInstance("SHA-1").apply { update(content, 0, checksumAt) }.digest()
                val isIntact = checksum.contentEquals(expected) || checksum.all { it == 0.toByte() }
                if (isIntact) {
                    val _ = repository.readDirCache()
                }
                isIntact
            }
        } catch (_: IOException) {
            false
        }

        /**
         * Replaces the index with what the last commit has, without touching or looking at the working tree. What was
         * staged is in the working tree too, so the next commit finds it.
         */
        private fun rebuildIndex(repository: Repository) {
            val index = DirCache(repository.indexFile, repository.fs)
            // Unlike Repository.lockDirCache, this doesn't read the old one.
            if (!index.lock()) throw IOException("The index is locked")
            try {
                val builder = index.builder()
                repository.newObjectReader().use { reader ->
                    builder.addTree(ByteArray(0), 0, reader, repository.resolve("${Constants.HEAD}^{tree}"))
                }
                if (!builder.commit()) throw IOException("The index could not be replaced")
            } finally {
                index.unlock()
            }
            force(repository.indexFile.toPath())
        }

        /**
         * Syncs what JGit wrote into [gitDirectory] before the settings told it to. The objects are left out, as they
         * came in a pack, which JGit always syncs.
         */
        private fun forceGitFiles(gitDirectory: Path) {
            val objects = gitDirectory.resolve(Constants.OBJECTS)
            val paths = Files.walk(gitDirectory).use { it.toList() }.filterNot { it.startsWith(objects) }
            for (path in paths) if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) force(path)
            for (path in paths) if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) forceDirectory(path)
        }

        internal fun force(file: Path) = FileChannel.open(file, StandardOpenOption.WRITE).use { it.force(true) }

        /** Makes renames in [directory] durable. Best effort: not every system supports it, such as Windows. */
        internal fun forceDirectory(directory: Path) {
            try {
                FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
            } catch (_: IOException) {
                // The files are in place; only their survival of a power loss right now is less certain.
            }
        }

        /** Best effort: what is left has a name of its own, and is in no one's way. */
        @OptIn(ExperimentalPathApi::class)
        private fun deleteQuietly(directory: Path) {
            try {
                directory.deleteRecursively()
            } catch (_: IOException) {
                // The reason the clone failed says more.
            }
        }

        /** Creation attributes for a directory only its owner can access; none on a filesystem without them. */
        private fun ownerOnly(path: Path): Array<FileAttribute<*>> =
            if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
                arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } else {
                emptyArray()
            }

        private fun trackingRef(branch: String) = "${Constants.R_REMOTES}$ORIGIN/$branch"

        /** Runs [block], which uses JGit on local files, and translates what it throws. */
        internal inline fun <T> git(operation: String, block: () -> T): Outcome<T, GitIoFailure> {
            val e: Exception = try {
                return block().ok()
            } catch (e: IOException) {
                e
            } catch (e: UncheckedIOException) {
                // From iterating over Files.walk and Files.list.
                e.cause ?: e
            } catch (e: DirectoryIteratorException) {
                e.cause ?: e
            } catch (e: GitAPIException) {
                e
            } catch (e: JGitInternalException) {
                e
            } catch (e: InvalidPathException) {
                // A name that git, or this system, doesn't allow.
                e
            }
            val cause = e.cause?.takeIf { e is JGitInternalException } ?: e
            return GitIoFailure(operation, printable("${cause::class.simpleName}: ${cause.message}")).err()
        }

        private const val ORIGIN = "origin"
        private const val REMOTE_SECTION = "remote"

        /** With `core.filemode`, JGit would start `sh`. The index isn't covered by a setting, see [commitAll]. */
        private val SETTINGS = mapOf(
            ("core" to "autocrlf") to false,
            ("core" to "filemode") to false,
            ("core" to "symlinks") to false,
            ("core" to "fsyncObjectFiles") to true,
            ("core" to "fsyncRefFiles") to true,
            ("commit" to "gpgsign") to false,
        )

        /** These take precedence over any `.gitattributes`. Entries are binary, also when armored. */
        private const val ATTRIBUTES = "* -filter\n*.gpg -text -filter\n"

        /** The temp files of `PasswordStore`, for other git tools. [StoreTreeIterator] ignores them here. */
        private const val EXCLUDE = ".*.tmp-*\n"
    }
}
