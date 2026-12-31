package no.rosbach.pass.gitsim

import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.SystemReader
import java.io.File
import java.nio.file.Path

/**
 * Keeps JGit from reading the git configuration of whoever runs the tests, for a server that is made before anything in
 * `git` is used. It does what `GitEnvironment` in `git` does, which is internal there, and nothing when either of them
 * is installed already.
 */
@Synchronized
internal fun isolateJGit() {
    val current = SystemReader.getInstance()
    // Only a reader that isn't isolated sees the environment, which always has a PATH.
    if (current.getenv("PATH") != null) SystemReader.setInstance(IsolatedSystemReader(current))
}

private class IsolatedSystemReader(previous: SystemReader) : SystemReader.Delegate(previous) {
    init {
        setPlatformChecker()
    }

    override fun getenv(variable: String): String? = null

    override fun openSystemConfig(parent: Config?, fs: FS): FileBasedConfig = EmptyConfig(parent, fs)

    override fun openUserConfig(parent: Config?, fs: FS): FileBasedConfig = EmptyConfig(parent, fs)

    override fun openJGitConfig(parent: Config?, fs: FS): FileBasedConfig = EmptyConfig(parent, fs)

    override fun getXdgConfigDirectory(fs: FS): Path? = null

    override fun getXdgCacheDirectory(fs: FS): Path? = null
}

/** Never touches the disk. JGit requires a file, which isn't used. */
private class EmptyConfig(parent: Config?, fs: FS) : FileBasedConfig(parent, File("in-memory"), fs) {
    override fun load() = Unit

    override fun save() = Unit

    override fun isOutdated(): Boolean = false
}
