package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.git.transport.printable
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.Repository
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.io.path.invariantSeparatorsPathString

/** [moved] files are in [directory] now, under the names they had. [restored] files are back. */
data class SetAside(val directory: Path, val moved: List<String>, val restored: List<String>)

/**
 * Takes what something else than the app did to the files back, inside `exclusive`. No content is lost: what is in a
 * file goes to another directory before the version of the last commit is written, and neither replaces a file. When one
 * can't be moved, it stays where it is, and so does what is in its way. The others are still put back.
 *
 * [rename] moves a file within a file system in one step, or throws [AtomicMoveNotSupportedException]. Tests replace it.
 */
internal class OutsideChanges(
    private val repository: Repository,
    private val interrupted: InterruptedIntegration,
    private val rename: (Path, Path) -> Unit = { from, to -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE) },
) {
    private val root: Path = repository.workTree.toPath()

    /** As `GitStoreRepository.setAsideOutsideChanges`. */
    fun setAside(directory: Path): Outcome<SetAside, GitIoFailure> {
        require(!directory.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) {
            "what is moved must leave the store"
        }
        // What the app itself was doing would look like a change from outside.
        interrupted.finish().ifError { return it.err() }

        val moved = mutableListOf<String>()
        val restored = mutableListOf<String>()
        val problems = mutableListOf<String>()
        var hasCopies = false
        git(OPERATION) {
            val head = headOf(repository).tree
            // What was staged says how some of the files are looked at.
            replaceIndex(repository, head)
            val committed = files(repository, head).filter { it.mode != FileMode.GITLINK }.associate { it.path to it.id }
            // Putting `.gitattributes` or `.gitignore` back can change which files differ.
            for (round in 0..MAX_ROUNDS) {
                val changed = changes()
                if (changed.isEmpty()) break
                if (round == MAX_ROUNDS) problems += "The file ${printable(changed.first())} was changed again"
                if (problems.isNotEmpty()) break

                val moving = changed.flatMap { inTheWay(it, it in committed) }.distinct()
                // What needs no moving is put back also without it.
                val canMove = moving.isEmpty() || make(directory, problems)
                if (canMove) for (path in moving) attempt(path, "can't be moved", problems) {
                    // Someone may have deleted it since, or it has two names where case doesn't matter.
                    if (attributesOf(root.resolve(path)) == null) return@attempt
                    moveAside(root.resolve(path), directory.resolve(path), onCopied = { hasCopies = true })
                    moved += path
                }
                forceMoves(moving, directory)
                for (path in moving) interrupted.deleteEmptyParents(path)

                val missing = changed.filter { it in committed && isFree(it) }
                for (path in missing) attempt(path, "can't be put back", problems) {
                    putBack(path, committed.getValue(path))
                    restored += path
                }
                forceFiles(repository, restored)
            }
        }.ifError { problems += it.detail }

        if (problems.isEmpty()) return SetAside(directory, moved.sorted(), restored.sorted()).ok()
        val more = if (problems.size > 1) ", and ${problems.size - 1} more" else ""
        val where = when {
            // Also when the file itself is still there, as it may be another by now.
            hasCopies -> "What was moved or copied is in ${printable("$directory")}"
            moved.isEmpty() -> "No file was moved"
            else -> "What was moved is in ${printable("$directory")}"
        }
        return GitIoFailure(OPERATION, "${problems.first()}$more. $where.").err()
    }

    /** What keeps a sync from starting. In the directories of submodules, those are only what the app would read. */
    private fun changes(): List<String> = changedFiles(repository) + submodules(repository)
        .filter { Files.isDirectory(root.resolve(it), LinkOption.NOFOLLOW_LINKS) }
        .flatMap(::filesIn)
        .filter { Constants.DOT_GIT !in it.split('/') && (it.endsWith(".gpg") || it.endsWith("/.gpg-id")) }

    /** Whether nothing is at [path], other than a directory, which may be empty. */
    private fun isFree(path: String): Boolean =
        !interrupted.isBlocked(path) && attributesOf(root.resolve(path)).let { it == null || it.isDirectory }

    /**
     * The files to move before the one at [path] can be as in the last commit: itself, or when that [has][isCommitted]
     * one, also those in a directory in its place, or one that is where it needs a directory. Some may be ignored.
     */
    private fun inTheWay(path: String, isCommitted: Boolean): List<String> {
        val blocking = path.parents().firstOrNull { attributesOf(root.resolve(it))?.isDirectory == false }
        if (blocking != null) return if (isCommitted) listOf(blocking) else emptyList()
        val attributes = attributesOf(root.resolve(path)) ?: return emptyList()
        return when {
            !attributes.isDirectory -> listOf(path)
            isCommitted -> filesIn(path)
            else -> emptyList()
        }
    }

    private fun filesIn(directory: String): List<String> = buildList {
        val _ = Files.walkFileTree(root.resolve(directory), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                add(root.relativize(file).invariantSeparatorsPathString)
                return FileVisitResult.CONTINUE
            }
        })
    }

    /**
     * Makes [directory], and returns whether it is there. When it can't be made, that is added to [problems], in the
     * same words each time: [directory] itself has another name then, and the one that it is in is what can't be used.
     */
    private fun make(directory: Path, problems: MutableList<String>): Boolean {
        git(OPERATION) { createPrivate(directory) }.ifError {
            val folder = printable("${directory.parent}")
            problems += "The folder $folder can't be used (${it.detail.replace(printable("$directory"), folder)})"
            return false
        }
        return true
    }

    /** Does [step], for one file. When that fails, it is added to [problems], and the other files go on. */
    private inline fun attempt(path: String, failure: String, problems: MutableList<String>, step: () -> Unit) {
        git(OPERATION, step).ifError { problems += "The file ${printable(path)} $failure (${it.detail})" }
    }

    /**
     * Moves [file] to [target], in the directory that only the owner can access. Neither a crash nor an error loses the
     * content: it is in one of the places at any moment. Nothing at [target] is replaced. [onCopied] is called once
     * there is a copy at [target] that stays, whatever happens to [file] after that.
     */
    private fun moveAside(file: Path, target: Path, onCopied: () -> Unit) {
        createPrivate(target.parent)
        // Only this app uses the directory, so nothing gets there after this.
        if (attributesOf(target) != null) throw FileAlreadyExistsException("$target")
        try {
            rename(file, target)
        } catch (_: AtomicMoveNotSupportedException) {
            return copyAside(file, target, onCopied)
        }
        try {
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) makePrivate(target)
        } catch (_: IOException) {
            // It isn't the user's own file. It has been moved, and its directory keeps others out.
        }
    }

    /** Makes it durable that the files at [paths] have left for [directory]. */
    private fun forceMoves(paths: List<String>, directory: Path) {
        val parents = paths.flatMapTo(LinkedHashSet()) { it.parents() }.reversed()
        for (parent in parents.map(directory::resolve)) if (Files.isDirectory(parent)) forceDirectory(parent)
        for (each in listOfNotNull(directory, directory.parent, directory.parent?.parent)) forceDirectory(each)
        for (parent in parents) forceDirectory(root.resolve(parent))
        forceDirectory(root)
    }

    /** To another file system: [file] is deleted when the copy is on the disk, unless it was changed meanwhile. */
    private fun copyAside(file: Path, target: Path, onCopied: () -> Unit) {
        val attributes = attributesOf(file) ?: throw IOException("It is gone")
        if (attributes.isSymbolicLink) {
            val leadsTo = Files.readSymbolicLink(file)
            val _ = Files.createSymbolicLink(target, leadsTo)
            onCopied()
            forceDirectory(target.parent)
            if (Files.readSymbolicLink(file) != leadsTo) throw IOException("It was changed meanwhile")
            return Files.delete(file)
        }
        if (!attributes.isRegularFile) throw IOException("It isn't an ordinary file")
        Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { content ->
            writeNew(target) { content.transferTo(it) }
        }
        onCopied()
        val _ = Files.setLastModifiedTime(target, attributes.lastModifiedTime())
        forceDirectory(target.parent)
        // The copy stays in any case: when the file is gone by now, there is nothing else.
        if (attributesOf(file)?.isRegularFile != true || contentId(file) != contentId(target)) {
            throw IOException("It was changed meanwhile")
        }
        Files.delete(file)
    }

    /** Writes [id] to the file at [path], where nothing may be. As for what the app saves, only its owner can read it. */
    private fun putBack(path: String, id: ObjectId) {
        val file = root.resolve(path)
        if (interrupted.isBlocked(path)) throw IOException("There is a file where it needs a folder")
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
            // They are empty, or this throws.
            Files.walk(file).use { it.toList() }.reversed().forEach(Files::delete)
        }
        createPrivate(file.parent)
        // A name that StoreTreeIterator ignores, however long the file's own is.
        val temporary = file.resolveSibling(".restored.tmp-${UUID.randomUUID()}")
        try {
            writeNew(temporary) { repository.open(id, Constants.OBJ_BLOB).copyTo(it) }
            place(temporary, file)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /** Gives [temporary] the name [file], unless something has that. */
    private fun place(temporary: Path, file: Path) {
        try {
            // Unlike a rename, this never replaces anything.
            val _ = Files.createLink(file, temporary)
            return
        } catch (e: FileAlreadyExistsException) {
            throw e
        } catch (_: UnsupportedOperationException) {
        } catch (_: IOException) {
        }
        // A file system without hard links. This looks first, and throws if something is there.
        val _ = Files.move(temporary, file)
    }

    /** Makes [file], which mustn't exist, and forces it to the disk. It is deleted again when that fails. */
    private fun writeNew(file: Path, write: (OutputStream) -> Unit) {
        val _ = Files.createFile(file, *ownerOnly(file, "rw-------"))
        var isWritten = false
        try {
            FileChannel.open(file, StandardOpenOption.WRITE).use { channel ->
                val output = Channels.newOutputStream(channel)
                write(output)
                output.flush()
                channel.force(true)
            }
            isWritten = true
        } finally {
            if (!isWritten) Files.deleteIfExists(file)
        }
    }

    /** Creates [directory] and the missing ones above it. Those that are there keep their mode. */
    private fun createPrivate(directory: Path) {
        if (!Files.isDirectory(directory)) {
            val _ = Files.createDirectories(directory, *ownerOnly(directory, "rwx------"))
        }
    }

    private fun makePrivate(file: Path) {
        if ("posix" !in file.fileSystem.supportedFileAttributeViews()) return
        val _ = Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    }

    private fun ownerOnly(path: Path, permissions: String): Array<FileAttribute<*>> =
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)))
        } else {
            emptyArray()
        }

    private companion object {
        const val OPERATION = "put the files back"
        const val MAX_ROUNDS = 3
    }
}
