package no.rosbach.pass.app.store

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/**
 * Copies of the files with keys that the user has chosen, in [directory], which has nothing else. It is for a system
 * that gives the app what is in a file, but no path. Each copy is to be [deleted][delete] once it has been read. Those
 * that were left behind when the process ended go with [deleteAll].
 *
 * Everything here reads or writes files, so don't call it on the UI thread.
 */
class CopiedKeys(private val directory: Path) {
    /**
     * Copies what [open] gives, and returns where that is. It is named as [name] says, as far as that can be a file's
     * name, since messages tell it. When the file can't be read, the copy is missing, which reading that will tell. Of
     * one that is too large, there is only so much that this shows.
     */
    fun copy(name: String?, open: () -> InputStream?): Path {
        val folder = directory.resolve(UUID.randomUUID().toString())
        val copy = folder.resolve(fileName(name))
        var isDone = false
        try {
            val content = open()?.use { it.readNBytes(LocalKeys.MAX_SIZE + 1) }
            if (content != null) {
                val _ = Files.createDirectories(folder)
                val _ = Files.write(copy, content)
            }
            isDone = true
        } catch (_: IOException) {
            // Half of it would seem to be a broken key.
        } finally {
            if (!isDone) delete(copy)
        }
        return copy
    }

    /** Deletes a [copy]. When that fails, the next [deleteAll] tries again. */
    fun delete(copy: Path) = deleteTree(checkNotNull(copy.parent).also { require(it.parent == directory) })

    fun deleteAll() = deleteTree(directory)

    /** Doesn't follow links. When something can't be deleted, the rest still is. There is nobody to tell. */
    private fun deleteTree(root: Path) {
        try {
            if (root.isDirectory(LinkOption.NOFOLLOW_LINKS)) root.listDirectoryEntries().forEach(::deleteTree)
            val _ = root.deleteIfExists()
        } catch (_: IOException) {
        }
    }

    private fun fileName(name: String?): String {
        val usable = name.orEmpty().substringAfterLast('/').filterNot(Char::isISOControl).take(MAX_NAME)
        return if (usable.isBlank() || usable.all { it == '.' }) "key" else usable
    }

    private companion object {
        /** A name may have 255 bytes, and a char takes at most 3. */
        const val MAX_NAME = 80
    }
}
