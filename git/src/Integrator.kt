package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.IntegrateError
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.git.GitStoreRepository.Companion.force
import no.rosbach.pass.git.GitStoreRepository.Companion.forceDirectory
import no.rosbach.pass.git.GitStoreRepository.Companion.git
import no.rosbach.pass.git.GitStoreRepository.Companion.insertCommit
import no.rosbach.pass.git.GitStoreRepository.Companion.moveBranch
import org.eclipse.jgit.dircache.DirCacheCheckout
import org.eclipse.jgit.errors.CorruptObjectException
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.IndexDiff
import org.eclipse.jgit.lib.ObjectChecker
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.merge.MergeStrategy
import org.eclipse.jgit.merge.ThreeWayMerger
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevSort
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.revwalk.filter.RevFilter
import org.eclipse.jgit.submodule.SubmoduleWalk.IgnoreSubmoduleMode
import org.eclipse.jgit.treewalk.NameConflictTreeWalk
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.util.SystemReader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.text.Normalizer
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.relativeTo
import kotlin.time.Instant

/** What came of integrating. */
internal sealed interface Integration {
    /** The clone has everything from the remote, [pulled] commits of which are new. */
    data class Done(val pulled: Int) : Integration

    /** Both sides changed these files, to different things. Nothing was changed. */
    data class Conflicted(val files: List<ConflictedFile>) : Integration
}

/**
 * Brings the remote's commits into the branch of a clone, without losing a change from either side.
 *
 * Whether files are in conflict is decided for whole files, by what each side changed since the merge base in total. No
 * file is ever merged line by line. With several merge bases, a side has changed a file when it differs from *any* of
 * them: that may find a conflict too many, but never takes one side's version for granted.
 *
 * [caseInsensitive] says whether the file system takes names that differ only in case, or in Unicode normalisation, for
 * the same one. `Repository.isWorkTreeCaseInsensitive` finds out, once, by looking for `.git` as `.GIT`.
 */
internal class Integrator(
    private val repository: Repository,
    private val identity: CommitIdentity,
    private val caseInsensitive: Boolean,
) {
    /**
     * Integrates [remoteTip], which has been fetched. Call it inside `exclusive`. The working tree must be clean, or
     * this fails.
     *
     * Local commits are put on top of the remote's. They are merged instead when putting them there one by one would
     * lose something: a parent of a merge commit, or a version that a later local commit replaced.
     *
     * The files change before the branch does. If this is interrupted between the two, the files that are new look like
     * local changes, but the same ones that the remote made. Once they are committed, integrating again finds nothing
     * in them to keep. The other way around, the old files would look like changes that undo the remote's.
     */
    fun integrate(remoteTip: ObjectId): Outcome<Integration, IntegrateError> = git(OPERATION) {
        val local = parse(repository.resolve(Constants.HEAD))
        val remote = parse(remoteTip)
        val incoming = commits(from = remote, notIn = local)
        if (incoming.isEmpty()) return Integration.Done(pulled = 0).ok()

        val status = IndexDiff(repository, local, StoreTreeIterator(repository))
        status.setIgnoreSubmoduleMode(IgnoreSubmoduleMode.ALL)
        if (status.diff()) return failure("there are uncommitted changes")

        // These can't be in the clone already, so they would be in the result too. JGit can't handle some of them.
        val invalid = unrepresentableNames(repository, remote.tree, caseInsensitive = false)
        if (invalid.isNotEmpty()) return UnrepresentableNames(invalid).err()

        val bases = mergeBases(local, remote).map { it.tree }
        if (bases.isEmpty()) return failure("the store and the remote have no common history")
        val unpushed = commits(from = local, notIn = remote)
        val clashes = clashes(bases, local.tree, remote.tree)
        if (clashes.isNotEmpty()) {
            return Integration.Conflicted(clashes.map { it.toConflictedFile(unpushed, incoming) }).ok()
        }

        val tree = merge(bases.first(), local.tree, remote.tree)
        val names = unrepresentableNames(repository, tree, caseInsensitive)
        if (names.isNotEmpty()) return UnrepresentableNames(names).err()
        if (isSomethingInTheWay(local.tree, tree)) return failure("an untracked file is in the way")

        val tip = replay(unpushed.reversed(), remote, tree) ?: commit(
            tree, listOf(local, remote), MERGE_MESSAGE, author = PersonIdent(identity.name, identity.email),
        )
        checkOut(local.tree, tree)
        val result = moveBranch(repository, from = local, to = tip, reason = OPERATION, force = true)
        if (result != RefUpdate.Result.FORCED && result != RefUpdate.Result.FAST_FORWARD) {
            return failure("the branch could not be updated: $result")
        }
        Integration.Done(pulled = incoming.size)
    }

    private fun failure(detail: String) = GitIoFailure(OPERATION, detail).err()

    private fun parse(commit: ObjectId): RevCommit = RevWalk(repository).use { it.parseCommit(commit) }

    /** The commits that [from] has and [notIn] doesn't, newest first, and always before their parents. */
    private fun commits(from: RevCommit, notIn: RevCommit): List<RevCommit> = RevWalk(repository).use { walk ->
        walk.markStart(walk.parseCommit(from))
        walk.markUninteresting(walk.parseCommit(notIn))
        walk.sort(RevSort.TOPO)
        walk.sort(RevSort.COMMIT_TIME_DESC, true)
        walk.toList()
    }

    private fun mergeBases(local: RevCommit, remote: RevCommit): List<RevCommit> = RevWalk(repository).use { walk ->
        walk.revFilter = RevFilter.MERGE_BASE
        walk.markStart(walk.parseCommit(local))
        walk.markStart(walk.parseCommit(remote))
        walk.toList().map { walk.parseCommit(it) }
    }

    /**
     * Puts [commits], oldest first, on top of [onto], and returns the new tip. A commit that changes nothing there is
     * left out. Null when they can't be put there one by one with [expected] as the result.
     */
    private fun replay(commits: List<RevCommit>, onto: RevCommit, expected: ObjectId): ObjectId? {
        var tip: ObjectId = onto
        var tree: ObjectId = onto.tree
        for (commit in commits) {
            val base = parse(commit.parents.singleOrNull() ?: return null).tree
            if (clashes(listOf(base), tree, commit.tree).isNotEmpty()) return null
            val next = merge(base, tree, commit.tree)
            if (next == tree) continue
            tip = commit(next, listOf(tip), commit.fullMessage, commit.authorIdent)
            tree = next
        }
        // They differ when a local commit undid what the remote did too.
        return tip.takeIf { tree == expected }
    }

    private fun commit(tree: ObjectId, parents: List<ObjectId>, message: String, author: PersonIdent): ObjectId =
        repository.newObjectInserter().use { inserter ->
            val committer = PersonIdent(identity.name, identity.email)
            insertCommit(inserter, tree, parents, message, author, committer).also { inserter.flush() }
        }

    /** Merges two trees between which there are no [clashes], in memory. */
    private fun merge(base: ObjectId, ours: ObjectId, theirs: ObjectId): ObjectId {
        val merger = MergeStrategy.RESOLVE.newMerger(repository, true) as ThreeWayMerger
        merger.setBase(base)
        if (!merger.merge(ours, theirs)) throw IOException("The changes could not be merged")
        return merger.resultTreeId
    }

    /**
     * A file that two sides disagree about. [changed] is the path that both changed: that of the file, or of the
     * directory it is in when the other side has a file by that name.
     */
    private class Clash(val path: String, val changed: String, val inOurs: Boolean, val inTheirs: Boolean)

    /** The files that both [ours] and [theirs] changed since [bases], and that aren't the same in both now. */
    private fun clashes(bases: List<ObjectId>, ours: ObjectId, theirs: ObjectId): List<Clash> = buildList {
        NameConflictTreeWalk(repository).use { walk ->
            for (tree in listOf(ours, theirs) + bases) {
                val _ = walk.addTree(tree)
            }
            val baseIndices = 2 until walk.treeCount
            fun isFile(index: Int) = walk.getRawMode(index).let { it != 0 && it != FileMode.TREE.bits }
            fun isSame(a: Int, b: Int) = walk.getRawMode(a) == walk.getRawMode(b) && walk.idEqual(a, b)
            fun hasChanged(index: Int) = baseIndices.any { !isSame(index, it) }
            fun hasNewMode(index: Int) = baseIndices.any { walk.getRawMode(index) != walk.getRawMode(it) }

            var directory: String? = null // on one side, and a file on the other
            while (walk.next()) {
                val path = walk.pathString
                val top = directory?.takeIf { path.startsWith("$it/") }
                val [inOurs, inTheirs] = isFile(OURS) to isFile(THEIRS)
                when {
                    top != null -> if (inOurs || inTheirs) add(Clash(path, top, inOurs, inTheirs))
                    isSame(OURS, THEIRS) || !hasChanged(OURS) || !hasChanged(THEIRS) -> continue
                    inOurs && inTheirs -> {
                        val onlyModesDiffer = walk.idEqual(OURS, THEIRS)
                        if (!onlyModesDiffer || hasNewMode(OURS) && hasNewMode(THEIRS)) {
                            add(Clash(path, path, inOurs, inTheirs))
                        }
                    }
                    inOurs || inTheirs -> {
                        add(Clash(path, path, inOurs, inTheirs))
                        directory = path
                    }
                }
                if (walk.isSubtree) walk.enterSubtree()
            }
        }
    }

    private fun Clash.toConflictedFile(unpushed: List<RevCommit>, incoming: List<RevCommit>) = ConflictedFile(
        path,
        local = ConflictVersion(deleted = !inOurs, changedAt(changed, unpushed)),
        remote = ConflictVersion(deleted = !inTheirs, changedAt(changed, incoming)),
    )

    /**
     * When the newest of [commits] that changed [path] was committed. With several merge bases, a side may differ from
     * one of them without such a commit. It is the newest of all then.
     */
    private fun changedAt(path: String, commits: List<RevCommit>): Instant {
        val commit = commits.firstOrNull { commit ->
            val version = version(path, commit)
            // A merge has changed what differs from all it merged.
            if (commit.parentCount == 0) version != null else commit.parents.all { version(path, parse(it)) != version }
        } ?: commits.first()
        return Instant.fromEpochSeconds(commit.committerIdent.whenAsInstant.epochSecond)
    }

    private fun version(path: String, commit: RevCommit): Pair<Int, ObjectId>? =
        TreeWalk.forPath(repository, path, commit.tree)?.use { it.getRawMode(0) to it.getObjectId(0) }

    /**
     * Whether checking out [new] would replace something that isn't in [old], the tree that is checked out. JGit looks
     * out for this too, but not for files that are ignored.
     */
    private fun isSomethingInTheWay(old: ObjectId, new: ObjectId): Boolean {
        val root = repository.workTree.toPath()
        val oldPaths = files(repository, old).map { it.first }.toSet()
        val tracked = oldPaths.mapTo(HashSet()) { nameKey(it, caseInsensitive) }
        fun isTracked(path: String) = nameKey(path, caseInsensitive) in tracked

        return files(repository, new).filter { it.first !in oldPaths }.any { [path, id] ->
            val file = root.resolve(path)
            when {
                // A file, or a link, where a directory is needed.
                path.parents().any { isOtherThanDirectory(root.resolve(it)) && !isTracked(it) } -> true
                Files.notExists(file, LinkOption.NOFOLLOW_LINKS) -> false
                Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) -> Files.walk(file).use { inside ->
                    inside.toList().any {
                        isOtherThanDirectory(it) && !isTracked(it.relativeTo(root).invariantSeparatorsPathString)
                    }
                }
                else -> !isTracked(path) && !hasContent(file, id)
            }
        }
    }

    private fun isOtherThanDirectory(path: Path) =
        Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

    private fun hasContent(file: Path, id: ObjectId): Boolean =
        Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) &&
            ObjectInserter.Formatter().use { it.idFor(Constants.OBJ_BLOB, Files.readAllBytes(file)) } == id

    /** Changes the files and the index from [old] to [new], and makes that durable. */
    private fun checkOut(old: ObjectId, new: ObjectId) {
        val files = StoreTreeIterator(repository)
        val checkout = DirCacheCheckout(repository, old, repository.lockDirCache(), new, files)
        checkout.setFailOnConflict(true)
        if (!checkout.checkout()) throw IOException("Not everything could be checked out")

        // After a power loss, a file without its new content would look like a change that undoes the remote's.
        val root = repository.workTree.toPath()
        for (path in checkout.updated.keys) {
            val file = root.resolve(path)
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) force(file)
        }
        val directories = (checkout.updated.keys + checkout.removed).flatMapTo(HashSet()) { it.parents() }
        for (directory in directories) forceDirectory(root.resolve(directory))
        forceDirectory(root)
        force(repository.indexFile.toPath())
    }

    private companion object {
        const val OPERATION = "integrate"
        const val MERGE_MESSAGE = "Merge remote changes."

        /** The trees in the walk of [clashes]. The merge bases come after them. */
        const val OURS = 0
        const val THEIRS = 1
    }
}

/**
 * The names in [tree] that this system can't have, or can't have at the same time, sorted. For directories that are the
 * same to it, those are the names of the directories, not of what is in them.
 *
 * Git's `core.protectNTFS` and `core.protectHFS` make this as strict as Windows and macOS are. Unlike in git, they are
 * off by default elsewhere, because such names are valid entries there.
 */
internal fun unrepresentableNames(repository: Repository, tree: ObjectId, caseInsensitive: Boolean): List<String> {
    val system = SystemReader.getInstance()
    val config = repository.config
    val checker = ObjectChecker()
        .setSafeForWindows(system.isWindows || config.getBoolean("core", "protectNTFS", false))
        .setSafeForMacOS(system.isMacOS || config.getBoolean("core", "protectHFS", false))
    val root = repository.workTree.toPath()
    val paths = files(repository, tree).map { it.first }

    val invalid = paths.filterNot { path ->
        try {
            checker.checkPath(path)
            val _ = root.resolve(path)
            true
        } catch (_: CorruptObjectException) {
            false
        } catch (_: InvalidPathException) {
            false // This system's encoding doesn't have all the characters.
        }
    }

    val directories = paths.flatMapTo(LinkedHashSet()) { it.parents() }
    // A path that is there twice, or both as a file and a directory, is from a malformed tree.
    val colliding = (paths + directories).groupBy { nameKey(it, caseInsensitive) }.values.filter { it.size > 1 }
    val collidingNames = colliding.flatten().toSet()
    // What is inside colliding directories may collide as well, but only because they do.
    val outermost = collidingNames.filter { name -> name.parents().none { it in collidingNames } }
    return (invalid + outermost).distinct().sorted()
}

/** The path and content of every file in [tree]. */
private fun files(repository: Repository, tree: ObjectId): List<Pair<String, ObjectId>> = buildList {
    TreeWalk(repository).use { walk ->
        val _ = walk.addTree(tree)
        walk.isRecursive = true
        while (walk.next()) add(walk.pathString to walk.getObjectId(0))
    }
}

/** The directories that this path is in, outermost first. */
private fun String.parents(): List<String> = indices.filter { this[it] == '/' }.map { substring(0, it) }

/**
 * Paths with the same key are the same file. File systems don't agree on every letter when [caseInsensitive]. This
 * rather takes two names for the same than lets one overwrite the other.
 */
private fun nameKey(path: String, caseInsensitive: Boolean): String {
    if (!caseInsensitive) return path
    val folded = Normalizer.normalize(path, Normalizer.Form.NFD).uppercase().lowercase()
    return Normalizer.normalize(folded, Normalizer.Form.NFD)
}
