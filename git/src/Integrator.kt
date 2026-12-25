package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.IntegrateError
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.git.transport.printable
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheCheckout
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.errors.CorruptObjectException
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.IndexDiff
import org.eclipse.jgit.lib.ObjectChecker
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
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
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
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

    /** Both sides changed these [files], to different things. Nothing was changed. */
    data class Conflicted(val files: List<ConflictedFile>) : Integration
}

/** The user's [choices] for files in conflict, each between the versions that the user has seen. */
internal class Resolution(private val choices: Map<ConflictedFile, ConflictSide>) {
    /**
     * The side chosen for all of [group], which is in conflict at [path] now: a file, or a file and all that is in the
     * directory of that name on the other side. Null when a choice is missing or they differ, and when any file has
     * been added to the group, changed or gone since the choices were made.
     */
    fun sideFor(path: String, group: List<ConflictedFile>): ConflictSide? {
        // Paths inside one another were in the same group then, also when they aren't any more.
        val chosen = choices.filterKeys { it.path == path || path in it.path.parents() || it.path in path.parents() }
        if (chosen.keys.mapTo(HashSet(), ::versions) != group.mapTo(HashSet(), ::versions)) return null
        return chosen.values.distinct().singleOrNull()
    }

    /** What tells whether a file is the one that was seen. When it was changed doesn't matter. */
    private fun versions(file: ConflictedFile) = Triple(file.path, file.local.id, file.remote.id)
}

/**
 * Brings the remote's commits into the branch of a clone, without losing a change from either side.
 *
 * Whether files are in conflict is decided for whole files, by what each side changed since the merge base in total. No
 * file is ever merged line by line. With several merge bases, a side has changed a file when it differs from *any* of
 * them: that may find a conflict too many, but never takes one side's version for granted.
 *
 * [caseInsensitive] says whether the file system takes names that differ only in case, or in Unicode normalisation, for
 * the same one. The latter are always the same on macOS. `Repository.isWorkTreeCaseInsensitive` finds out, once, by
 * looking for `.git` as `.GIT`.
 */
internal class Integrator(
    private val repository: Repository,
    private val identity: CommitIdentity,
    private val caseInsensitive: Boolean,
) {
    private val interrupted = InterruptedIntegration(repository, caseInsensitive)

    /**
     * Integrates [remoteTip], which has been fetched. Call it inside `exclusive`. The working tree must be clean, or
     * this fails. [remoteTip] must build on what the remote had before: after a rewrite, commits that were pushed would
     * be taken for local ones, and put on top of it again.
     *
     * Local commits are put on top of the remote's. They are merged instead when putting them there one by one would
     * lose something: a parent of a merge commit, or a version that a later local commit replaced.
     *
     * With a [resolution] that covers every file in conflict, both are merged with the chosen versions. The merge
     * commit keeps the others in the history.
     *
     * The files change before the branch does. If this fails or is interrupted after the first change, the files are a
     * mix of old and new that isn't a change by anyone. [InterruptedIntegration] finishes it then,
     * before anything else is done: when the clone is opened, at the start of `exclusive`, and here.
     */
    fun integrate(remoteTip: ObjectId, resolution: Resolution? = null): Outcome<Integration, IntegrateError> {
        interrupted.finish().ifError { return it.err() }
        return integrateInto(remoteTip, resolution)
    }

    private fun integrateInto(
        remoteTip: ObjectId,
        resolution: Resolution?,
    ): Outcome<Integration, IntegrateError> = git(OPERATION) {
        val local = headOf(repository)
        val remote = parse(remoteTip)
        val incoming = commits(from = remote, notIn = local)
        if (incoming.isEmpty()) return Integration.Done(pulled = 0).ok()

        interrupted.restoreSystemFiles(local.tree)
        val status = IndexDiff(repository, local, StoreTreeIterator(repository))
        status.setIgnoreSubmoduleMode(IgnoreSubmoduleMode.ALL)
        if (status.diff()) return failure("there are uncommitted changes")

        // These can't be in the clone already, so they would be in the result too. JGit can't handle some of them.
        val invalid = unrepresentableNames(repository, pathsIn(remote.tree), caseInsensitive = false)
        if (invalid.isNotEmpty()) return UnrepresentableNames(invalid).err()

        val bases = mergeBases(local, remote).map { it.tree }
        if (bases.isEmpty()) return failure("the store and the remote have no common history")
        val unpushed = commits(from = local, notIn = remote)
        val clashes = clashes(bases, local.tree, remote.tree)
        val files = conflictedFiles(clashes, bases, local, remote, unpushed, incoming)
        val groups = clashes.zip(files).groupBy({ [clash, _] -> clash.changed }, { [_, file] -> file })
        val sides = groups.mapValues { [path, group] ->
            resolution?.sideFor(path, group) ?: return Integration.Conflicted(files).ok()
        }

        // With the same version of a file in conflict in all three, there is nothing left to disagree about.
        val chosen = sides.mapValues { [_, side] -> if (side == ConflictSide.LOCAL) local.tree else remote.tree }
        val [base, ours, theirs] = listOf(bases.first(), local.tree, remote.tree).map { replace(it, chosen) }
        val tree = merge(base, ours, theirs)
        val names = unrepresentableNames(repository, pathsIn(tree), caseInsensitive)
        if (names.isNotEmpty()) return UnrepresentableNames(names).err()
        if (isSomethingInTheWay(local.tree, tree)) return failure("an untracked file is in the way")

        val replayed = if (clashes.isEmpty()) replay(unpushed.reversed(), remote, tree) else null
        val tip = replayed ?: commit(
            tree,
            listOf(local, remote),
            message = if (clashes.isEmpty()) MERGE_MESSAGE else resolvedMessage(clashes, files, sides),
            author = PersonIdent(identity.name, identity.email),
        )
        deleteSystemFilesInTheWay(local.tree, tree)
        interrupted.begin(local, tip)
        checkOut(local.tree, tree)
        interrupted.end(from = local, tip)
        Integration.Done(pulled = incoming.size)
    }

    /** The files in conflict between the branch and [remoteTip], which has been fetched. This changes nothing. */
    fun conflicts(remoteTip: ObjectId): Outcome<List<ConflictedFile>, GitIoFailure> = git("conflicts") {
        val local = headOf(repository)
        val remote = parse(remoteTip)
        val incoming = commits(from = remote, notIn = local)
        val unpushed = commits(from = local, notIn = remote)
        if (incoming.isEmpty() || unpushed.isEmpty()) return emptyList<ConflictedFile>().ok()
        val bases = mergeBases(local, remote).map { it.tree }
        if (bases.isEmpty()) return failure("the store and the remote have no common history")
        conflictedFiles(clashes(bases, local.tree, remote.tree), bases, local, remote, unpushed, incoming)
    }

    private fun failure(detail: String) = GitIoFailure(OPERATION, detail).err()

    private fun pathsIn(tree: ObjectId): List<String> = files(repository, tree).map { it.path }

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
        if (!readingTrees { merger.merge(ours, theirs) }) throw IOException("The changes could not be merged")
        return merger.resultTreeId
    }

    /**
     * A file that two sides disagree about. [changed] is the path that both changed: that of the file, or of the
     * directory it is in when the other side has a file by that name. [local] and [remote] are what each side has in
     * the file, null when it has no such file.
     */
    private class Clash(val path: String, val changed: String, val local: ObjectId?, val remote: ObjectId?)

    /** The files that both [ours] and [theirs] changed since [bases], and that aren't the same in both now. */
    private fun clashes(bases: List<ObjectId>, ours: ObjectId, theirs: ObjectId): List<Clash> =
        readingTrees { NameConflictTreeWalk(repository).use { walk -> clashes(walk, bases, ours, theirs) } }

    private fun clashes(
        walk: NameConflictTreeWalk,
        bases: List<ObjectId>,
        ours: ObjectId,
        theirs: ObjectId,
    ): List<Clash> = buildList {
        for (tree in listOf(ours, theirs) + bases) {
            val _ = walk.addTree(tree)
        }
        val baseIndices = 2 until walk.treeCount
        fun isFile(index: Int) = walk.getRawMode(index).let { it != 0 && it != FileMode.TREE.bits }
        fun isSame(a: Int, b: Int) = walk.getRawMode(a) == walk.getRawMode(b) && walk.idEqual(a, b)
        fun hasChanged(index: Int) = baseIndices.any { !isSame(index, it) }
        fun hasNewMode(index: Int) = baseIndices.any { walk.getRawMode(index) != walk.getRawMode(it) }

        fun clash(changed: String) = Clash(
            walk.pathString,
            changed,
            local = if (isFile(OURS)) walk.getObjectId(OURS) else null,
            remote = if (isFile(THEIRS)) walk.getObjectId(THEIRS) else null,
        )

        var directory: String? = null // on one side, and a file on the other
        while (walk.next()) {
            val path = walk.pathString
            val top = directory?.takeIf { path.startsWith("$it/") }
            val [inOurs, inTheirs] = isFile(OURS) to isFile(THEIRS)
            when {
                top != null -> if (inOurs || inTheirs) add(clash(changed = top))
                isSame(OURS, THEIRS) || !hasChanged(OURS) || !hasChanged(THEIRS) -> continue
                inOurs && inTheirs -> {
                    val onlyModesDiffer = walk.idEqual(OURS, THEIRS)
                    if (!onlyModesDiffer || hasNewMode(OURS) && hasNewMode(THEIRS)) {
                        add(clash(changed = path))
                    }
                }
                inOurs || inTheirs -> {
                    add(clash(changed = path))
                    directory = path
                }
            }
            if (walk.isSubtree) walk.enterSubtree()
        }
    }

    /**
     * [tree] with what is at each path in [chosen], a file or a directory, replaced by what is there in the tree that
     * the path maps to. None of the paths is inside another.
     */
    private fun replace(tree: ObjectId, chosen: Map<String, ObjectId>): ObjectId {
        if (chosen.isEmpty()) return tree
        fun source(path: String): ObjectId? = (path.parents() + path).firstNotNullOfOrNull { chosen[it] }
        // With several merge bases, one can have a file where the others have a directory.
        val directories = chosen.keys.flatMapTo(HashSet()) { it.parents() }

        val index = DirCache.newInCore()
        val builder = index.builder()
        fun addFrom(from: ObjectId, isWanted: (String) -> Boolean) = TreeWalk(repository).use { walk ->
            val _ = walk.addTree(from)
            walk.isRecursive = true
            while (walk.next()) {
                if (!isWanted(walk.pathString)) continue
                val entry = DirCacheEntry(walk.rawPath)
                entry.fileMode = walk.getFileMode(0)
                entry.setObjectId(walk.getObjectId(0))
                builder.add(entry)
            }
        }
        readingTrees {
            addFrom(tree) { source(it) == null && it !in directories }
            for (from in chosen.values.toSet()) addFrom(from) { source(it) == from }
        }
        builder.finish()
        return repository.newObjectInserter().use { inserter -> index.writeTree(inserter).also { inserter.flush() } }
    }

    /**
     * Names each of [files], which [clashes] became, by its entry if it is one. The names may come from the remote, so
     * they are made safe to show.
     */
    private fun resolvedMessage(
        clashes: List<Clash>,
        files: List<ConflictedFile>,
        sides: Map<String, ConflictSide>,
    ): String {
        val lines = clashes.zip(files)
            .map { [clash, file] -> (file.entry?.path ?: file.path) to sides.getValue(clash.changed) }
            .sortedBy { [name, _] -> name }
            .map { [name, side] ->
                val kept = if (side == ConflictSide.LOCAL) "local" else "remote"
                "Keep $kept ${printable(name)}."
            }
        return "$RESOLVED_MESSAGE\n\n${lines.joinToString("\n")}"
    }

    private fun conflictedFiles(
        clashes: List<Clash>,
        bases: List<ObjectId>,
        local: RevCommit,
        remote: RevCommit,
        unpushed: List<RevCommit>,
        incoming: List<RevCommit>,
    ): List<ConflictedFile> {
        val renamedHere = renames(clashes.filter { it.local == null }, bases, local.tree)
        val renamedThere = renames(clashes.filter { it.remote == null }, bases, remote.tree)
        return clashes.map {
            ConflictedFile(
                it.path,
                ConflictVersion(it.local?.name, changedAt(it.changed, unpushed), renamedHere[it.path]),
                ConflictVersion(it.remote?.name, changedAt(it.changed, incoming), renamedThere[it.path]),
            )
        }
    }

    /**
     * Where the entries among [gone], which [side] doesn't have, are in it now: in a new file with exactly the content
     * that they had. Encrypting something twice never gives the same, so no other entry has that by chance.
     */
    private fun renames(gone: List<Clash>, bases: List<ObjectId>, side: ObjectId): Map<String, String> {
        if (gone.none { it.path.isEntry() }) return emptyMap()
        val before = bases.flatMap { files(repository, it) }
        val oldPaths = before.mapTo(HashSet()) { it.path }
        val added = files(repository, side).filter { it.path !in oldPaths && it.path.isEntry() }
        return buildMap {
            for (clash in gone) {
                if (!clash.path.isEntry()) continue
                val contents = before.filter { it.path == clash.path }.map { it.id }
                added.firstOrNull { it.id in contents }?.let { put(clash.path, it.path) }
            }
        }
    }

    private fun String.isEntry() = endsWith(".gpg")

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
        // Not from the committer, which is null when a remote's commit is malformed.
        return Instant.fromEpochSeconds(commit.commitTime.toLong())
    }

    private fun version(path: String, commit: RevCommit): Pair<Int, ObjectId>? =
        readingTrees {
            TreeWalk.forPath(repository, path, commit.tree)?.use { it.getRawMode(0) to it.getObjectId(0) }
        }

    /**
     * Whether checking out [new] would replace something that isn't in [old], the tree that is checked out. JGit looks
     * out for this too, but not for files that are ignored.
     */
    private fun isSomethingInTheWay(old: ObjectId, new: ObjectId): Boolean {
        val root = repository.workTree.toPath()
        val oldPaths = files(repository, old).map { it.path }.toSet()
        val tracked = oldPaths.mapTo(HashSet()) { nameKey(it, caseInsensitive) }
        fun isTracked(path: String) = nameKey(path, caseInsensitive) in tracked

        return files(repository, new).filter { it.path !in oldPaths }.any { [path, id] ->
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
                else -> !isTracked(path) && !hasContent(file, id) && !isReplaceableSystemFile(path)
            }
        }
    }

    /** Those that aren't committed here, and that [new] has a version of. JGit wouldn't replace them. */
    private fun deleteSystemFilesInTheWay(old: ObjectId, new: ObjectId) {
        val oldPaths = files(repository, old).map { it.path }.toSet()
        for ([path] in files(repository, new)) if (path !in oldPaths && isReplaceableSystemFile(path)) {
            Files.delete(repository.workTree.toPath().resolve(path))
        }
    }

    private fun isReplaceableSystemFile(path: String) = isSystemFile(path) &&
        Files.isRegularFile(repository.workTree.toPath().resolve(path), LinkOption.NOFOLLOW_LINKS)

    private fun isOtherThanDirectory(path: Path) =
        Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

    private fun hasContent(file: Path, id: ObjectId): Boolean =
        Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && contentId(file) == id

    /** Changes the files and the index from [old] to [new], and makes that durable. */
    private fun checkOut(old: ObjectId, new: ObjectId) {
        val files = StoreTreeIterator(repository)
        val checkout = DirCacheCheckout(repository, old, repository.lockDirCache(), new, files)
        checkout.setFailOnConflict(true)
        if (!checkout.checkout()) throw IOException("Not everything could be checked out")
        forceFiles(repository, checkout.updated.keys + checkout.removed)
        force(repository.indexFile.toPath())
    }

    private companion object {
        const val OPERATION = "integrate"
        const val MERGE_MESSAGE = "Merge remote changes."
        const val RESOLVED_MESSAGE = "Resolve sync conflict."

        /** The trees in the walk of [clashes]. The merge bases come after them. */
        const val OURS = 0
        const val THEIRS = 1
    }
}

/**
 * Those of [paths], the files of a tree, that this system can't have, or can't have at the same time, sorted. For
 * directories that are the same to it, those are the names of the directories, not of what is in them.
 *
 * Git's `core.protectNTFS` and `core.protectHFS` make this as strict as Windows and macOS are. Unlike in git, they are
 * off by default elsewhere, because such names are valid entries there.
 */
internal fun unrepresentableNames(
    repository: Repository,
    paths: Collection<String>,
    caseInsensitive: Boolean,
): List<String> {
    val system = SystemReader.getInstance()
    val config = repository.config
    val checker = ObjectChecker()
        .setSafeForWindows(system.isWindows || config.getBoolean("core", "protectNTFS", false))
        .setSafeForMacOS(system.isMacOS || config.getBoolean("core", "protectHFS", false))
    val root = repository.workTree.toPath()

    val invalid = paths.filterNot { path ->
        try {
            checker.checkPath(path)
            val _ = root.resolve(path)
            path.split('/').none { isTooLong(root, it) }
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

/**
 * Whether the file system of [root] refuses [name] for its length, which not every system counts alike. It is only
 * asked about names that are long to any of them. The name is looked for in [root], where nothing needs to have it.
 */
private fun isTooLong(root: Path, name: String): Boolean {
    if (name.length <= 40) return false // at most 120 bytes
    return try {
        val _ = attributesOf(root.resolve(name))
        false
    } catch (e: AccessDeniedException) {
        throw e // says nothing about the name
    } catch (_: FileSystemException) {
        true
    }
}

/**
 * Paths with the same key are the same file. File systems don't agree on every letter when [caseInsensitive]. This
 * rather takes two names for the same than lets one overwrite the other. On macOS, names that differ in Unicode
 * normalisation are the same also when case matters.
 */
internal fun nameKey(
    path: String,
    caseInsensitive: Boolean,
    isMacOS: Boolean = SystemReader.getInstance().isMacOS,
): String {
    if (!caseInsensitive && !isMacOS) return path
    val normalized = Normalizer.normalize(path, Normalizer.Form.NFD)
    if (!caseInsensitive) return normalized
    return Normalizer.normalize(normalized.uppercase().lowercase(), Normalizer.Form.NFD)
}
