package no.rosbach.pass.git.transport

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.AuthenticationTimedOut
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.HostKeyChanged
import no.rosbach.pass.core.errors.LocalNetworkBlocked
import no.rosbach.pass.core.errors.RemoteError
import no.rosbach.pass.core.errors.RemoteRejected
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.git.GitCredentialProvider
import no.rosbach.pass.git.GitEnvironment
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.HostKeyStatus
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.ssh.SshPublicKey
import no.rosbach.pass.git.ssh.SshSigner
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.client.channel.ChannelExec
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver
import org.apache.sshd.client.future.ConnectFuture
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.client.session.ClientSession.ClientSessionEvent
import org.apache.sshd.common.NamedFactory
import org.apache.sshd.common.SshConstants
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.io.nio2.Nio2Session
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.common.signature.Signature
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.core.CoreModuleProperties
import org.eclipse.jgit.api.TransportConfigCallback
import org.eclipse.jgit.api.errors.GitAPIException
import org.eclipse.jgit.api.errors.JGitInternalException
import org.eclipse.jgit.errors.TransportException
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.RemoteSession
import org.eclipse.jgit.transport.SshSessionFactory
import org.eclipse.jgit.transport.SshTransport
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.URIish
import org.eclipse.jgit.util.FS
import org.eclipse.jgit.util.QuotedString
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ReadPendingException
import java.nio.file.FileSystemException
import java.security.PublicKey
import java.util.EnumSet
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * How long to wait for a server. [connect] is until the host key is accepted. [authentication] includes PIN entry and
 * touching the card. [idle] is for a server that stops answering a git command.
 */
data class SshTimeouts(
    val connect: Duration = 15.seconds,
    val authentication: Duration = 120.seconds,
    val idle: Duration = 30.seconds,
)

/**
 * What is needed to reach a remote. [permit] is asked before each connection, and its error ends that before anything is
 * tried. It may take as long as the user does.
 */
class GitAccess(
    val credentials: GitCredentialProvider,
    val knownHosts: KnownHosts,
    val timeouts: SshTimeouts = SshTimeouts(),
    val permit: suspend (RemoteUrl) -> Outcome<Unit, LocalNetworkBlocked> = { Unit.ok() },
)

/**
 * Runs [block] with a callback that makes JGit's commands use one SSH connection to [remote], so that several commands
 * cost one signature. The connection is opened by the first command that needs it and closed however this ends. It
 * stays open while [block] is suspended between commands.
 *
 * The callback decides where the commands go: [remote] is asked for its own path, whatever URL JGit was given.
 *
 * An exception from JGit in [block] becomes an error. When the connection failed for a reason of its own, such as an
 * unknown host key or a card error, that is the error. Cancelling closes the connection, which ends JGit's blocking
 * calls, and cancels a PIN prompt. Only the lookup of the host's address can't be interrupted.
 */
internal suspend fun <T> withSshConnection(
    remote: RemoteUrl,
    access: GitAccess,
    block: suspend (TransportConfigCallback) -> T,
): Outcome<T, RemoteError> {
    GitEnvironment.install()
    val signers = access.credentials.sshSigners(remote).ifError { return it.err() }
    access.permit(remote).ifError { return it.err() }
    return withContext(Dispatchers.IO) {
        val connection = SshConnection(remote, access, signers, coroutineContext.job)
        // Undispatched, so that it is in place even when the caller is cancelled right now.
        val closeOnCancel = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                connection.close()
            }
        }
        try {
            block(connection::configure).ok()
        } catch (e: GitAPIException) {
            connection.errorFor(e).err()
        } catch (e: IOException) {
            connection.errorFor(e).err()
        } catch (e: JGitInternalException) {
            connection.errorFor(e).err()
        } finally {
            connection.close()
            closeOnCancel.cancel()
        }
    }
}

/**
 * One MINA client with at most one session, given to every JGit transport that asks. JGit and MINA only pass exceptions
 * on, so the first error with a type of its own is kept in [failure].
 */
private class SshConnection(
    private val remote: RemoteUrl,
    private val access: GitAccess,
    signers: List<SshSigner>,
    callerJob: Job,
) : SshSessionFactory(), AutoCloseable {
    private val timeouts = access.timeouts
    private val failure = AtomicReference<RemoteError?>()

    /** Parent of the signing, so that it can be stopped without cancelling the caller, as when time runs out. */
    private val signing = Job(callerJob)
    private val agent = SignerAgent(signers, signing, ::record)

    /** What the server, or the negotiation with it, said when it ended the connection. */
    @Volatile
    private var refusal: String? = null

    private val client: SshClient = isolatedClient()

    /** Guards [closed] and [connecting], which [close] uses from another thread. */
    private val lock = Any()
    private var closed = false
    private var connecting: ConnectFuture? = null

    // Only used by the coroutine that runs JGit.
    private var attempted = false
    private var session: ClientSession? = null
    private var lastChannel: ChannelExec? = null

    fun configure(transport: Transport) {
        check(transport is SshTransport) { "The connection is for SSH only" }
        transport.sshSessionFactory = this
        // JGit applies this to each read and write, and so not to pauses between commands.
        transport.timeout = timeouts.idle.inWholeSeconds.coerceIn(1, MAX_JGIT_TIMEOUT).toInt()
    }

    override fun getType(): String = "pass-kmp"

    override fun getSession(uri: URIish?, credentials: CredentialsProvider?, fs: FS?, tms: Int): RemoteSession {
        // A second attempt could ask for the PIN again.
        if (failure.get() != null) throw TransportException("The connection failed earlier")
        val open = session ?: connect().also { session = it }
        return SharedSession(open)
    }

    /** Reads nothing from the user's `~/.ssh`, and offers no way to log in but [agent]. */
    private fun isolatedClient(): SshClient = SshClient.setUpDefaultClient().apply {
        hostConfigEntryResolver = HostConfigEntryResolver.EMPTY
        keyIdentityProvider = KeyIdentityProvider.EMPTY_KEYS_PROVIDER
        // Its own algorithms, since the client's are for the host key.
        userAuthFactories = listOf(UserAuthPublicKeyFactory(USER_SIGNATURES))
        agentFactory = SignerAgentFactory(agent)
        setServerKeyVerifier { _, _, key -> isTrusted(key) }
        addSessionListener(RefusalListener())
        // Both are measured here instead. MINA's would also end the connection while git works on local files.
        CoreModuleProperties.AUTH_TIMEOUT.set(this, java.time.Duration.ZERO)
        CoreModuleProperties.IDLE_TIMEOUT.set(this, java.time.Duration.ZERO)
    }

    private fun connect(): ClientSession {
        attempted = true
        val start = TimeSource.Monotonic.markNow()
        val knownTypes = access.knownHosts.keyTypes(remote.host, remote.port).ifError { fail(it) }
        client.signatureFactories = hostSignatures(knownTypes)

        val address = InetSocketAddress(remote.host, remote.port)
        if (address.isUnresolved) fail(RemoteUnreachable(remote.host))
        val future = startConnecting(address)
        if (!future.await(timeouts.connect.toJavaDuration()) || !future.isConnected) {
            fail(RemoteUnreachable(remote.host))
        }

        // A TCP connection says little: the server may still be silent, or not be the right one.
        val opened = future.clientSession
        val remaining = (timeouts.connect - start.elapsedNow()).coerceAtLeast(1.milliseconds)
        val events = opened.waitFor(KEY_EXCHANGE_ENDED, remaining.toJavaDuration())
        if (ClientSessionEvent.WAIT_AUTH !in events) {
            fail(refusal?.let(::rejected) ?: RemoteUnreachable(remote.host))
        }
        authenticate(opened)
        return opened
    }

    private fun startConnecting(address: InetSocketAddress): ConnectFuture = synchronized(lock) {
        if (closed) throw TransportException("The connection is closed")
        client.start()
        client.connect(remote.user, address).also { connecting = it }
    }

    private fun authenticate(opened: ClientSession) {
        val future = opened.auth()
        val _ = future.await(timeouts.authentication.toJavaDuration())
        if (future.isSuccess) return
        val end = future.exception as? SshException
        val code = end?.disconnectCode ?: 0
        fail(
            when {
                code == SshConstants.SSH2_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE ->
                    AuthenticationRejected(remote.host)
                // Either side hung up with another reason.
                code > 0 -> rejected(refusal?.ifBlank { null } ?: end?.message.orEmpty())
                agent.isSigning && !hasHungUp(opened) -> AuthenticationTimedOut(remote.host)
                else -> RemoteUnreachable(remote.host)
            },
        )
    }

    /**
     * Whether the server has closed the connection of [opened] while a signer is at work. The signer blocks the thread
     * that MINA reads with, so MINA doesn't know. This reads in its place, so the connection can't be used afterwards.
     */
    private fun hasHungUp(opened: ClientSession): Boolean {
        val socket = (opened.ioSession as? Nio2Session)?.socket ?: return false
        val start = TimeSource.Monotonic.markNow()
        return try {
            // It may have said something before that.
            while (start.elapsedNow() < HANGUP_TIMEOUT) {
                val reading = socket.read(ByteBuffer.allocate(HANGUP_BUFFER_BYTES))
                val read = reading.get(HANGUP_TIMEOUT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                if (read < 0) return true
            }
            false
        } catch (_: TimeoutException) {
            false
        } catch (_: ExecutionException) {
            true // reset, or closed on this side
        } catch (_: ReadPendingException) {
            false // the signer has just finished, and MINA reads again
        }
    }

    /** Called by MINA, on its own thread, before anything is signed. */
    private fun isTrusted(key: PublicKey): Boolean {
        val publicKey = SshPublicKey(Base64.encode(ByteArrayBuffer().apply { putRawPublicKey(key) }.compactData))
        val status = access.knownHosts.check(remote.host, remote.port, publicKey).ifError {
            record(it)
            return false
        }
        when (status) {
            HostKeyStatus.TRUSTED -> return true
            HostKeyStatus.UNKNOWN ->
                record(UnknownHostKey(remote.host, remote.port, publicKey.base64, publicKey.fingerprint))
            HostKeyStatus.CHANGED -> record(HostKeyChanged(remote.host, remote.port, publicKey.fingerprint))
        }
        return false
    }

    private fun record(error: RemoteError) {
        val _ = failure.compareAndSet(null, error)
    }

    /** Ends the attempt to connect with [error], or with the one recorded before it, which is the cause. */
    private fun fail(error: RemoteError): Nothing {
        record(error)
        throw TransportException("The connection failed")
    }

    /** Translates an exception from a JGit command. */
    fun errorFor(e: Exception): RemoteError {
        failure.get()?.let { return it }
        val causes = generateSequence<Throwable>(e) { it.cause }.take(MAX_CAUSES).toList()
        val transportError = causes.firstOrNull { it is TransportException }
        if (transportError == null || causes.any { it is FileSystemException }) {
            return GitIoFailure("git", printable("${e::class.simpleName}: ${e.message}"))
        }
        // JGit reports a lost connection as a missing repository. A server that refuses says so with the exit status,
        // and may hang up right after.
        val refused = (lastChannel?.exitStatus ?: 0) != 0
        val lost = attempted && session?.isOpen != true || causes.any { it is InterruptedIOException }
        return if (lost && !refused) RemoteUnreachable(remote.host) else rejected(transportError.message.orEmpty())
    }

    /** Can be called several times and from any thread. Each call returns when everything is closed. */
    override fun close() {
        synchronized(lock) {
            closed = true
            val _ = connecting?.cancel()
        }
        signing.cancel()
        val _ = client.close(true).await(CLOSE_TIMEOUT.toJavaDuration())
    }

    private inner class RefusalListener : SessionListener {
        override fun sessionNegotiationEnd(
            session: Session?,
            clientProposal: Map<KexProposalOption, String>?,
            serverProposal: Map<KexProposalOption, String>?,
            negotiatedOptions: Map<KexProposalOption, String>?,
            reason: Throwable?,
        ) {
            if (reason != null) refusal = reason.message
        }

        override fun sessionDisconnect(
            session: Session?,
            reason: Int,
            msg: String?,
            language: String?,
            initiator: Boolean,
        ) {
            if (!initiator) refusal = msg.orEmpty()
        }
    }

    private inner class SharedSession(private val session: ClientSession) : RemoteSession {
        /** Only the service is taken from [commandName]. The path is always that of [remote]. */
        override fun exec(commandName: String, timeout: Int): Process {
            val service = GIT_SERVICES.firstOrNull { commandName.startsWith("$it ") }
                ?: throw TransportException("Not a git command")
            val channel = session.createExecChannel("$service ${QuotedString.BOURNE.quote(remote.path)}")
            lastChannel = channel
            val opening = channel.open()
            if (!opening.await(timeouts.idle.toJavaDuration())) throw InterruptedIOException("No answer")
            val _ = opening.verify()
            return ExecProcess(channel, timeouts.idle)
        }

        /** The connection outlives a single transport. */
        override fun disconnect() = Unit
    }
}

/** A command on the server, in the form JGit wants. */
private class ExecProcess(private val channel: ChannelExec, private val timeout: Duration) : Process() {
    override fun getOutputStream(): OutputStream = channel.invertedIn

    override fun getInputStream(): InputStream = channel.invertedOut

    override fun getErrorStream(): InputStream = channel.invertedErr

    override fun waitFor(): Int {
        val _ = channel.waitFor(ENDED, 0L)
        return exitValue()
    }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
        ClientChannelEvent.TIMEOUT !in channel.waitFor(ENDED, unit.toMillis(timeout).coerceAtLeast(1))

    /** JGit asks right after the output ended, when the status may still be on its way. -1 when there is none. */
    override fun exitValue(): Int {
        val _ = channel.waitFor(ENDED, timeout.inWholeMilliseconds.coerceAtLeast(1))
        return channel.exitStatus ?: -1
    }

    /** Gracefully, so that the server learns that the channel is closed. */
    override fun destroy() {
        val _ = channel.close(false)
    }

    private companion object {
        val ENDED: Set<ClientChannelEvent> =
            EnumSet.of(ClientChannelEvent.EXIT_STATUS, ClientChannelEvent.EXIT_SIGNAL, ClientChannelEvent.CLOSED)
    }
}

/**
 * The algorithms to ask for the server's host key in, by preference. Those for [knownTypes] come first, so that a server
 * that still has a known key presents that one. The others follow, so that a key of another type is seen, and reported
 * as changed. Never SHA-1, nor certificates, which only a CA could vouch for.
 */
private fun hostSignatures(knownTypes: Set<String>): List<NamedFactory<Signature>> =
    HOST_SIGNATURES.sortedByDescending { KeyUtils.getCanonicalKeyType(it.name) in knownTypes }

private val HOST_SIGNATURES: List<NamedFactory<Signature>> = listOf(
    BuiltinSignatures.ed25519,
    BuiltinSignatures.nistp256,
    BuiltinSignatures.nistp384,
    BuiltinSignatures.nistp521,
    BuiltinSignatures.rsaSHA512,
    BuiltinSignatures.rsaSHA256,
).filter { it.isSupported }

private val USER_SIGNATURES: List<NamedFactory<Signature>> =
    listOf(BuiltinSignatures.rsaSHA512, BuiltinSignatures.rsaSHA256)

private val KEY_EXCHANGE_ENDED: Set<ClientSessionEvent> =
    EnumSet.of(ClientSessionEvent.WAIT_AUTH, ClientSessionEvent.CLOSED)

private val GIT_SERVICES = listOf("git-upload-pack", "git-receive-pack")
private val CLOSE_TIMEOUT = 5.seconds

/** For what has arrived already, so it needn't be long. */
private val HANGUP_TIMEOUT = 100.milliseconds
private const val HANGUP_BUFFER_BYTES = 4096
private const val MAX_CAUSES = 20

/** In seconds. JGit converts it to milliseconds in an `Int`. */
private const val MAX_JGIT_TIMEOUT = Int.MAX_VALUE / 1000L

private const val MAX_DETAIL_LENGTH = 300

private fun rejected(message: String) = RemoteRejected(printable(message))

/**
 * [text] made safe to show, as it may come from a hostile server: on one line, cut to length, and without control and
 * formatting characters, which could rewrite a terminal or reverse the text.
 */
internal fun printable(text: String): String = text
    .take(MAX_DETAIL_LENGTH * 2)
    .replace(Regex("[\\p{Cntrl}\\p{C}\\p{Z}]+"), " ")
    .trim()
    .take(MAX_DETAIL_LENGTH)
    .let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
