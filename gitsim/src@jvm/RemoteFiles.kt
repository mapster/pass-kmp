package no.rosbach.pass.gitsim

import org.eclipse.jgit.lib.CommitBuilder
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.TreeFormatter

/** A file for [commitFiles]. [mode] can also make it a symlink or a submodule. */
class RemoteFile(val path: String, val content: ByteArray, val mode: FileMode = FileMode.REGULAR_FILE)

/** An ordinary file with [content]. */
fun file(path: String, content: String) = RemoteFile(path, content.encodeToByteArray())

/** Commits exactly [files] on top of [branch], without a working tree, and returns the new tip. */
@IgnorableReturnValue
fun Repository.commitFiles(
    branch: String,
    vararg files: RemoteFile,
    author: PersonIdent = PersonIdent("pass-kmp test", "test@example.invalid"),
): ObjectId {
    val ref = Constants.R_HEADS + branch
    val parent = resolve(ref)
    val commit = newObjectInserter().use { inserter ->
        // Straight to the tree, since an index refuses the paths that a hostile remote may have.
        val tree = inserter.insertTree(files.map { it.path.split('/') to it })
        val commit = CommitBuilder().apply {
            setTreeId(tree)
            if (parent != null) setParentId(parent)
            this.author = author
            committer = author
            message = "Change files"
        }
        inserter.insert(commit).also { inserter.flush() }
    }
    val result = updateRef(ref).apply { setNewObjectId(commit) }.update()
    check(result == RefUpdate.Result.NEW || result == RefUpdate.Result.FAST_FORWARD) { "$result" }
    return commit
}

private fun ObjectInserter.insertTree(files: List<Pair<List<String>, RemoteFile>>): ObjectId {
    val formatter = TreeFormatter()
    val entries = files.groupBy { it.first.first() }.map { [name, inside] ->
        val single = inside.singleOrNull { it.first.size == 1 }?.second
        if (single != null) Triple(name, single.mode, insert(Constants.OBJ_BLOB, single.content))
        else Triple(name, FileMode.TREE, insertTree(inside.map { [path, file] -> path.drop(1) to file }))
    }
    // Git sorts a directory as if its name ended with a slash.
    for ([name, mode, id] in entries.sortedBy { if (it.second == FileMode.TREE) it.first + "/" else it.first }) {
        formatter.append(name, mode, id)
    }
    return insert(formatter)
}
