package no.rosbach.pass.core

import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.RecipientsError
import no.rosbach.pass.core.errors.StoreAccessError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.StoreMoveError
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/**
 * A `pass` store on the filesystem: `<root>/<entry name>.gpg` files, `.gpg-id` recipient files, and public keys
 * under `.gpg-identities/`. Every java.nio call goes through [io], which translates `IOException` to error values.
 */
class PasswordStore(val root: Path) {

    /** All entries, sorted. Dot-leading paths, non-`.gpg` files, symlinks and invalid names are skipped. */
    fun list(): Outcome<List<EntryName>, StoreIoFailure> = io("list") {
        val names = mutableListOf<EntryName>()
        walk { _, relative ->
            if (relative.endsWith(ENTRY_SUFFIX)) {
                when (val parsed = EntryName.parse(relative.removeSuffix(ENTRY_SUFFIX))) {
                    is Outcome.Ok -> names.add(parsed.value)
                    is Outcome.Err -> Unit // not a name we can address; leave it alone
                }
            }
        }
        names.sorted()
    }

    fun exists(name: EntryName): Boolean = Files.isRegularFile(pathOf(name))

    fun read(name: EntryName): Outcome<ByteArray, StoreAccessError> =
        io("read", notFoundAs(name)) { Files.readAllBytes(pathOf(name)) }

    /** Creates parent directories, writes to a temp file next to the target, then atomically moves it into place. */
    fun write(name: EntryName, ciphertext: ByteArray): Outcome<Unit, StoreIoFailure> = io<Unit>("write") {
        val target = pathOf(name)
        val dir = Files.createDirectories(target.parent)
        val temp = dir.resolve(".${name.leaf}.tmp-${UUID.randomUUID()}")
        try {
            Files.write(temp, ciphertext)
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** Deletes the entry, then any parent directories left empty (never [root]). */
    fun delete(name: EntryName): Outcome<Unit, StoreAccessError> = io("delete", notFoundAs(name)) {
        Files.delete(pathOf(name))
    }.map { removeEmptyParents(pathOf(name)) }

    /** Renames [from] to [to], refusing to overwrite. Parents of [from] left empty are removed. */
    fun move(from: EntryName, to: EntryName): Outcome<Unit, StoreMoveError> {
        val source = pathOf(from)
        val target = pathOf(to)
        if (!Files.isRegularFile(source)) return EntryNotFound(from.path).err()
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return EntryAlreadyExists(to.path).err()
        return io("move", { e, failure ->
            when (e) {
                is NoSuchFileException -> EntryNotFound(from.path)
                is FileAlreadyExistsException -> EntryAlreadyExists(to.path)
                else -> failure
            }
        }) {
            Files.createDirectories(target.parent)
            // No REPLACE_EXISTING. This narrows, but does not close, the race with a target created since the check
            // above: on POSIX the JDK checks and then calls rename(2), which overwrites.
            Files.move(source, target)
        }.map { removeEmptyParents(source) }
    }

    /** Recipients from the nearest `.gpg-id` at or above the entry's directory. */
    fun recipientsFor(name: EntryName): Outcome<List<String>, RecipientsError> {
        val found = io("recipients") {
            var dir: Path? = pathOf(name).parent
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

    /** The recipients of every `.gpg-id` in the store (outside dot-leading directories), distinct, by path. */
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

    private val normalizedRoot: Path = root.toAbsolutePath().normalize()

    /** The entry's file. `EntryName` validation should make escaping [root] impossible; this guard makes it certain. */
    private fun pathOf(name: EntryName): Path {
        val path = root.resolve(name.path + ENTRY_SUFFIX)
        check(path.toAbsolutePath().normalize().startsWith(normalizedRoot)) { "entry name resolves outside the store root" }
        return path
    }

    /**
     * Visits regular files under [root] without following symlinks below it; [root] itself is resolved to its real
     * path first, so a symlinked store root works. Dot-leading directories are pruned; dot-leading files are skipped
     * unless [includeDotFile] accepts them. [onFile] gets the file and its `/`-separated path relative to the root.
     * Throws `IOException`; only call inside [io].
     */
    private fun walk(includeDotFile: (Path) -> Boolean = { false }, onFile: (file: Path, relative: String) -> Unit) {
        val start = root.toRealPath()
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir != start && dir.fileName.toString().startsWith('.')) FileVisitResult.SKIP_SUBTREE
                else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val hidden = file.fileName.toString().startsWith('.')
                if (attrs.isRegularFile && (!hidden || includeDotFile(file))) {
                    onFile(file, start.relativize(file).joinToString("/") { it.toString() })
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    /**
     * Best-effort: deletes directories left empty above [path], stopping at the first non-empty one or [root]. Runs
     * after the primary operation has succeeded, so an `IOException` here just stops the cleanup and never turns that
     * success into a failure.
     */
    private fun removeEmptyParents(path: Path) {
        var dir = path.parent
        while (dir != null && dir != root && dir.startsWith(root)) {
            try {
                Files.delete(dir)
            } catch (_: IOException) {
                return // not empty (DirectoryNotEmptyException), already gone, or not permitted: leave it
            }
            dir = dir.parent
        }
    }

    /** Throws `IOException`; only call inside [io]. */
    private fun parseGpgId(file: Path): List<String> =
        Files.readAllLines(file).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('#') }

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
        const val ENTRY_SUFFIX = ".gpg"
        const val GPG_ID = ".gpg-id"
        const val IDENTITIES_DIR = ".gpg-identities"
    }
}
