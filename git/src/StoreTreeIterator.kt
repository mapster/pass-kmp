package no.rosbach.pass.git

import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.treewalk.AbstractTreeIterator
import org.eclipse.jgit.treewalk.FileTreeIterator
import org.eclipse.jgit.util.FS
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

/**
 * The files of a store's working tree, for staging them. No ignore rule applies to what the store is made of: entries,
 * `.gpg-id` files and the app's directories, wherever they are. An ignored entry would be saved but never committed.
 * The temp files of `PasswordStore` and of JGit's checkout are always ignored. Any other file is when a rule says so.
 *
 * Creating one, and entering a directory, throws `IOException` when the directory can't be read completely. JGit's own
 * iterator would find it empty, which stages the deletion of everything in it.
 */
internal class StoreTreeIterator : FileTreeIterator {
    constructor(repository: Repository) : super(repository) {
        this.init(readEntries())
        // Again, as it adds the repository's own ignore rules to those that init found.
        initRootIterator(repository)
    }

    private constructor(parent: StoreTreeIterator, directory: File, fs: FS) : super(parent, directory, fs) {
        this.init(readEntries())
    }

    /** What is in [directory], in place of the list that the superclass made. */
    private fun readEntries(): Array<Entry> {
        val files = try {
            Files.newDirectoryStream(directory.toPath()).use { it.toList() }
        } catch (e: DirectoryIteratorException) {
            throw e.cause ?: IOException(e)
        }
        val entries = files.mapNotNull { file ->
            try {
                // JGit hides a failure to read these.
                val _ = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                FileEntry(file.toFile(), fs, fileModeStrategy)
            } catch (_: NoSuchFileException) {
                null // deleted since it was listed
            }
        }
        return entries.toTypedArray()
    }

    override fun isEntryIgnored(): Boolean {
        // An ignored directory may have entries in it. Its other files are still ignored, as the rules say.
        if (entryRawMode == FileMode.TYPE_TREE) return false
        val path = entryPathString
        val name = path.substringAfterLast('/')
        return when {
            TEMP_FILE.matches(name) || CHECKOUT_TEMP_FILE.matches(name) -> true
            name.endsWith(".gpg") || name == ".gpg-id" || APP_DIRECTORIES.any { path.startsWith(it) } -> false
            else -> super.isEntryIgnored()
        }
    }

    override fun enterSubtree(): AbstractTreeIterator =
        StoreTreeIterator(this, (current() as FileEntry).file, fs)

    private companion object {
        val TEMP_FILE = Regex("\\..*\\.tmp-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", RegexOption.DOT_MATCHES_ALL)

        /** From `File.createTempFile("._$name", null)` in JGit's `Checkout`. A crash leaves it behind. */
        val CHECKOUT_TEMP_FILE = Regex("\\._.*[0-9]\\.tmp", RegexOption.DOT_MATCHES_ALL)
        val APP_DIRECTORIES = listOf(".gpg-identities/", ".passkmp/")
    }
}
