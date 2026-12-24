package no.rosbach.pass.gitsim

import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.SshPublicKey
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.command.AbstractCommandSupport
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.ReceivePack
import org.eclipse.jgit.transport.UploadPack
import org.eclipse.jgit.util.QuotedString
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64

/**
 * An SSH server in this process, on a free port of 127.0.0.1. It serves one bare repository, created in [directory] with
 * the default branch [branch], to whoever has [acceptedKey]. It has a host key of each of [keyTypes], and servers share
 * the key of a type.
 */
class GitTestServer(
    directory: Path,
    @Volatile var acceptedKey: SshPublicKey?,
    branch: String = "main",
    keyTypes: List<String> = hostKeyTypes,
) : AutoCloseable {
    /** The repository, for looking at it and changing it from the server's side. */
    val repository: Repository

    /** Connections made, and how many of them logged in. */
    val connections: Int get() = connectionCount.get()
    val authentications: Int get() = authenticationCount.get()

    /** The commands received, as sent. */
    val commands: MutableList<String> = CopyOnWriteArrayList()

    /** Called when a client asks whether its key is accepted, or logs in with it. It may hang up. */
    @Volatile
    var beforeAuthentication: (Session) -> Unit = {}

    /** Called on the command's thread with the command, before it is run. It may block, change things or throw. */
    @Volatile
    var beforeCommand: (String) -> Unit = {}

    /** Changes how a push is received, such as with a hook. */
    @Volatile
    var configureReceive: ReceivePack.() -> Unit = {}

    /** Changes how a clone or fetch is answered, such as what is advertised. */
    @Volatile
    var configureUpload: UploadPack.() -> Unit = {}

    private val connectionCount = AtomicInteger()
    private val authenticationCount = AtomicInteger()
    private val server = SshServer.setUpDefaultServer()

    /** Where the repository is. A copy with another path is a repository that doesn't exist. */
    val remote: RemoteUrl get() = RemoteUrl("git", "127.0.0.1", server.port, "/srv/it's a store.git")

    init {
        isolateJGit()
        Git.init().setBare(true).setInitialBranch(branch).setDirectory(directory.toFile()).call().close()
        repository = FileRepositoryBuilder().setGitDir(directory.toFile()).build()
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = KeyPairProvider.wrap(hostKeyPairs.filter { it.public.toSsh().type in keyTypes })
        server.setPublickeyAuthenticator { _, key, session ->
            beforeAuthentication(session)
            key.toSsh() == acceptedKey
        }
        server.setCommandFactory { _, command -> GitCommand(command) }
        server.addSessionListener(object : SessionListener {
            override fun sessionCreated(session: Session) {
                connectionCount.incrementAndGet()
            }

            override fun sessionEvent(session: Session, event: SessionListener.Event) {
                if (event == SessionListener.Event.Authenticated) authenticationCount.incrementAndGet()
            }
        })
        server.start()
    }

    /** The key of [type], as a client that doesn't know this server would be told. */
    fun hostKey(type: String): UnknownHostKey {
        val key = hostKeyPairs.map { it.public.toSsh() }.single { it.type == type }
        return UnknownHostKey(remote.host, remote.port, key.base64, key.fingerprint)
    }

    /** Hangs up on every client. */
    fun dropConnections() {
        for (session in server.activeSessions) session.close(true)
    }

    override fun close() {
        server.stop(true)
        repository.close()
    }

    private inner class GitCommand(command: String) : AbstractCommandSupport(command, null) {
        override fun run() {
            commands += command
            val service = command.substringBefore(' ')
            val path = QuotedString.BOURNE.dequote(command.substringAfter(' '))
            try {
                beforeCommand(command)
                if (path != remote.path) {
                    errorStream.write("fatal: '$path' does not appear to be a git repository\n".encodeToByteArray())
                    errorStream.flush()
                    return onExit(128)
                }
                when (service) {
                    "git-upload-pack" ->
                        UploadPack(repository).apply(configureUpload).upload(inputStream, outputStream, errorStream)
                    "git-receive-pack" ->
                        ReceivePack(repository).apply(configureReceive).receive(inputStream, outputStream, errorStream)
                    else -> return onExit(127)
                }
                onExit(0)
            } catch (_: Exception) {
                onExit(1) // The client went away, or the test wanted this.
            }
        }
    }

    companion object {
        /** All the types there are host keys of. */
        val hostKeyTypes = listOf("ssh-ed25519", "ecdsa-sha2-nistp256", "ssh-rsa")

        private val hostKeyPairs: List<KeyPair> by lazy {
            listOf(
                SecurityUtils.getKeyPairGenerator("EdDSA").apply { initialize(256) }.generateKeyPair(),
                KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair(),
                KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair(),
            )
        }

        private fun PublicKey.toSsh() =
            SshPublicKey(Base64.encode(ByteArrayBuffer().also { it.putRawPublicKey(this) }.compactData))
    }
}
