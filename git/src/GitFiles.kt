package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.ok
import no.rosbach.pass.git.transport.printable
import org.eclipse.jgit.api.errors.GitAPIException
import org.eclipse.jgit.api.errors.JGitInternalException
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.InvalidPathException
import org.eclipse.jgit.errors.CorruptObjectException
import org.eclipse.jgit.errors.LargeObjectException
import org.eclipse.jgit.errors.RevWalkException
import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.TreeWalk
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

// What the classes that change a clone have in common.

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
    } catch (e: RevWalkException) {
        // From iterating over a RevWalk, when a commit is missing or corrupt.
        e.cause as? Exception ?: e
    } catch (e: GitAPIException) {
        e
    } catch (e: JGitInternalException) {
        e
    } catch (e: LargeObjectException) {
        // From loading an object into memory at once.
        e
    } catch (e: InvalidPathException) {
        // A name that git, or this system, doesn't allow.
        e
    }
    val cause = e.cause?.takeIf { e is JGitInternalException } ?: e
    return GitIoFailure(operation, printable("${cause::class.simpleName}: ${cause.message}")).err()
}

/**
 * Runs [block], in which JGit reads trees, and makes a malformed one an `IOException`, as other corrupt objects are.
 *
 * JGit doesn't check a tree that it fetches or parses. It reads past the end of one that is cut short, which throws
 * `ArrayIndexOutOfBoundsException`. A mistake of our own can throw the same, so this is only for the calls that read
 * trees, and [git] doesn't catch it.
 */
internal inline fun <T> readingTrees(block: () -> T): T = try {
    block()
} catch (e: ArrayIndexOutOfBoundsException) {
    throw CorruptObjectException("A tree is malformed", e)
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
 * Moves the branch that is checked out, if it still is at [from], and makes that durable. The caller checks the result,
 * as JGit doesn't throw when it refuses. With [force], [to] needn't build on [from].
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
    val branch = repository.fullBranch ?: throw IOException("The branch is gone")
    forceDirectory(gitDirectory.resolve(branch).parent)
    return result
}

/** Replaces the index with what [tree] has, without reading the old one or looking at the working tree. */
internal fun replaceIndex(repository: Repository, tree: ObjectId) {
    val index = DirCache(repository.indexFile, repository.fs)
    // Unlike Repository.lockDirCache, this doesn't read the old one.
    if (!index.lock()) throw IOException("The index is locked")
    try {
        val builder = index.builder()
        repository.newObjectReader().use { reader -> builder.addTree(ByteArray(0), 0, reader, tree) }
        if (!builder.commit()) throw IOException("The index could not be replaced")
    } finally {
        index.unlock()
    }
    force(repository.indexFile.toPath())
}

/** The last commit. Throws `IOException` when there is none, as in a clone that was deleted while it was open. */
internal fun headOf(repository: Repository): RevCommit {
    val head = repository.resolve(Constants.HEAD) ?: throw IOException("The repository has no commits, or is gone")
    return RevWalk(repository).use { it.parseCommit(head) }
}

/** How many commits [from] has that [notIn] doesn't. */
internal fun countCommits(repository: Repository, from: ObjectId, notIn: ObjectId?): Int =
    RevWalk(repository).use { walk ->
        walk.markStart(walk.parseCommit(from))
        if (notIn != null) walk.markUninteresting(walk.parseCommit(notIn))
        walk.count()
    }

/** A file in a git tree. */
internal data class TreeFile(val path: String, val id: ObjectId, val mode: FileMode)

/** Every file in [tree]. */
internal fun files(repository: Repository, tree: ObjectId): List<TreeFile> = buildList {
    readingTrees {
        TreeWalk(repository).use { walk ->
            val _ = walk.addTree(tree)
            walk.isRecursive = true
            while (walk.next()) add(TreeFile(walk.pathString, walk.getObjectId(0), walk.getFileMode(0)))
        }
    }
}

/**
 * Whether [path] is a file that macOS or Windows puts in any folder that someone looks at, whatever the case. What the
 * system does with these is no change to the store.
 */
internal fun isSystemFile(path: String): Boolean = path.substringAfterLast('/').lowercase() in SYSTEM_FILES

private val SYSTEM_FILES = setOf(".ds_store", "thumbs.db", "desktop.ini")

/** The ID that git has for the content of [file], however large that is. */
internal fun contentId(file: Path): ObjectId = Files.newInputStream(file).use { content ->
    ObjectInserter.Formatter().use { it.idFor(Constants.OBJ_BLOB, Files.size(file), content) }
}

/** What is at [path] itself. Null when nothing is. Throws when that can't be told, or a file could seem deleted. */
internal fun attributesOf(path: Path): BasicFileAttributes? = try {
    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
}

/** The directories that this path is in, outermost first. */
internal fun String.parents(): List<String> = indices.filter { this[it] == '/' }.map { substring(0, it) }

/**
 * Makes changes to the files at [paths] in the working tree durable, whether they were written or deleted. After a
 * power loss, a file without its new content would look like something the user changed.
 */
internal fun forceFiles(repository: Repository, paths: Collection<String>) {
    val root = repository.workTree.toPath()
    for (path in paths) {
        val file = root.resolve(path)
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) force(file)
    }
    for (directory in paths.flatMapTo(HashSet()) { it.parents() }) forceDirectory(root.resolve(directory))
    forceDirectory(root)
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
