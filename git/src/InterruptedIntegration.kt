package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.files.PrivateFile
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import org.eclipse.jgit.dircache.Checkout
import org.eclipse.jgit.dircache.DirCacheCheckout.CheckoutMetadata
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.TreeWalk
import java.io.BufferedInputStream
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Makes sure that an integration, or a change of the app's own, that has begun to change files is finished, also after
 * a crash or a full disk. What it did to the files would otherwise be taken for changes that something else made.
 *
 * The tip that the branch is going to get is kept in a ref, from before the first file changes until the branch has
 * moved. It also protects the commits. The ref is local: fetching and pushing name the refs they are about, and this
 * is never one of them.
 *
 * [caseInsensitive] is as for [Integrator], and [beforeStep] as for [OwnChange].
 */
internal class InterruptedIntegration(
    private val repository: Repository,
    private val caseInsensitive: Boolean,
    private val beforeStep: (ChangeStep) -> Unit = {},
) {
    /** What has begun. [ref] is where its tip is kept, and [reason] is for the log of the branch. */
    enum class Kind(val ref: String, val reason: String, val operation: String) {
        /** From [Integrator]. A file that is missing was deleted by someone, and the files are as git makes them. */
        SYNC("refs/passkmp/integrating", "integrate", "finish integration"),

        /**
         * From [OwnChange]: one commit on top of the branch. A file that it changes is written also when it is missing,
         * as the user has saved it. The files, and new folders, are only accessible to their owner.
         */
        OWN_CHANGE("refs/passkmp/changing", "commit", "save"),
    }

    private val root: Path = repository.workTree.toPath()

    /** Whether something has begun that isn't finished. */
    fun hasBegun(): Boolean = Kind.entries.any { repository.exactRef(it.ref) != null }

    /** Records durably that the branch is to become [tip]. Throws `IOException` when it can't. */
    fun begin(tip: ObjectId, kind: Kind = Kind.SYNC) {
        val gitDirectory = repository.directory.toPath()
        forceDirectory(gitDirectory) // as for moveBranch
        val result = repository.updateRef(kind.ref).apply {
            setNewObjectId(tip)
            disableRefLog()
        }.forceUpdate()
        if (result !in RECORDED) throw IOException("The integration could not be recorded: $result")
        for (directory in kind.ref.parents().reversed()) forceDirectory(gitDirectory.resolve(directory))
    }

    /** Moves the branch from [from] to [tip], now that the files are in place. Throws `IOException` when it can't. */
    fun end(from: ObjectId, tip: ObjectId, kind: Kind = Kind.SYNC) {
        beforeStep(ChangeStep.MOVE_BRANCH)
        val result = moveBranch(repository, from, tip, kind.reason, force = kind == Kind.SYNC)
        if (result != RefUpdate.Result.FORCED && result != RefUpdate.Result.FAST_FORWARD) {
            throw IOException("The branch could not be updated: $result")
        }
        forget(kind)
    }

    private fun forget(kind: Kind) {
        beforeStep(ChangeStep.FORGET)
        val result = repository.updateRef(kind.ref).apply { isForceUpdate = true }.delete()
        if (result != RefUpdate.Result.FORCED) throw IOException("The integration could not be ended: $result")
        forceDirectory(repository.directory.toPath().resolve(Constants.R_REFS))
    }

    /**
     * Finishes what was interrupted, if anything was. Call it before looking at the files for changes.
     *
     * A file that has the version from before, or the new one, gets the new one. Being absent is a version too. Any
     * other file was changed by someone since. It is left as it is, and becomes an uncommitted change on top of the new
     * tip, as does an untracked file that is in the way.
     *
     * This can itself be interrupted anywhere, and run again.
     */
    fun finish(): Outcome<Unit, GitIoFailure> {
        // Never both, as each begins only when nothing else has.
        for (kind in Kind.entries) finish(kind).ifError { return it.err() }
        return Unit.ok()
    }

    private fun finish(kind: Kind): Outcome<Unit, GitIoFailure> = git(kind.operation) {
        val tip = repository.exactRef(kind.ref)?.objectId ?: return Unit.ok()
        RevWalk(repository).use { walk ->
            val head = walk.parseCommit(headOf(repository))
            val new = walk.parseCommit(tip)
            if (walk.isMergedInto(new, head)) {
                forget(kind)
            } else {
                // The branch would lose that commit.
                if (kind == Kind.OWN_CHANGE && head != new.parents.single()) {
                    throw IOException("Something else has made a commit in the store since")
                }
                updateFiles(head.tree, new.tree, kind)
                beforeStep(ChangeStep.REPLACE_INDEX)
                replaceIndex(repository, new.tree)
                end(from = head, tip = new, kind)
            }
        }
    }

    private fun updateFiles(oldTree: ObjectId, newTree: ObjectId, kind: Kind) {
        // There is nothing on disk of a submodule but its directory.
        val [submodules, newFiles] = files(repository, newTree).partition { it.mode == FileMode.GITLINK }
        val new = newFiles.associate { it.path to it.id }
        val old = files(repository, oldTree).filter { it.mode != FileMode.GITLINK }.associate { it.path to it.id }
        val changed = (old.keys + new.keys).filter { old[it] != new[it] }
        val renamed = caseRenames(old.keys - new.keys, new.keys - old.keys)

        val done = mutableListOf<String>()
        // In this order, as a new file may need the place of an old directory, or the other way around.
        for (path in (changed - new.keys - renamed.values.toSet()).sortedDescending()) {
            beforeStep(ChangeStep.CHANGE_FILE)
            if (deleteOld(path, old.getValue(path))) done += path
        }
        // All of these before the first new file. While a directory has a file left, a case-insensitive system keeps
        // its old name for the new files too, and the next commit would undo the renaming.
        val changedSince = renamed.filterNot { [path, oldPath] ->
            listOf(path, oldPath).all { isReplaceable(it, old.getValue(oldPath), new.getValue(path), kind) }
        }.keys
        for ([path, oldPath] in renamed) {
            if (path in changedSince) continue
            val _ = Files.deleteIfExists(root.resolve(oldPath))
            deleteEmptyParents(oldPath)
            done += oldPath
        }
        val written = changed.filter { it in new && it !in changedSince }.toSet()
        val checkout = Checkout(repository)
        TreeWalk(repository).use { walk ->
            val _ = walk.addTree(newTree)
            walk.isRecursive = true
            while (walk.next()) {
                val path = walk.pathString
                if (path !in written) continue
                if (!isReplaceable(path, old[path], new.getValue(path), kind)) continue
                beforeStep(ChangeStep.CHANGE_FILE)
                if (!hasContent(root.resolve(path), new.getValue(path))) {
                    when (kind) {
                        Kind.SYNC -> checkout.write(walk)
                        Kind.OWN_CHANGE -> writePrivate(path, new.getValue(path))
                    }
                }
                done += path
            }
        }
        for (submodule in submodules) {
            if (kind == Kind.SYNC && !isBlocked(submodule.path) && attributesOf(root.resolve(submodule.path)) == null) {
                val _ = Files.createDirectories(root.resolve(submodule.path))
            }
        }
        // All of them, as the interrupted checkout may not have come to that.
        forceFiles(repository, done)
    }

    /**
     * The new names that are an old name in another case, with that old name. On a case-insensitive system, both lead
     * to the same file.
     */
    private fun caseRenames(removed: Set<String>, added: Set<String>): Map<String, String> {
        if (!caseInsensitive) return emptyMap()
        val byKey = removed.associateBy { nameKey(it, caseInsensitive) }
        return buildMap { for (path in added) byKey[nameKey(path, caseInsensitive)]?.let { put(path, it) } }
    }

    /** Deletes the file at [path] if it still is [old]. Returns false when something else is there. */
    private fun deleteOld(path: String, old: ObjectId): Boolean {
        if (isBlocked(path)) return true
        val file = root.resolve(path)
        val attributes = attributesOf(file)
        if (attributes != null && !attributes.isDirectory) {
            if (!isVersion(path, attributes, old)) return false // also a system file, which is no change then
            Files.delete(file)
        }
        // Also when the file was gone, as that may be how far this came the last time.
        deleteEmptyParents(path)
        return true
    }

    private fun deleteEmptyParents(path: String) {
        for (directory in path.parents().reversed()) {
            try {
                Files.delete(root.resolve(directory))
            } catch (_: NoSuchFileException) {
                continue
            } catch (_: DirectoryNotEmptyException) {
                return
            }
        }
    }

    /**
     * Whether the file at [path], which is [old] in the last commit, can become [new] in a change of the app's own
     * without losing anything. Null is for no file.
     */
    fun canFollow(path: String, old: ObjectId?, new: ObjectId?): Boolean {
        if (new != null) return isReplaceable(path, old, new, Kind.OWN_CHANGE)
        if (isBlocked(path)) return true
        val attributes = attributesOf(root.resolve(path))
        return attributes == null || attributes.isDirectory || old != null && isVersion(path, attributes, old)
    }

    /** Whether the file at [path] is [id], or missing when that is null. */
    fun isAs(path: String, id: ObjectId?): Boolean {
        val attributes = if (isBlocked(path)) null else attributesOf(root.resolve(path))
        return if (attributes == null || id == null) attributes == null && id == null
        else isVersion(path, attributes, id)
    }

    /** Whether the file at [path], which was [old] before, can become [new] without losing anything. */
    private fun isReplaceable(path: String, old: ObjectId?, new: ObjectId, kind: Kind): Boolean {
        if (isBlocked(path)) return false
        // JGit deletes a file before it writes the new one on a case-insensitive system.
        val mayBeAbsent = old == null || caseInsensitive || kind == Kind.OWN_CHANGE || isSystemFile(path)
        val attributes = attributesOf(root.resolve(path))
        return when {
            attributes == null -> mayBeAbsent
            attributes.isDirectory -> mayBeAbsent && hasNoFiles(root.resolve(path))
            attributes.isRegularFile && isSystemFile(path) -> true
            else -> isVersion(path, attributes, new) || old != null && isVersion(path, attributes, old)
        }
    }

    /** Whether there is a file where [path] needs a directory. */
    private fun isBlocked(path: String): Boolean =
        path.parents().any { attributesOf(root.resolve(it))?.isDirectory == false }

    private fun hasNoFiles(directory: Path): Boolean = Files.walk(directory).use { inside ->
        inside.toList().all { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
    }

    /**
     * Whether the file at [path] is what git writes for [id]. In other files than entries, git may have converted the
     * line endings, by rules that the integration may have changed.
     */
    private fun isVersion(path: String, attributes: BasicFileAttributes, id: ObjectId): Boolean {
        if (!attributes.isRegularFile) return false
        val file = root.resolve(path)
        return contentId(file) == id || !path.endsWith(".gpg") && differsOnlyInLineEndings(file, id)
    }

    /** Reads both as streams, since JGit refuses to load a large object at once. */
    private fun differsOnlyInLineEndings(file: Path, id: ObjectId): Boolean =
        Files.newInputStream(file).buffered().use { content ->
            repository.open(id, Constants.OBJ_BLOB).openStream().buffered().use { expected ->
                var byte: Int
                do {
                    byte = content.readWithoutCrLf()
                    if (byte != expected.readWithoutCrLf()) return false
                } while (byte != -1)
                true
            }
        }

    /** The next byte, with only the LF of a CRLF. -1 at the end. */
    private fun BufferedInputStream.readWithoutCrLf(): Int {
        val byte = read()
        if (byte != '\r'.code) return byte
        mark(1)
        if (read() == '\n'.code) return '\n'.code
        reset()
        return byte
    }

    /**
     * Puts back the system files that [tree], the last commit's, has, and that the system has changed or deleted since.
     * They are no change, but integrating takes files that aren't as committed for one.
     */
    fun restoreSystemFiles(tree: ObjectId) {
        val checkout = Checkout(repository)
        TreeWalk(repository).use { walk ->
            val _ = walk.addTree(tree)
            walk.isRecursive = true
            while (walk.next()) {
                val path = walk.pathString
                if (!isSystemFile(path) || walk.getFileMode(0) == FileMode.GITLINK || isBlocked(path)) continue
                val attributes = attributesOf(root.resolve(path))
                val isChanged = attributes == null ||
                    attributes.isRegularFile && !isVersion(path, attributes, walk.getObjectId(0))
                if (isChanged) checkout.write(walk)
            }
        }
    }

    private fun hasContent(file: Path, id: ObjectId): Boolean =
        attributesOf(file)?.isRegularFile == true && contentId(file) == id

    /** Writes the file that [walk] is at. JGit makes a temp file and moves it into place. */
    private fun Checkout.write(walk: TreeWalk) {
        val entry = DirCacheEntry(walk.pathString)
        entry.fileMode = walk.getFileMode(0)
        entry.setObjectId(walk.getObjectId(0))
        val metadata = CheckoutMetadata(walk.getCheckoutEolStreamType(0), walk.getSmudgeCommand(0))
        checkout(entry, metadata, walk.objectReader, walk.pathString)
    }

    /** Writes the content as it is, without converting anything. There may be empty directories in its place. */
    private fun writePrivate(path: String, id: ObjectId) {
        val file = root.resolve(path)
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
            Files.walk(file).use { it.toList() }.reversed().forEach(Files::delete)
        }
        PrivateFile(file).write(repository.open(id, Constants.OBJ_BLOB).getCachedBytes(Int.MAX_VALUE))
    }

    private companion object {
        val RECORDED = setOf(
            RefUpdate.Result.NEW, RefUpdate.Result.FORCED, RefUpdate.Result.FAST_FORWARD, RefUpdate.Result.NO_CHANGE,
        )
    }
}
