package no.rosbach.pass.git

import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.SystemReader
import java.io.File
import java.nio.file.Path

/**
 * Isolates JGit from the machine it runs on, so that a store behaves the same everywhere. JGit then reads no git
 * configuration except the repository's own, sees no environment variables, and doesn't start `git` to find its
 * system configuration.
 */
internal object GitEnvironment {
    /**
     * Installs the isolation for the whole process. Every entry point of this module calls it before using JGit. It
     * is thread-safe, and does nothing when the isolation is already installed.
     */
    @Synchronized
    fun install() {
        val current = SystemReader.getInstance()
        if (current !is IsolatedSystemReader) SystemReader.setInstance(IsolatedSystemReader(current))
    }
}

private class IsolatedSystemReader(previous: SystemReader) : SystemReader.Delegate(previous) {
    init {
        setPlatformChecker()
    }

    override fun getenv(variable: String): String? = null

    override fun openSystemConfig(parent: Config?, fs: FS): FileBasedConfig = InMemoryConfig(parent, fs)

    override fun openUserConfig(parent: Config?, fs: FS): FileBasedConfig = InMemoryConfig(parent, fs)

    override fun openJGitConfig(parent: Config?, fs: FS): FileBasedConfig = InMemoryConfig(parent, fs)

    /** Null, because JGit would otherwise read `git/ignore` in `~/.config`, even without `XDG_CONFIG_HOME`. */
    override fun getXdgConfigDirectory(fs: FS): Path? = null

    override fun getXdgCacheDirectory(fs: FS): Path? = null
}

/** A config that starts empty and never touches the disk. JGit requires a [FileBasedConfig], hence the unused file. */
private class InMemoryConfig(parent: Config?, fs: FS) : FileBasedConfig(parent, File("in-memory"), fs) {
    override fun load() = Unit

    override fun save() = Unit

    override fun isOutdated(): Boolean = false
}
