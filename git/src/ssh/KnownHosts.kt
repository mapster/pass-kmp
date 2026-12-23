package no.rosbach.pass.git.ssh

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** Whether a host is known by the key it presents: yes, the host isn't known, or it is known by other keys only. */
enum class HostKeyStatus { TRUSTED, UNKNOWN, CHANGED }

/**
 * The host keys the user trusts, in [file], and GitHub's, which are built in. The file is the app's own, in the format
 * of OpenSSH's `known_hosts`, and need not exist.
 *
 * A line that isn't understood makes the whole file an error, since skipping it could make a changed key look unknown.
 * That includes hashed names, patterns and `@` markers, which this class never writes.
 */
class KnownHosts(private val file: Path) {
    private class Entry(val names: List<String>, val key: SshPublicKey)

    fun check(host: String, port: Int, key: SshPublicKey): Outcome<HostKeyStatus, GitIoFailure> =
        keysOf(host, port).map { keys ->
            when {
                key in keys -> HostKeyStatus.TRUSTED
                keys.isEmpty() -> HostKeyStatus.UNKNOWN
                else -> HostKeyStatus.CHANGED
            }
        }

    /** The types of the host's trusted keys, such as `ssh-ed25519`. Empty for an unknown host. */
    fun keyTypes(host: String, port: Int): Outcome<Set<String>, GitIoFailure> =
        keysOf(host, port).map { keys -> keys.map { it.type }.toSet() }

    /**
     * Trusts [key] from now on. Fails when the host has become known by another key in the meantime, since a changed
     * key can't be accepted here. Existing lines are kept as they are.
     */
    @Synchronized
    fun trust(key: UnknownHostKey): Outcome<Unit, GitIoFailure> {
        val publicKey = SshPublicKey(key.key)
        require(publicKey.fingerprint == key.fingerprint) { "The fingerprint is of another key" }
        require(HOST.matches(key.host)) { "Not a host name" }

        when (check(key.host, key.port, publicKey).ifError { return it.err() }) {
            HostKeyStatus.TRUSTED -> return Unit.ok()
            HostKeyStatus.CHANGED -> return GitIoFailure(OPERATION, "the host is known by another key").err()
            HostKeyStatus.UNKNOWN -> Unit
        }
        val line = "${nameOf(key.host, key.port)} ${publicKey.type} ${publicKey.base64}\n"
        return io {
            val existing = readFile()
            val separator = if (existing.isEmpty() || existing.endsWith('\n')) "" else "\n"
            writeAtomically((existing + separator + line).encodeToByteArray())
        }
    }

    private fun keysOf(host: String, port: Int): Outcome<List<SshPublicKey>, GitIoFailure> {
        val name = nameOf(host, port)
        val entries = readEntries().ifError { return it.err() }
        val builtIn = if (name in GITHUB_NAMES) gitHubKeys else emptyList()
        return (builtIn + entries.filter { name in it.names }.map { it.key }).ok()
    }

    private fun readEntries(): Outcome<List<Entry>, GitIoFailure> {
        val lines = io { readFile() }.ifError { return it.err() }.lines()
        val entries = mutableListOf<Entry>()
        for ([index, line] in lines.withIndex()) {
            val text = line.trim()
            if (text.isEmpty() || text.startsWith('#')) continue
            entries += parseLine(text) ?: return GitIoFailure(OPERATION, "line ${index + 1} can't be read").err()
        }
        return entries.ok()
    }

    /** Reads `name[,name…] type base64 [comment]`. */
    private fun parseLine(line: String): Entry? {
        val fields = line.split(WHITESPACE, limit = 4)
        if (fields.size < 3) return null
        val [names, type, base64] = fields
        val hosts = names.lowercase().split(',')
        if (!hosts.all { NAME.matches(it) }) return null
        val key = SshPublicKey.parse(base64) ?: return null
        return if (key.type == type) Entry(hosts, key) else null
    }

    /** The content of [file], empty when it doesn't exist. Throws `IOException`, also for text that isn't UTF-8. */
    private fun readFile(): String = try {
        Files.readAllBytes(file).decodeToString(throwOnInvalidSequence = true)
    } catch (_: NoSuchFileException) {
        ""
    }

    /** Replaces [file] in one step, so a crash leaves the old content or the new. Throws `IOException`. */
    private fun writeAtomically(content: ByteArray) {
        val directory = file.toAbsolutePath().parent
        if (!Files.isDirectory(directory)) Files.createDirectories(directory, *ownerOnly("rwx------"))
        val temp = directory.resolve(".${file.fileName}.tmp-${UUID.randomUUID()}")
        try {
            Files.createFile(temp, *ownerOnly("rw-------"))
            FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** Creation attributes for these POSIX [permissions]; none on a filesystem without them. */
    private fun ownerOnly(permissions: String): Array<FileAttribute<*>> =
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)))
        } else {
            emptyArray()
        }

    private inline fun <T> io(block: () -> T): Outcome<T, GitIoFailure> = try {
        block().ok()
    } catch (e: IOException) {
        GitIoFailure(OPERATION, listOfNotNull(e::class.simpleName, e.message).joinToString(": ")).err()
    }

    private companion object {
        const val OPERATION = "known hosts"
        const val SSH_PORT = 22
        val WHITESPACE = Regex("[ \t]+")
        val HOST = Regex("[A-Za-z0-9._-]+")
        val NAME = Regex("[a-z0-9._-]+|\\[[a-z0-9._-]+]:[0-9]+")

        /** GitHub also serves SSH on the HTTPS port, for networks that block port 22. */
        val GITHUB_NAMES = setOf("github.com", "[ssh.github.com]:443")

        /** A host as OpenSSH writes it: the port is only there when it isn't the default. */
        fun nameOf(host: String, port: Int): String =
            if (port == SSH_PORT) host.lowercase() else "[${host.lowercase()}]:$port"
    }
}

/** The `ssh_keys` in https://api.github.com/meta, as of 2026-12-23. */
internal val gitHubKeys: List<SshPublicKey> = listOf(
    SshPublicKey("AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl"),
    SshPublicKey(
        "AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBEmKSENjQEezOmxkZMy7opKgwFB9nkt5YRrYMjNuG5N87uRgg6CL" +
            "rbo5wAdT/y6v0mKV0U2w0WZ2YB/++Tpockg=",
    ),
    SshPublicKey(
        "AAAAB3NzaC1yc2EAAAADAQABAAABgQCj7ndNxQowgcQnjshcLrqPEiiphnt+VTTvDP6mHBL9j1aNUkY4Ue1gvwnGLVlOhGeYrnZaMgRK" +
            "6+PKCUXaDbC7qtbW8gIkhL7aGCsOr/C56SJMy/BCZfxd1nWzAOxSDPgVsmerOBYfNqltV9/hWCqBywINIR+5dIg6JTJ72pcEpEjc" +
            "YgXkE2YEFXV1JHnsKgbLWNlhScqb2UmyRkQyytRLtL+38TGxkxCflmO+5Z8CSSNY7GidjMIZ7Q4zMjA2n1nGrlTDkzwDCsw+wqFP" +
            "GQA179cnfGWOWRVruj16z6XyvxvjJwbz0wQZ75XK5tKSb7FNyeIEs4TT4jk+S4dhPeAUC5y+bDYirYgM4GC7uEnztnZyaVWQ7B38" +
            "1AK4Qdrwt51ZqExKbQpTUNn+EjqoTwvqNj4kqx5QUCI0ThS/YkOxJCXmPUWZbhjpCg56i+2aB6CmK2JGhn57K5mj0MNdBXA4/Wnw" +
            "H6XoPWJzK5Nyu2zB3nAZp+S5hpQs+p1vN1/wsjk=",
    ),
)
