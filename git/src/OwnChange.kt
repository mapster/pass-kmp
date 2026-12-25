package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ChangeError
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.git.transport.printable
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.treewalk.TreeWalk
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** The steps of a change, in this order. A file, each on its own, is changed or deleted in one step. */
internal enum class ChangeStep { WRITE_OBJECTS, RECORD, CHANGE_FILE, REPLACE_INDEX, MOVE_BRANCH, FORGET }

/**
 * Makes the changes of the app itself, inside `exclusive`. A change is a commit first: it is made from the last commit
 * and what is to change, never from what the files are. Then [interrupted] is told of it, and makes the files and the
 * branch follow, now or when that is next tried. So stopping anywhere leaves all of a change, or nothing of it.
 *
 * What could keep the files from following is found out before that, as far as possible. A change that is recorded but
 * can't be finished is in the way of every other, and of syncs.
 *
 * [caseInsensitive] is as for [Integrator]. [beforeStep] is called before each step. Tests make it throw.
 */
internal class OwnChange(
    private val repository: Repository,
    private val identity: CommitIdentity,
    private val caseInsensitive: Boolean,
    private val interrupted: InterruptedIntegration,
    private val beforeStep: (ChangeStep) -> Unit,
) {
    private val root: Path = repository.workTree.toPath()

    /** As `StoreHistory.Scope.change`. */
    fun make(message: String, changes: List<FileChange>, relyingOn: List<String>): Outcome<Unit, ChangeError> {
        require(changes.distinctBy { it.path }.size == changes.size) { "a file can only become one thing" }
        git("save") {
            if (interrupted.hasBegun()) return NotChanged("an earlier change isn't finished yet").err()
            val last = headOf(repository)
            val old = files(repository, last.tree)
            findProblem(old.associateBy { it.path }, changes, relyingOn)?.let { return NotChanged(it).err() }
            val tip = commit(old, changes, message) ?: return Unit.ok()
            beforeStep(ChangeStep.RECORD)
            try {
                interrupted.begin(last, tip, InterruptedIntegration.Kind.OWN_CHANGE)
            } catch (e: IOException) {
                // It counts from when the ref is there, even if something went wrong after that.
                val hasBegun = git("save") { interrupted.hasBegun() }.ifError {
                    // As if it isn't recorded, so that what was typed is kept. Making the change again does no harm.
                    return NotChanged("it can't be told whether the change was recorded: ${it.detail}").err()
                }
                if (!hasBegun) throw e
            }
        }.ifError { return NotChanged(it.detail).err() }
        return interrupted.finish()
    }

    /**
     * Why the change can't be made, or null when it can. It never starts with a name, since the app shows it as a
     * sentence. [old] is what the last commit has.
     */
    private fun findProblem(old: Map<String, TreeFile>, changes: List<FileChange>, relyingOn: List<String>): String? {
        for (change in changes) {
            val submodule = (change.path.parents() + change.path).find { old[it]?.mode == FileMode.GITLINK } ?: continue
            return "entries can't be saved in ${printable(submodule)}, because it belongs to another repository"
        }

        val changed = changes.map { it.path }.toSet()
        val paths = old.keys - changed + changes.filter { it.content != null }.map { it.path }
        // A name that the store has already is no reason to refuse other changes.
        val names = unrepresentableNames(repository, paths, caseInsensitive) -
            unrepresentableNames(repository, old.keys, caseInsensitive).toSet()
        if (names.isNotEmpty()) return "this system or git can't have the name ${printable(names.first())} here"

        // Also a file that is missing, or that has what it is to become: neither was made by the app.
        (changed + relyingOn).find { !interrupted.isAs(it, old[it]?.id) }
            ?.let { return "a file was changed or deleted outside the app: ${printable(it)}" }
        for (change in changes) {
            if (change.content != null && interrupted.isBlocked(change.path)) {
                return "there is a file where ${printable(change.path)} needs a folder"
            }
            if (!isWritable(change)) return "the app can't write to ${printable(change.path)}"
        }
        return if (isBranchWritable()) null else "the repository can't be written to"
    }

    /** Whether the file can be made, replaced or deleted. Throws `IOException` when its name is too long for that. */
    private fun isWritable(change: FileChange): Boolean {
        if (change.content != null) {
            // PrivateFile makes one with such a name first. Looked for in the root, as the folder may be missing.
            val temporary = ".${change.path.substringAfterLast('/')}.tmp-${UUID.randomUUID()}"
            val _ = attributesOf(root.resolve(temporary))
        }
        val file = root.resolve(change.path)
        // The file itself too, as Windows doesn't replace one that is read-only, and no system one that is locked.
        return Files.isWritable(file.nearestExisting()) && Files.isWritable(file.parent.nearestExisting())
    }

    /** Whether git can move the branch, which takes its folder and its logs, and replace the index. */
    private fun isBranchWritable(): Boolean {
        val gitDirectory = repository.directory.toPath()
        val branch = repository.fullBranch ?: throw IOException("The branch is gone")
        val logs = gitDirectory.resolve(Constants.LOGS)
        return listOf(
            gitDirectory, gitDirectory.resolve(branch).parent, logs.resolve(Constants.HEAD), logs.resolve(branch),
        ).all { Files.isWritable(it.nearestExisting()) }
    }

    /** This, or the innermost of the directories that it is to be in. */
    private fun Path.nearestExisting(): Path = generateSequence(this) { it.parent }.first { attributesOf(it) != null }

    /** Makes the commit, and makes it durable. Null when it would have what the last one has. */
    private fun commit(old: List<TreeFile>, changes: List<FileChange>, message: String): ObjectId? {
        beforeStep(ChangeStep.WRITE_OBJECTS)
        val last = headOf(repository)
        val before = old.associateBy { it.path }
        val changed = changes.map { it.path }.toSet()
        return repository.newObjectInserter().use { inserter ->
            val new = changes.mapNotNull { change ->
                val id = inserter.insert(Constants.OBJ_BLOB, (change.content ?: return@mapNotNull null).bytes)
                TreeFile(change.path, id, modeFor(before[change.path], id))
            }
            val tree = insertTree(inserter, old.filter { it.path !in changed } + new)
            if (tree == last.tree) return null
            val person = PersonIdent(identity.name, identity.email)
            val commit = insertCommit(inserter, tree, listOf(last), message, author = person, committer = person)
            inserter.flush()
            forceObjects(new.map { it.id } + commit + treesOf(tree, changed))
            commit
        }
    }

    /** That of the file it replaces, but a link becomes a file when it gets other content. */
    private fun modeFor(old: TreeFile?, id: ObjectId): FileMode =
        if (old == null || old.mode == FileMode.SYMLINK && old.id != id) FileMode.REGULAR_FILE else old.mode

    private fun insertTree(inserter: ObjectInserter, files: List<TreeFile>): ObjectId {
        val index = DirCache.newInCore()
        val builder = index.builder()
        for (file in files) {
            val entry = DirCacheEntry(file.path)
            entry.fileMode = file.mode
            entry.setObjectId(file.id)
            builder.add(entry)
        }
        builder.finish()
        return index.writeTree(inserter)
    }

    /** [tree], and those in it that the files at [paths] are in. */
    private fun treesOf(tree: ObjectId, paths: Set<String>): List<ObjectId> =
        paths.flatMapTo(HashSet()) { it.parents() }
            .mapNotNull { path -> TreeWalk.forPath(repository, path, tree)?.use { it.getObjectId(0) } } + tree

    /** JGit syncs the content of what it writes, but not the directories, so a power loss could still take them. */
    private fun forceObjects(ids: List<ObjectId>) {
        val objects = repository.directory.toPath().resolve(Constants.OBJECTS)
        for (name in ids.mapTo(HashSet()) { it.name.take(2) }) forceDirectory(objects.resolve(name))
        forceDirectory(objects)
    }
}
