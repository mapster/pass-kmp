package no.rosbach.pass.git

import org.eclipse.jgit.dircache.DirCacheIterator
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.treewalk.NameConflictTreeWalk
import org.eclipse.jgit.treewalk.TreeWalk

/**
 * The files that a commit of everything in the working tree would add, change or delete, sorted by path. This only
 * reads, and stages nothing. It reads every file, as staging does, and so doesn't rely on their times.
 *
 * What [StoreTreeIterator] ignores, or a `.gitattributes` made the checkout change, is no change. Nor is what the system
 * does with a file of its own, see [isSystemFile]. It doesn't matter what is staged.
 */
internal fun changedFiles(repository: Repository): List<String> =
    changedPaths(repository, headOf(repository).tree, workingFiles(repository))

/** The paths where [files] differ from those in [tree], without [system files][isSystemFile]. */
internal fun changedPaths(repository: Repository, tree: ObjectId, files: List<TreeFile>): List<String> {
    val old = files(repository, tree).associateBy { it.path }
    val new = files.associateBy { it.path }
    return (old.keys + new.keys).filter { old[it] != new[it] && !isSystemFile(it) }.sorted()
}

/**
 * What JGit's `AddCommand` would stage, for all files and with deletions. This goes through the files in the same way
 * as that does, which can't do it without writing to the index and the object database.
 */
private fun workingFiles(repository: Repository): List<TreeFile> = buildList {
    ObjectInserter.Formatter().use { formatter ->
        NameConflictTreeWalk(repository).use { walk ->
            walk.setOperationType(TreeWalk.OperationType.CHECKIN_OP)
            val index = walk.addTree(DirCacheIterator(repository.readDirCache()))
            val files = StoreTreeIterator(repository)
            files.setDirCacheIterator(walk, index)
            val working = walk.addTree(files)
            while (walk.next()) {
                val staged = walk.getTree(index, DirCacheIterator::class.java)
                val file = walk.getTree(working, StoreTreeIterator::class.java)
                val entry = staged?.dirCacheEntry
                fun addStaged() {
                    add(TreeFile(walk.pathString, checkNotNull(entry).objectId, entry.fileMode))
                }
                when {
                    staged == null && file != null && file.isEntryIgnored -> Unit
                    walk.isSubtree && !walk.isDirectoryFileConflict -> walk.enterSubtree()
                    file == null -> if (entry?.fileMode == FileMode.GITLINK) addStaged()
                    entry != null && entry.isAssumeValid -> addStaged()
                    file.entryRawMode == FileMode.TYPE_TREE && file.getIndexFileMode(staged) != FileMode.GITLINK ->
                        walk.enterSubtree()
                    else -> {
                        val mode = file.getIndexFileMode(staged)
                        val id = if (mode == FileMode.GITLINK) file.entryObjectId
                        else file.openEntryStream().use {
                            formatter.idFor(Constants.OBJ_BLOB, file.entryContentLength, it)
                        }
                        add(TreeFile(walk.pathString, id, mode))
                    }
                }
            }
        }
    }
}
