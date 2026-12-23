package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.GitIoFailure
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
 * Makes sure that an integration that has begun to change files is finished, also after a crash or a full disk. What it
 * did to the files would otherwise be taken for changes the user made, and undo what the remote does later.
 *
 * The tip that the branch is going to get is kept in a ref, from before the first file changes until the branch has
 * moved. It also protects the commits. The ref is local: fetching and pushing name the refs they are about, and this
 * is never one of them.
 *
 * [caseInsensitive] is as for [Integrator].
 */
internal class InterruptedIntegration(private val repository: Repository, private val caseInsensitive: Boolean) {
    private val root: Path = repository.workTree.toPath()

    /** Records durably that the branch is to become [tip]. Throws `IOException` when it can't. */
    fun begin(tip: ObjectId) {
        val gitDirectory = repository.directory.toPath()
        forceDirectory(gitDirectory) // as for moveBranch
        val result = repository.updateRef(REF).apply {
            setNewObjectId(tip)
            disableRefLog()
        }.forceUpdate()
        if (result !in RECORDED) throw IOException("The integration could not be recorded: $result")
        for (directory in REF.parents().reversed()) forceDirectory(gitDirectory.resolve(directory))
    }

    /** Moves the branch from [from] to [tip], now that the files are in place. Throws `IOException` when it can't. */
    fun end(from: ObjectId, tip: ObjectId) {
        val result = moveBranch(repository, from, tip, reason = "integrate", force = true)
        if (result != RefUpdate.Result.FORCED && result != RefUpdate.Result.FAST_FORWARD) {
            throw IOException("The branch could not be updated: $result")
        }
        forget()
    }

    private fun forget() {
        val result = repository.updateRef(REF).apply { isForceUpdate = true }.delete()
        if (result != RefUpdate.Result.FORCED) throw IOException("The integration could not be ended: $result")
        forceDirectory(repository.directory.toPath().resolve(Constants.R_REFS))
    }

    /**
     * Finishes the integration that was interrupted, if there is one. Call it before looking at the files for changes.
     *
     * A file that has the version from before the integration, or the new one, gets the new one. Being absent is a
     * version too. Any other file was changed by someone since. It is left as it is, and becomes an uncommitted change
     * on top of the new tip, as does an untracked file that is in the way.
     *
     * This can itself be interrupted anywhere, and run again.
     */
    fun finish(): Outcome<Unit, GitIoFailure> = git("finish integration") {
        val tip = repository.exactRef(REF)?.objectId ?: return Unit.ok()
        RevWalk(repository).use { walk ->
            val head = walk.parseCommit(repository.resolve(Constants.HEAD))
            val new = walk.parseCommit(tip)
            if (walk.isMergedInto(new, head)) {
                forget()
            } else {
                updateFiles(head.tree, new.tree)
                replaceIndex(repository, new.tree)
                end(from = head, tip = new)
            }
        }
    }

    private fun updateFiles(oldTree: ObjectId, newTree: ObjectId) {
        // There is nothing on disk of a submodule but its directory.
        val [submodules, newFiles] = files(repository, newTree).partition { it.mode == FileMode.GITLINK }
        val new = newFiles.associate { it.path to it.id }
        val old = files(repository, oldTree).filter { it.mode != FileMode.GITLINK }.associate { it.path to it.id }
        val changed = (old.keys + new.keys).filter { old[it] != new[it] }
        val renamed = caseRenames(old.keys - new.keys, new.keys - old.keys)

        val done = mutableListOf<String>()
        // In this order, as a new file may need the place of an old directory, or the other way around.
        for (path in (changed - new.keys - renamed.values.toSet()).sortedDescending()) {
            if (deleteOld(path, old.getValue(path))) done += path
        }
        // All of these before the first new file. While a directory has a file left, a case-insensitive system keeps
        // its old name for the new files too, and the next commit would undo the renaming.
        val changedSince = renamed.filterNot { [path, oldPath] ->
            listOf(path, oldPath).all { isReplaceable(it, old.getValue(oldPath), new.getValue(path)) }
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
                if (!isReplaceable(path, old[path], new.getValue(path))) continue
                if (!hasContent(root.resolve(path), new.getValue(path))) checkout.write(walk)
                done += path
            }
        }
        for (submodule in submodules) {
            if (!isBlocked(submodule.path) && attributes(root.resolve(submodule.path)) == null) {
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
        val attributes = attributes(file)
        if (attributes != null && !attributes.isDirectory) {
            if (!isVersion(path, attributes, old)) return false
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

    /** Whether the file at [path], which was [old] before, can become [new] without losing anything. */
    private fun isReplaceable(path: String, old: ObjectId?, new: ObjectId): Boolean {
        if (isBlocked(path)) return false
        // JGit deletes a file before it writes the new one on a case-insensitive system.
        val mayBeAbsent = old == null || caseInsensitive
        val attributes = attributes(root.resolve(path))
        return when {
            attributes == null -> mayBeAbsent
            attributes.isDirectory -> mayBeAbsent && hasNoFiles(root.resolve(path))
            else -> isVersion(path, attributes, new) || old != null && isVersion(path, attributes, old)
        }
    }

    /** Whether there is a file where [path] needs a directory. */
    private fun isBlocked(path: String): Boolean =
        path.parents().any { attributes(root.resolve(it))?.isDirectory == false }

    /** Null when there is nothing at [path]. Throws when that can't be told, or a file could be taken for deleted. */
    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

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

    private fun hasContent(file: Path, id: ObjectId): Boolean =
        attributes(file)?.isRegularFile == true && contentId(file) == id

    /** Writes the file that [walk] is at. JGit makes a temp file and moves it into place. */
    private fun Checkout.write(walk: TreeWalk) {
        val entry = DirCacheEntry(walk.pathString)
        entry.fileMode = walk.getFileMode(0)
        entry.setObjectId(walk.getObjectId(0))
        val metadata = CheckoutMetadata(walk.getCheckoutEolStreamType(0), walk.getSmudgeCommand(0))
        checkout(entry, metadata, walk.objectReader, walk.pathString)
    }

    private companion object {
        const val REF = "refs/passkmp/integrating"
        val RECORDED = setOf(
            RefUpdate.Result.NEW, RefUpdate.Result.FORCED, RefUpdate.Result.FAST_FORWARD, RefUpdate.Result.NO_CHANGE,
        )
    }
}
