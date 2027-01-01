package no.rosbach.pass.git

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ChangeError
import no.rosbach.pass.core.errors.CloneError
import no.rosbach.pass.core.errors.CloneTargetNotEmpty
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.IntegrateError
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.RemoteHasNoBranch
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.StoreHistory
import no.rosbach.pass.core.sync.StoreRemote
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.git.transport.withSshConnection
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheCheckout
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.Ref
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.RepositoryCache
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.util.FS
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.name

/**
 * What [GitStoreRepository.open] couldn't finish, and [why]. [isChange] is whether it is a change of the app's own,
 * which is recorded, and not a sync.
 */
data class Unfinished(val isChange: Boolean, val why: GitIoFailure)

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
    remote: RemoteUrl,
    access: GitAccess,
    beforeStep: (ChangeStep) -> Unit = {},
    /**
     * What was interrupted before this was opened, and couldn't be finished then, or null. It is tried again before
     * each [exclusive] block, and until it works, nothing can be changed or synced.
     */
    val unfinished: Unfinished? = null,
) : StoreHistory, StoreRemote, AutoCloseable {
    private val mutex = Mutex()
    private val caseInsensitive = repository.isWorkTreeCaseInsensitive
    private val interrupted = InterruptedIntegration(repository, caseInsensitive, beforeStep)
    private val integrator = Integrator(repository, identity, caseInsensitive)
    private val sync =
        GitSync(repository, remote, branch, trackingRef(branch), access, history = this, integrator, ::refuseChanges)
    private val ownChange = OwnChange(repository, identity, caseInsensitive, interrupted, beforeStep)

    /** [recovery] is what came of finishing an interrupted integration before the block. */
    private inner class ExclusiveScope(private val recovery: Outcome<Unit, GitIoFailure>) : StoreHistory.Scope {
        // Not tried again, as the caller has already looked at the files.
        override fun change(
            message: String,
            changes: List<FileChange>,
            relyingOn: List<String>,
        ): Outcome<Unit, ChangeError> {
            recovery.ifError { return NotChanged("an earlier change can't be finished: ${it.detail}").err() }
            return ownChange.make(message, changes, relyingOn)
        }
    }

    /**
     * Before [block], this finishes an integration or a change that was interrupted. When that fails, [block] still
     * runs, but can't change anything.
     */
    // A block that has started isn't interrupted, and withContext waits for it, so the lock is held until it has ended.
    override suspend fun <T> exclusive(block: StoreHistory.Scope.() -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { ExclusiveScope(interrupted.finish()).block() } }

    /** Finishes what was interrupted, if anything was, as each [exclusive] does. An error says why it can't be. */
    suspend fun finishInterrupted(): Outcome<Unit, GitIoFailure> =
        mutex.withLock { withContext(Dispatchers.IO) { interrupted.finish() } }

    /**
     * The files, relative to the store, that a change which is recorded but isn't finished is about, so that they may
     * have their old content. Empty when there is no such change. It reads files, so it doesn't belong on a UI thread.
     */
    fun waitingFiles(): Outcome<Set<String>, GitIoFailure> = interrupted.waitingFiles()

    /**
     * [exclusive] is free while this waits for the remote, the PIN or a touch, so entries can be saved then. They are in
     * this sync or the next.
     *
     * When a file differs from the last commit, something else than the app has changed it. This never commits one. It
     * ends with [FilesChangedOutside] then, and changes nothing here or on the remote. It looks for that before anything
     * else, and again before it integrates.
     */
    override suspend fun sync(): Outcome<SyncResult, SyncError> = sync.run()

    /** As [sync]. The choice is kept as a merge commit, which the next sync pushes when this one can't. */
    override suspend fun resolve(choices: Map<ConflictedFile, ConflictSide>): Outcome<SyncResult, SyncError> =
        sync.resolve(choices)

    override fun conflicts(): Outcome<List<ConflictedFile>, GitIoFailure> = sync.conflicts()

    override fun conflictVersion(file: ConflictedFile, side: ConflictSide): Outcome<Ciphertext?, GitIoFailure> =
        sync.conflictVersion(file, side)

    override fun unpushedCommits(): Outcome<Int, GitIoFailure> = git("unpushed commits") {
        countCommits(repository, headOf(repository), repository.resolve(trackingRef(branch)))
    }

    /**
     * Moves every changed or added file to [directory], which is made if it is missing, and puts the files back as in
     * the last commit. After that, a sync finds nothing that was changed outside the app. This never commits anything.
     *
     * An integration or a change of the app that was interrupted is finished first. When that fails, nothing is moved.
     * No file is lost, and none is replaced, neither in [directory] nor here. One that can't be moved stays, which is an
     * error, but the others have been moved and put back then. What is moved is only accessible to its owner.
     */
    suspend fun setAsideOutsideChanges(directory: Path): Outcome<SetAside, GitIoFailure> =
        exclusive { OutsideChanges(repository, interrupted).setAside(directory) }

    /**
     * Whether the directory has any file that isn't exactly as in the last commit, ignored files and links included. A
     * file that was deleted isn't one, nor is a [system file][isSystemFile]. Reads every file. When a `.gitattributes`
     * made the checkout change a file, that counts too.
     */
    fun hasUncommittedFiles(): Outcome<Boolean, GitIoFailure> = git("look for changes") {
        val committed = mutableMapOf<String, ObjectId>()
        TreeWalk(repository).use { walk ->
            walk.isRecursive = true
            val _ = walk.addTree(headOf(repository).tree)
            while (walk.next()) committed[walk.pathString] = walk.getObjectId(0)
        }
        val gitDirectory = directory.resolve(Constants.DOT_GIT)
        var found = false
        val _ = Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir == gitDirectory) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val path = directory.relativize(file).joinToString("/") { it.name }
                val isCommitted = attrs.isRegularFile && ObjectInserter.Formatter().use {
                    it.idFor(Constants.OBJ_BLOB, Files.readAllBytes(file)) == committed[path]
                }
                if (isCommitted || isSystemFile(path)) return FileVisitResult.CONTINUE
                found = true
                return FileVisitResult.TERMINATE
            }
        })
        found
    }

    /**
     * Packs what has piled up, when it is worth it, inside [exclusive]. Deletes nothing that a branch still has.
     *
     * This is JGit's automatic gc. It does nothing until there are more than about 50 packs, of which each sync that
     * pulls something adds one, or 6700 loose objects. Then it packs everything that a ref or its log leads to, and
     * deletes the packs and loose objects that this replaces. What nothing leads to is only deleted when it is more
     * than two weeks old: gc takes it out of the old packs as new loose objects, whose age starts then.
     *
     * What must survive:
     * - An interrupted integration is finished first, by [exclusive]. When that fails, its commits are kept by the ref
     *   that [InterruptedIntegration] has under `refs/`, which counts as much as a branch. The ref itself may move to
     *   `packed-refs`, where it is found too.
     * - What a fetch has written has no ref until the fetch ends. Its pack is safe even so: it has a `.keep` file until
     *   then, and gc deletes no pack younger than an hour. But a fetch can also find that it has a commit already, left
     *   from an attempt that was cut off weeks ago, just as gc deletes that. Gc and a fetch can also want the same
     *   ref's lock. So while a sync runs, this does nothing, and leaves it to the next time.
     */
    suspend fun tidy(): Outcome<Unit, GitIoFailure> = sync.unlessRunning {
        exclusive {
            // In this thread, as the settings say.
            git("tidy") { readingTrees { repository.autoGC(NullProgressMonitor.INSTANCE) } }
        }
    } ?: Unit.ok()

    override fun close() = repository.close()

    private fun stageAll(): DirCache =
        Git(repository).add().setAll(true).setWorkingTreeIterator(StoreTreeIterator(repository)).call()
            .also { force(repository.indexFile.toPath()) }

    /**
     * Finishes an interrupted integration. After that, any file that differs from the last commit is an error, and stays
     * as it is. When there is none, the index is brought up to date, as integrating needs it to be.
     */
    private fun refuseChanges(): Outcome<Unit, IntegrateError> {
        interrupted.finish().ifError { return it.err() }
        val changed = git("look for changes") {
            val changed = submoduleWithEntry(repository)?.let(::listOf) ?: changedFiles(repository)
            changed.ifEmpty(::refreshIndex)
        }.ifError { return it.err() }
        return if (changed.isEmpty()) Unit.ok() else FilesChangedOutside("$directory", changed).err()
    }

    /** Returns the files that were changed just before this. The index is as in the last commit in any case. */
    private fun refreshIndex(): List<String> {
        val head = headOf(repository).tree
        val index = stageAll()
        val staged = (0 until index.entryCount).map(index::getEntry)
            .map { TreeFile(it.pathString, it.objectId, it.fileMode) }
        val changed = changedPaths(repository, head, staged)
        // Or `git restore` would bring back what was staged. It may also be a system file, which is no change.
        if (staged.toSet() != files(repository, head).toSet()) replaceIndex(repository, head)
        return changed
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
                    val refs = Git.lsRemoteRepository().setRemote(url).setTransportConfigCallback(connection)
                    val branch = defaultBranch(refs.callAsMap())
                    if (branch != null) {
                        // By its full name, or JGit would follow whatever HEAD the server names this time.
                        Git.cloneRepository().setURI(url).setRemote(ORIGIN).setDirectory(temp.toFile())
                            .setBranch(branch).setBranchesToClone(listOf(branch))
                            .setNoCheckout(true).setNoTags().setTransportConfigCallback(connection).call().close()
                    }
                    branch != null
                }.ifError { return it.err() }
                if (!hasBranch) return RemoteHasNoBranch.err()

                // Not cancellable, or a clone could be left in place without anyone having been given it.
                return withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { complete(temp, remote, directory, identity, access) }
                }
            } finally {
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { deleteQuietly(temp) }
                }
            }
        }

        /**
         * Opens the clone in [directory]. Settings that are missing are written again, locks left by a crash are
         * removed, a damaged index is replaced, and what was interrupted is finished. When that can't be done now, such
         * as on a full disk, the clone is opened all the same, and [unfinished] says why. Other than that, the files of
         * the store are left as they are. What isn't a clone made by [clone] is an error, and left alone.
         */
        fun open(
            directory: Path,
            identity: CommitIdentity,
            access: GitAccess,
        ): Outcome<GitStoreRepository, OpenError> = open(directory, identity, access, beforeStep = {})

        /** [beforeStep] is called before each step of a change, for tests to stop it there. */
        internal fun open(
            directory: Path,
            identity: CommitIdentity,
            access: GitAccess,
            beforeStep: (ChangeStep) -> Unit,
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
                val remote = RemoteUrl.parse(url).ifError { return it.err() }

                git("open") {
                    removeLocks(directory)
                    writeSettings(repository, branch)
                    if (!isIndexReadable(repository)) {
                        // What was staged is in the working tree too.
                        replaceIndex(repository, headOf(repository).tree)
                    }
                }.ifError { return it.err() }
                val interrupted = InterruptedIntegration(repository, repository.isWorkTreeCaseInsensitive, beforeStep)
                val finished = interrupted.finish()
                val unfinished = (finished as? Outcome.Err)?.error?.let {
                    Unfinished(isChange = it.operation == InterruptedIntegration.Kind.OWN_CHANGE.operation, it)
                }
                opened = true
                return GitStoreRepository(
                    directory, repository, branch, identity, remote, access, beforeStep, unfinished,
                ).ok()
            } finally {
                if (!opened) repository.close()
            }
        }

        /**
         * The full name of the branch at the remote's `HEAD`, or null when there is none. When `HEAD` isn't a link, it is
         * a branch with the same commit. Only a valid name is returned: JGit doesn't check the target of `HEAD`, and
         * makes a path of it.
         */
        private fun defaultBranch(refs: Map<String, Ref>): String? {
            val head = refs[Constants.HEAD] ?: return null
            val branches = refs.keys.filter { it.startsWith(Constants.R_HEADS) && Repository.isValidRefName(it) }
            if (head.isSymbolic) return head.target.name.takeIf { it in branches }
            return branches.filter { refs.getValue(it).objectId == head.objectId }
                .minWithOrNull(compareBy({ it != Constants.R_HEADS + Constants.MASTER }, { it }))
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
            remote: RemoteUrl,
            directory: Path,
            identity: CommitIdentity,
            access: GitAccess,
        ): Outcome<GitStoreRepository, CloneError> {
            val branch = git("clone") {
                build(temp).use { repository ->
                    val branch = branchOf(repository).ifError { return RemoteHasNoBranch.err() }
                    repository.config.setString(REMOTE_SECTION, ORIGIN, "url", remote.toUrl())
                    repository.config.save()
                    writeSettings(repository, branch)
                    val tree = headOf(repository).tree
                    val paths = files(repository, tree).map { it.path }
                    val names = unrepresentableNames(repository, paths, repository.isWorkTreeCaseInsensitive)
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
                GitStoreRepository(directory, build(directory), branch, identity, remote, access)
            }
        }

        private fun checkOut(repository: Repository) {
            val tree = headOf(repository).tree
            val checkout = DirCacheCheckout(repository, null, repository.lockDirCache(), tree)
            checkout.setFailOnConflict(true)
            if (!checkout.checkout()) throw IOException("Not everything could be checked out")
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

        /**
         * Git locks a file by creating `<file>.lock`, and gc makes `gc.pid`, which stops the next one for 12 hours. No
         * one else uses the clone, so any lock is from a crash.
         */
        private fun removeLocks(directory: Path) {
            val gitDirectory = directory.resolve(Constants.DOT_GIT)
            val inside = Files.list(gitDirectory).use { it.toList() }
            val refs = Files.walk(gitDirectory.resolve("refs")).use { it.toList() }
            for (file in inside + refs) {
                val isLock = file.name.endsWith(".lock") || file == gitDirectory.resolve("gc.pid")
                if (isLock && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file)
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
         * Syncs what JGit wrote into [gitDirectory] before the settings told it to. The objects are left out, as they
         * came in a pack, which JGit always syncs.
         */
        private fun forceGitFiles(gitDirectory: Path) {
            val objects = gitDirectory.resolve(Constants.OBJECTS)
            val paths = Files.walk(gitDirectory).use { it.toList() }.filterNot { it.startsWith(objects) }
            for (path in paths) if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) force(path)
            for (path in paths) if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) forceDirectory(path)
        }

        /** Best effort: what is left has a name of its own, and is in no one's way. */
        @OptIn(ExperimentalPathApi::class)
        private fun deleteQuietly(directory: Path) {
            try {
                // Git makes its objects read-only, and Windows then keeps them.
                if ("posix" !in directory.fileSystem.supportedFileAttributeViews()) {
                    for (path in Files.walk(directory).use { it.toList() }) {
                        Files.getFileAttributeView(path, DosFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                            ?.setReadOnly(false)
                    }
                }
                directory.deleteRecursively()
            } catch (_: IOException) {
                // The reason the clone failed says more.
            } catch (_: UncheckedIOException) {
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

        private const val ORIGIN = "origin"
        private const val REMOTE_SECTION = "remote"

        /**
         * With `core.filemode`, JGit would start `sh`. The index isn't covered by a setting, see [stageAll]. With
         * `fetch.autogc`, JGit would collect garbage outside [exclusive]. `gc.auto` wouldn't stop that when there are
         * many packs. With `gc.autoDetach`, [tidy] would do its work on another thread, after [exclusive] has ended.
         */
        private val SETTINGS = mapOf(
            ("core" to "autocrlf") to false,
            ("core" to "filemode") to false,
            ("core" to "symlinks") to false,
            ("core" to "fsyncObjectFiles") to true,
            ("core" to "fsyncRefFiles") to true,
            ("commit" to "gpgsign") to false,
            ("fetch" to "autogc") to false,
            ("gc" to "autoDetach") to false,
        )

        /** These take precedence over any `.gitattributes`. Entries are binary, also when armored. */
        private const val ATTRIBUTES = "* -filter\n*.gpg -text -filter\n"

        /** The temp files of `PasswordStore` and JGit, for other git tools. [StoreTreeIterator] ignores them here. */
        private const val EXCLUDE = ".*.tmp-*\n._*[0-9].tmp\n"
    }
}
