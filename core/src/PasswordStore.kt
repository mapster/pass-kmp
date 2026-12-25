package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.RecipientsError
import no.rosbach.pass.core.errors.StoreAccessError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.StoreMoveError
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.InvalidPathException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * A `pass` store on the filesystem: `<root>/<entry name>.gpg` files, `.gpg-id` recipient files, and public keys
 * under `.gpg-identities/`. Every java.nio call goes through [io], which translates `IOException` to error values.
 *
 * Stores are synced, so symlinks in one are untrusted. Operations on an entry refuse a path whose directories lead
 * outside the store through symlinks, and never follow an entry file that is a symlink. [root] itself may be a symlink.
 * On POSIX, new entry files are `0600` and new directories `0700`, as with `pass`.
 */
class PasswordStore internal constructor(
    val root: Path,
    /** Called with a directory after something in it was created, moved or deleted. Tests replace it. */
    private val syncDirectory: (Path) -> Unit,
) {
    constructor(root: Path) : this(root, ::forceDirectory)

    /**
     * All entries. Dot-leading paths, non-`.gpg` files, symlinks and invalid names are skipped. A directory that can't
     * be read is reported in the listing, and is only an error when it's [root].
     */
    fun list(): Outcome<StoreListing, StoreIoFailure> = io("list") {
        val names = mutableListOf<EntryName>()
        val unreadable = sortedSetOf<String>()
        val onUnreadable = { relative: String, e: IOException ->
            // Deleted while we were listing, by a sync for example, is not unreadable.
            if (e !is NoSuchFileException) unreadable += relative
        }
        walk(onUnreadable = onUnreadable) { _, relative ->
            if (relative.endsWith(ENTRY_SUFFIX)) {
                when (val parsed = EntryName.parse(relative.removeSuffix(ENTRY_SUFFIX))) {
                    is Outcome.Ok -> names.add(parsed.value)
                    is Outcome.Err -> Unit // not a name we can address; leave it alone
                }
            }
        }
        StoreListing(names.sorted(), unreadable.toList())
    }

    /** `false` also for a symlinked entry file and for a name that isn't inside the store, as for [read]. */
    fun exists(name: EntryName): Boolean {
        val path = pathOf(name, "exists").ifError { return false }
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
    }

    fun read(name: EntryName): Outcome<Ciphertext, StoreAccessError> {
        val path = pathOf(name, "read").ifError { return it.err() }
        return io("read", notFoundAs(name)) {
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { Ciphertext(it.readBytes()) }
        }
    }

    /**
     * Creates parent directories, writes to a temp file next to the target, then atomically moves it into place. The
     * content is forced to disk before the move, so a crash leaves the old entry or the new one, never a partial one.
     */
    fun write(name: EntryName, ciphertext: Ciphertext): Outcome<Unit, StoreIoFailure> {
        val target = pathOf(name, "write").ifError { return it.err() }
        return io<Unit>("write") { writeAtomically(target, name, ciphertext) }
    }

    /** Throws `IOException`; only call inside [io]. */
    private fun writeAtomically(target: Path, name: EntryName, ciphertext: Ciphertext) {
        createPrivateDirectories(target.parent)
        val temp = target.parent.resolve(".${name.leaf}.tmp-${UUID.randomUUID()}")
        try {
            // Private from the start, and the move keeps it so, also when replacing a more readable entry.
            Files.createFile(temp, *ownerOnly("rw-------"))
            FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(ciphertext.bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        syncDirectory(target.parent)
    }

    /** Creates the missing ones of [dir] and its parents. Throws `IOException`; only call inside [io]. */
    private fun createPrivateDirectories(dir: Path) {
        // Some JDK versions refuse an existing directory that is a symlink, such as a symlinked root.
        if (Files.isDirectory(dir)) return
        val missing = generateSequence(dir) { it.parent }.takeWhile { Files.notExists(it) }.toList()
        Files.createDirectories(dir, *ownerOnly("rwx------"))
        // Or a power loss could take a new directory, and the entry in it, which git would see as a deletion.
        for (created in missing.reversed()) created.parent?.let(syncDirectory)
    }

    /** Creation attributes for these POSIX [permissions]; none on a filesystem without them. */
    private fun ownerOnly(permissions: String): Array<FileAttribute<*>> =
        if ("posix" in root.fileSystem.supportedFileAttributeViews()) {
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)))
        } else {
            emptyArray()
        }

    /** Deletes the entry, then any parent directories left empty (never [root]). */
    fun delete(name: EntryName): Outcome<Unit, StoreAccessError> {
        val path = pathOf(name, "delete").ifError { return it.err() }
        return io("delete", notFoundAs(name)) { Files.delete(path) }
            .map { syncDirectory(removeEmptyParents(path)) }
    }

    /** Renames [from] to [to], refusing to overwrite. Parents of [from] left empty are removed. */
    fun move(from: EntryName, to: EntryName): Outcome<Unit, StoreMoveError> {
        val source = pathOf(from, "move").ifError { return it.err() }
        val target = pathOf(to, "move").ifError { return it.err() }
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return EntryNotFound(from.path).err()
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return EntryAlreadyExists(to.path).err()
        return io("move", { e, failure ->
            when (e) {
                is NoSuchFileException -> EntryNotFound(from.path)
                is FileAlreadyExistsException -> EntryAlreadyExists(to.path)
                else -> failure
            }
        }) {
            createPrivateDirectories(target.parent)
            // No REPLACE_EXISTING. This narrows, but does not close, the race with a target created since the check
            // above: on POSIX the JDK checks and then calls rename(2), which overwrites.
            Files.move(source, target)
        }.map {
            // The new place first: after a power loss, the entry should rather be in both than in neither.
            syncDirectory(target.parent)
            syncDirectory(removeEmptyParents(source))
        }
    }

    /** Recipients from the nearest `.gpg-id` at or above the entry's directory. */
    fun recipientsFor(name: EntryName): Outcome<List<String>, RecipientsError> {
        val entry = pathOf(name, "recipients").ifError { return it.err() }
        val found = io("recipients") {
            var dir: Path? = entry.parent
            var recipients: List<String>? = null
            while (dir != null && dir.startsWith(root) && recipients == null) {
                val gpgId = dir.resolve(GPG_ID)
                if (Files.isRegularFile(gpgId)) recipients = parseGpgId(gpgId)
                dir = if (dir == root) null else dir.parent
            }
            recipients
        }.ifError { return it.err() }
        return if (found.isNullOrEmpty()) NoGpgId(name.path).err() else found.ok()
    }

    /**
     * The recipients of every `.gpg-id` in the store (outside dot-leading directories), distinct, by path. An error
     * when any directory can't be read, since a set could be missing.
     */
    fun allRecipientSets(): Outcome<List<List<String>>, StoreIoFailure> = io("recipients") {
        val files = mutableListOf<Path>()
        val isGpgId = { file: Path -> file.fileName.toString() == GPG_ID }
        walk(includeDotFile = isGpgId) { file, _ -> if (isGpgId(file)) files.add(file) }
        files.sorted().map(::parseGpgId).filter { it.isNotEmpty() }.distinct()
    }

    /** The `.asc` and `.gpg` files in `.gpg-identities`, sorted by file name; empty when the directory is absent. */
    fun publicKeyFiles(): Outcome<List<Path>, StoreIoFailure> = io("public keys") {
        val dir = root.resolve(IDENTITIES_DIR)
        if (!Files.isDirectory(dir)) return@io emptyList()
        Files.newDirectoryStream(dir).use { stream ->
            stream.filter { file ->
                val fileName = file.fileName.toString()
                Files.isRegularFile(file) && (fileName.endsWith(".asc") || fileName.endsWith(ENTRY_SUFFIX))
            }
        }.sortedBy { it.fileName.toString() }
    }

    /**
     * The entry's file, or a [StoreIoFailure] when the name can't be represented inside the store on this filesystem
     * (for example `a:b` on Windows, which is invalid or drive-relative there), or when a symlinked directory on the
     * way leads outside the store.
     */
    private fun pathOf(name: EntryName, operation: String): Outcome<Path, StoreIoFailure> {
        val path = resolveInside(root, name.path + ENTRY_SUFFIX)
            ?: return StoreIoFailure(operation, "entry name cannot be represented inside the store").err()
        val inside = io(operation) { isReallyInside(path) }.ifError { return it.err() }
        return if (inside) path.ok()
        else StoreIoFailure(operation, "entry is in a symlinked directory that leads outside the store").err()
    }

    /**
     * Whether the nearest existing directory above [path] is inside [root] with symlinks resolved. What is missing
     * below it can't be a symlink. A symlink made after this check is not noticed. Throws `IOException`, also for a
     * dangling symlink; only call inside [io].
     */
    private fun isReallyInside(path: Path): Boolean {
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return true // the whole store is yet to be created
        var dir = path.parent
        while (dir != root && Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) dir = dir.parent
        return dir.toRealPath().startsWith(root.toRealPath())
    }

    /**
     * Visits regular files under [root] without following symlinks below it; [root] itself is resolved to its real
     * path first, so a symlinked store root works. Dot-leading directories are pruned; dot-leading files are skipped
     * unless [includeDotFile] accepts them. [onFile] gets the file and its `/`-separated path relative to the root.
     *
     * [onUnreadable] gets the relative path of what can't be read, possibly more than once: a directory, or rarely a
     * file whose attributes can't be read. The walk goes on past it, unless [onUnreadable] throws, as it does by
     * default. An unreadable root always throws. Throws `IOException`; only call inside [io].
     */
    private fun walk(
        includeDotFile: (Path) -> Boolean = { false },
        onUnreadable: (relative: String, e: IOException) -> Unit = { _, e -> throw e },
        onFile: (file: Path, relative: String) -> Unit,
    ) {
        val start = root.toRealPath()
        fun relative(path: Path) = start.relativize(path).joinToString("/") { it.toString() }
        fun isHidden(path: Path) = path != start && path.fileName.toString().startsWith('.')
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (isHidden(dir)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && (!isHidden(file) || includeDotFile(file))) onFile(file, relative(file))
                return FileVisitResult.CONTINUE
            }

            /** For a directory that can't be opened, or a file whose attributes can't be read. */
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                val isDirectory = Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
                return when {
                    isDirectory && isHidden(file) -> FileVisitResult.CONTINUE
                    // It's the directory around it that we aren't allowed to enter.
                    !isDirectory && file != start && exc is AccessDeniedException -> failed(file.parent, exc)
                    else -> failed(file, exc)
                }
            }

            /** With an [exc] when the listing of [dir] broke off. */
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult =
                if (exc == null) FileVisitResult.CONTINUE else failed(dir, exc)

            private fun failed(path: Path, e: IOException): FileVisitResult {
                if (path == start) throw e
                onUnreadable(relative(path), e)
                return FileVisitResult.CONTINUE
            }
        })
    }

    /**
     * Best-effort: deletes directories left empty above [path], stopping at the first non-empty one, a symlink or
     * [root]. Runs after the primary operation has succeeded, so an `IOException` here just stops the cleanup and
     * never turns that success into a failure. Returns the nearest directory that is left.
     */
    private fun removeEmptyParents(path: Path): Path {
        var dir = path.parent
        while (dir != root && dir.startsWith(root)) {
            if (Files.isSymbolicLink(dir)) return dir // deleting it would remove the link, whatever it leads to
            try {
                Files.delete(dir)
            } catch (_: IOException) {
                return dir // not empty (DirectoryNotEmptyException), already gone, or not permitted: leave it
            }
            dir = dir.parent
        }
        return dir
    }

    /** The recipients in [file], without comments, as `pass` reads it. Throws `IOException`; only call inside [io]. */
    private fun parseGpgId(file: Path): List<String> =
        Files.readAllLines(file).map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }

    private fun notFoundAs(name: EntryName): (IOException, StoreIoFailure) -> StoreAccessError = { e, failure ->
        if (e is NoSuchFileException) EntryNotFound(name.path) else failure
    }

    /** The single java.nio boundary: runs [block] and translates `IOException` to [StoreIoFailure]. */
    private inline fun <T> io(operation: String, block: () -> T): Outcome<T, StoreIoFailure> =
        io(operation, { _, failure -> failure }, block)

    /**
     * Runs [block], translating an `IOException` to [StoreIoFailure] and then through [translate], which may map
     * specific exceptions (`NoSuchFileException`, `FileAlreadyExistsException`) to more precise errors.
     */
    private inline fun <T, E : Any> io(
        operation: String,
        translate: (IOException, StoreIoFailure) -> E,
        block: () -> T,
    ): Outcome<T, E> {
        val e: IOException = try {
            return block().ok()
        } catch (e: IOException) {
            e
        } catch (e: DirectoryIteratorException) {
            e.cause ?: IOException(e)
        }
        val detail = listOfNotNull(e::class.simpleName, e.message).joinToString(": ")
        return translate(e, StoreIoFailure(operation, detail)).err()
    }

    private companion object {
        const val IDENTITIES_DIR = ".gpg-identities"
    }
}

/** What an entry's file name has after the entry name. */
internal const val ENTRY_SUFFIX = ".gpg"

/** The file with the recipients of the entries in its directory, and below. */
internal const val GPG_ID = ".gpg-id"

/**
 * The entries in a store, sorted. [unreadable] are the store-relative directories that couldn't be listed, sorted, so
 * entries in them may be missing from [names]. They are raw file names, which can have characters that [EntryName]
 * refuses, so take care when showing them.
 */
data class StoreListing(val names: List<EntryName>, val unreadable: List<String>)

/**
 * Resolves [relative] against [root], or returns `null` if the result isn't a valid path on this filesystem or
 * doesn't stay inside [root] after normalization. This is the store's containment guard; internal for tests.
 */
internal fun resolveInside(root: Path, relative: String): Path? {
    val path = try {
        root.resolve(relative)
    } catch (_: InvalidPathException) {
        return null
    }
    val inside = path.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())
    return if (inside) path else null
}

/**
 * Makes what was created, moved or deleted in [dir] durable. Best effort: not every system supports it, such as
 * Windows.
 */
private fun forceDirectory(dir: Path) {
    try {
        FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
    } catch (_: IOException) {
        // The change is made; only its survival of a power loss right now is less certain.
    }
}
