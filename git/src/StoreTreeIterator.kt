package no.rosbach.pass.git

import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.treewalk.AbstractTreeIterator
import org.eclipse.jgit.treewalk.FileTreeIterator
import org.eclipse.jgit.util.FS
import java.io.File

/**
 * The files of a store's working tree, for staging them. No ignore rule applies to what the store is made of: entries,
 * `.gpg-id` files and the app's directories, wherever they are. An ignored entry would be saved but never committed.
 * The temp files of `PasswordStore` are always ignored, and any other file is when a rule says so.
 */
internal class StoreTreeIterator : FileTreeIterator {
    constructor(repository: Repository) : super(repository)

    private constructor(parent: StoreTreeIterator, directory: File, fs: FS) : super(parent, directory, fs)

    override fun isEntryIgnored(): Boolean {
        // An ignored directory may have entries in it. Its other files are still ignored, as the rules say.
        if (entryRawMode == FileMode.TYPE_TREE) return false
        val path = entryPathString
        val name = path.substringAfterLast('/')
        return when {
            TEMP_FILE.matches(name) -> true
            name.endsWith(".gpg") || name == ".gpg-id" || APP_DIRECTORIES.any { path.startsWith(it) } -> false
            else -> super.isEntryIgnored()
        }
    }

    override fun enterSubtree(): AbstractTreeIterator =
        StoreTreeIterator(this, (current() as FileEntry).file, fs)

    private companion object {
        val TEMP_FILE = Regex("\\..*\\.tmp-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", RegexOption.DOT_MATCHES_ALL)
        val APP_DIRECTORIES = listOf(".gpg-identities/", ".passkmp/")
    }
}
