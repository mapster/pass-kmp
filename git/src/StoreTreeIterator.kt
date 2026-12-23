package no.rosbach.pass.git

import org.eclipse.jgit.dircache.DirCacheIterator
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
 * The files of a store's working tree, for staging them. No ignore rule applies to what the store is made of: entries
 * and `.gpg-id` files, wherever they are, and the app's directories at the root. An ignored entry would be saved but
 * never committed. The temp files of `PasswordStore` and of JGit's checkout are always ignored. Any other file is when
 * a rule says so.
 *
 * A directory with a git repository of its own is like any other, but for its `.git`. JGit would make a submodule of
 * it, and leave out the entries in it. A submodule that is committed already stays as it is.
 *
 * Creating one, and entering a directory, throws `IOException` when the directory can't be read completely. JGit's own
 * iterator would find it empty, which stages the deletion of everything in it.
 */
internal class StoreTreeIterator : FileTreeIterator {
    /** The directories that the index has as submodules, which only the remote can have made. */
    private val submodules: Set<File>

    constructor(repository: Repository) : super(repository) {
        val index = repository.readDirCache()
        submodules = (0 until index.entryCount).map(index::getEntry).filter { it.fileMode == FileMode.GITLINK }
            .mapTo(HashSet()) { directory.resolve(it.pathString) }
        this.init(readEntries())
        // Again, as it adds the repository's own ignore rules to those that init found.
        initRootIterator(repository)
    }

    private constructor(parent: StoreTreeIterator, directory: File, fs: FS) : super(parent, directory, fs) {
        submodules = parent.submodules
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
                FileEntry(file.toFile(), fs) { found, attributes ->
                    if (found in submodules && attributes.isDirectory) FileMode.GITLINK
                    else NoGitlinksStrategy.INSTANCE.getMode(found, attributes)
                }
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

    /**
     * A link from the remote is a plain file here, so JGit takes any content for where it leads to. When that has
     * changed, it is an entry that was saved over the link.
     */
    override fun getIndexFileMode(indexIter: DirCacheIterator?): FileMode {
        val mode = super.getIndexFileMode(indexIter)
        if (indexIter == null || mode != FileMode.SYMLINK || entryFileMode == FileMode.SYMLINK) return mode
        val isUnchanged = contentId((current() as FileEntry).file.toPath()) == indexIter.entryObjectId
        return if (isUnchanged) mode else FileMode.REGULAR_FILE
    }

    // JGit would take the ID from the repository in the directory, or stage zeros when there is none.
    override fun idBuffer(): ByteArray = submoduleInIndex()?.idBuffer() ?: super.idBuffer()

    override fun idOffset(): Int = submoduleInIndex()?.idOffset() ?: super.idOffset()

    /** What the index has when this is at a submodule. */
    private fun submoduleInIndex(): DirCacheIterator? =
        if (entryRawMode == FileMode.TYPE_GITLINK) dirCacheIterator else null

    override fun enterSubtree(): AbstractTreeIterator =
        StoreTreeIterator(this, (current() as FileEntry).file, fs)

    private companion object {
        val TEMP_FILE = Regex("\\..*\\.tmp-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", RegexOption.DOT_MATCHES_ALL)

        /** From `File.createTempFile("._$name", null)` in JGit's `Checkout`. A crash leaves it behind. */
        val CHECKOUT_TEMP_FILE = Regex("\\._.*[0-9]\\.tmp", RegexOption.DOT_MATCHES_ALL)
        val APP_DIRECTORIES = listOf(".gpg-identities/", ".passkmp/")
    }
}
