package no.rosbach.pass.git.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.AuthenticationTimedOut
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.HostKeyChanged
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.RemoteRejected
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import no.rosbach.pass.git.GitCredentialProvider
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.ssh.SshPublicKey
import no.rosbach.pass.gitsim.GitTestServer
import org.apache.sshd.common.SshConstants
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.TransportConfigCallback
import org.eclipse.jgit.api.errors.TransportException as GitTransportException
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.transport.RefSpec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Logs in to a real SSH server with the simulated card, so a signature costs a PIN request. */
class SshConnectionTest {
    @TempDir
    lateinit var directory: Path

    private val connector = SimCardConnector(SoftwareOpenPgpCard(testKey))
    private var pinRequests = 0
    private var requestPin: suspend () -> Pin? = { Pin("123456".toCharArray()) }
    private val session = CardSession(connector, object : PinProvider {
        override suspend fun requestPin(request: PinRequest): Pin? {
            pinRequests++
            return this@SshConnectionTest.requestPin()
        }
    })
    private val identity = runBlocking { CardSshIdentity.read(session).throwIfError() }
    private val credentials = object : GitCredentialProvider {
        override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(session, identity)).ok()
    }
    private val knownHosts by lazy { KnownHosts(directory.resolve("known_hosts")) }
    private lateinit var server: GitTestServer

    @BeforeEach
    fun startServer() {
        server = GitTestServer(directory.resolve("remote.git"), identity.publicKey)
    }

    @AfterEach
    fun noThreadsRemain() {
        server.close()
        assertNoClientThreads()
    }

    private fun access(timeouts: SshTimeouts = SshTimeouts()) = GitAccess(credentials, knownHosts, timeouts)

    /** For the next server of a test, which may get the port of the one before. */
    private fun forgetHosts() {
        val _ = directory.resolve("known_hosts").deleteIfExists()
    }

    private fun trustServer(type: String = "ssh-ed25519") = knownHosts.trust(server.hostKey(type)).throwIfError()

    /** The path here is wrong on purpose: the connection asks for the remote's own. */
    private fun lsRemote(connection: TransportConfigCallback): Int = Git.lsRemoteRepository()
        .setRemote("ssh://ignored.invalid/other.git").setTransportConfigCallback(connection).call().size

    private suspend fun lsRemote(remote: RemoteUrl = server.remote, access: GitAccess = access()) =
        withSshConnection(remote, access) { lsRemote(it) }

    /** MINA's threads end shortly after the client is closed, and have the client's class in their names. */
    private fun assertNoClientThreads() {
        val start = TimeSource.Monotonic.markNow()
        fun remaining() = Thread.getAllStackTraces().keys.map { it.name }.filter { "SshClient" in it }
        while (remaining().isNotEmpty() && start.elapsedNow() < 2.seconds) Thread.sleep(10)
        assertEquals(emptyList(), remaining())
    }

    @Test
    fun `one connection and one signature serve several git commands`() = runBlocking {
        trustServer()
        val identity = PersonIdent("pass-kmp test", "test@example.invalid")
        val store = directory.resolve("store")

        Git.init().setInitialBranch("main").setDirectory(store.toFile()).call().use { git ->
            store.resolve("example.com.gpg").writeText("entry")
            git.add().addFilepattern(".").call()
            val commit = git.commit().setMessage("Add an entry").setAuthor(identity).setCommitter(identity).call()

            val fetched = withSshConnection(server.remote, access()) { connection ->
                assertEquals(0, lsRemote(connection))
                val main = RefSpec("refs/heads/main:refs/heads/main")
                git.push().setRemote("ssh://ignored.invalid/other.git").setRefSpecs(main)
                    .setTransportConfigCallback(connection).call()
                git.fetch().setRemote("ssh://ignored.invalid/other.git")
                    .setRefSpecs(RefSpec("refs/heads/main:refs/remotes/origin/main"))
                    .setTransportConfigCallback(connection).call()
            }.throwIfError()

            assertEquals(1, fetched.trackingRefUpdates.size)
            assertEquals(commit.id, server.repository.resolve("refs/heads/main"))
            assertEquals(commit.id, git.repository.resolve("refs/remotes/origin/main"))
        }

        assertEquals(1, server.connections)
        assertEquals(1, server.authentications)
        assertEquals(1, pinRequests)
        // As git quotes it, for a path with a quote in it.
        assertEquals(
            listOf("git-upload-pack", "git-receive-pack", "git-upload-pack").map { "$it '/srv/it'\\''s a store.git'" },
            server.commands,
        )
    }

    @Test
    fun `nothing is opened when no command needs it`() = runBlocking {
        assertEquals("local".ok(), withSshConnection(server.remote, access()) { "local" })

        assertEquals(0, server.connections)
    }

    @Test
    fun `an unknown host stops before the signer is used`() = runBlocking {
        val error = assertIs<UnknownHostKey>(assertIs<Outcome.Err<*>>(lsRemote()).error)

        assertEquals(server.hostKey(SshPublicKey(error.key).type), error)
        assertEquals(0, pinRequests)

        knownHosts.trust(error).throwIfError()
        assertEquals(0.ok(), lsRemote())
        assertEquals(1, pinRequests)
    }

    @Test
    fun `a changed host key is HostKeyChanged, and the signer is not used`() = runBlocking {
        val presented = server.hostKey("ssh-rsa")
        // An RSA key that isn't the server's.
        val other = identity.publicKey
        knownHosts.trust(presented.copy(key = other.base64, fingerprint = other.fingerprint)).throwIfError()

        val expected = HostKeyChanged("127.0.0.1", server.remote.port, presented.fingerprint)
        assertEquals(expected.err(), lsRemote())
        assertEquals(0, pinRequests)
    }

    @Test
    fun `a host known by one key type is not reported as changed`() = runBlocking {
        for (type in GitTestServer.hostKeyTypes) {
            GitTestServer(directory.resolve("$type.git"), identity.publicKey).use { other ->
                forgetHosts()
                knownHosts.trust(other.hostKey(type)).throwIfError()

                assertEquals(0.ok(), lsRemote(other.remote), type)
            }
        }
    }

    @Test
    fun `a host key replaced by one of another type is HostKeyChanged, and the signer is not used`() = runBlocking {
        for (known in GitTestServer.hostKeyTypes) {
            for (current in GitTestServer.hostKeyTypes - known) {
                val directory = directory.resolve("$known-$current.git")
                GitTestServer(directory, identity.publicKey, keyTypes = listOf(current)).use { other ->
                    forgetHosts()
                    knownHosts.trust(other.hostKey(known)).throwIfError()

                    val fingerprint = other.hostKey(current).fingerprint
                    val expected = HostKeyChanged("127.0.0.1", other.remote.port, fingerprint)
                    assertEquals(expected.err(), lsRemote(other.remote), "$known replaced by $current")
                    assertEquals(0, other.authentications)
                }
            }
        }
        assertEquals(0, pinRequests)
    }

    @Test
    fun `an unreadable known hosts file is an error before the signer is used`() = runBlocking {
        directory.resolve("known_hosts").writeText("not a known host\n")

        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(lsRemote()).error)
        assertEquals(0, server.connections)
    }

    @Test
    fun `a refused key is AuthenticationRejected`() = runBlocking {
        trustServer()
        server.acceptedKey = null

        assertEquals(AuthenticationRejected("127.0.0.1").err(), lsRemote())
        assertEquals(0, pinRequests, "the server refuses the key before it is used")
    }

    @Test
    fun `a card error comes back as itself`() = runBlocking {
        trustServer()

        requestPin = { Pin("654321".toCharArray()) }
        assertEquals(WrongPin(2).err(), lsRemote())
        requestPin = { null }
        assertEquals(PinEntryCancelled.err(), lsRemote())
        requestPin = { Pin("123456".toCharArray()) }
        connector.card = null
        assertEquals(CardUnavailable(CardUnavailableReason.NO_CARD).err(), lsRemote())
        assertEquals(3, pinRequests)
    }

    @Test
    fun `the PIN is not asked for again after a failure`() = runBlocking {
        trustServer()
        requestPin = { null }

        val result = withSshConnection(server.remote, access()) { connection ->
            assertFailsWith<GitTransportException> { lsRemote(connection) }
            lsRemote(connection)
        }

        assertEquals(PinEntryCancelled.err(), result)
        assertEquals(1, pinRequests)
    }

    @Test
    fun `a closed port and a silent server are RemoteUnreachable`() = runBlocking {
        val loopback = InetAddress.getByName("127.0.0.1")
        val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        val unreachable = RemoteUnreachable("127.0.0.1").err()
        assertEquals(unreachable, lsRemote(server.remote.copy(port = closedPort)))

        ServerSocket(0, 1, loopback).use { silent ->
            val start = TimeSource.Monotonic.markNow()
            val result = lsRemote(server.remote.copy(port = silent.localPort), access(SshTimeouts(connect = 1.seconds)))

            assertEquals(unreachable, result)
            assertTrue(start.elapsedNow() in 900.milliseconds..3.seconds, "took ${start.elapsedNow()}")
        }
    }

    @Test
    fun `a server that stops answering a command is RemoteUnreachable`() = runBlocking {
        trustServer()
        val done = CountDownLatch(1)
        server.beforeCommand = { done.await() }

        val result = withTimeout(5.seconds) { lsRemote(access = access(SshTimeouts(idle = 1.seconds))) }
        done.countDown()

        assertEquals(RemoteUnreachable("127.0.0.1").err(), result)
    }

    @Test
    fun `a lost connection is RemoteUnreachable`() = runBlocking {
        trustServer()
        server.beforeCommand = { server.dropConnections() }

        assertEquals(RemoteUnreachable("127.0.0.1").err(), lsRemote())
    }

    @Test
    fun `a PIN prompt that is left open ends with the authentication timeout`() = runBlocking {
        trustServer()
        requestPin = { awaitCancellation() }

        val result = withTimeout(5.seconds) {
            lsRemote(access = access(SshTimeouts(authentication = 500.milliseconds)))
        }

        assertEquals(AuthenticationTimedOut("127.0.0.1").err(), result)
    }

    @Test
    fun `a connection lost while the PIN prompt is open is RemoteUnreachable`() = runBlocking {
        trustServer()
        val timeouts = SshTimeouts(authentication = 500.milliseconds)
        for (pin in listOf(null, Pin("123456".toCharArray()))) {
            requestPin = {
                server.dropConnections()
                pin ?: awaitCancellation()
            }

            val result = withTimeout(5.seconds) { lsRemote(access = access(timeouts)) }

            assertEquals(RemoteUnreachable("127.0.0.1").err(), result, if (pin == null) "left open" else "entered")
        }
    }

    @Test
    fun `a server that hangs up during login is RemoteRejected with its reason`() = runBlocking {
        trustServer()
        server.beforeAuthentication = {
            it.disconnect(SshConstants.SSH2_DISCONNECT_TOO_MANY_CONNECTIONS, "Too many\u001B connections")
        }

        assertEquals(RemoteRejected("Too many connections").err(), lsRemote())
        assertEquals(0, pinRequests)
    }

    @Test
    fun `a missing repository is RemoteRejected`() = runBlocking {
        trustServer()

        val error = assertIs<Outcome.Err<*>>(lsRemote(server.remote.copy(path = "/srv/missing.git"))).error

        val detail = assertIs<RemoteRejected>(error).detail
        assertTrue("'/srv/missing.git' does not appear to be a git repository" in detail, detail)
    }

    @Test
    fun `signature algorithms other than rsa-sha2 are refused`() {
        val agent = SignerAgent(credentials.sshSigners(server.remote).throwIfError(), Job()) { }
        val key = agent.identities.single().key

        for (algorithm in listOf("ssh-rsa", "ssh-ed25519", null)) {
            assertFailsWith<IOException>("$algorithm") { agent.sign(null, key, algorithm, ByteArray(1)) }
        }
        assertEquals(0, pinRequests)
        assertEquals("rsa-sha2-256", agent.sign(null, key, "rsa-sha2-256", ByteArray(1)).key)
    }

    @Test
    fun `text from the server is made printable`() {
        assertEquals("a [31mred b c d", printable("a\u001B[31mred\r\nb\u202Ec\u2028 d\u0000"))
        assertEquals(300, printable("x".repeat(10_000)).length)
        assertFalse(printable("x".repeat(299) + "\uD83D\uDE00").last().isSurrogate())
    }

    @Test
    fun `a local problem is GitIoFailure, and a bug is thrown`() {
        runBlocking {
            val missing = withSshConnection(server.remote, access()) { throw NoSuchFileException("example.com.gpg") }
            assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(missing).error)
            assertIs<GitIoFailure>(
                assertIs<Outcome.Err<*>>(withSshConnection(server.remote, access()) { throw IOException("full") }).error,
            )
            assertFailsWith<IllegalStateException> { withSshConnection(server.remote, access()) { error("bug") } }

            trustServer()
            requestPin = { error("bug in the prompt") }
            assertFailsWith<IllegalStateException> { lsRemote() }
        }
    }

    @Test
    fun `cancelling while the PIN is asked for ends the call and cancels the prompt`() = runBlocking {
        trustServer()
        val asked = CompletableDeferred<Unit>()
        val promptCancelled = CompletableDeferred<Unit>()
        requestPin = {
            asked.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                promptCancelled.complete(Unit)
            }
        }
        val call = async(Dispatchers.Default) { lsRemote() }

        withTimeout(5.seconds) {
            asked.await()
            call.cancelAndJoin()
            assertTrue(promptCancelled.isCompleted)
        }
        assertNoClientThreads()
        assertEquals(0, server.authentications)
    }

    @Test
    fun `cancelling ends a call that waits for the server`() = runBlocking {
        trustServer()
        val done = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        server.beforeCommand = {
            started.complete(Unit)
            done.await()
        }
        val duringCommand = async(Dispatchers.Default) { lsRemote() }
        withTimeout(5.seconds) {
            started.await()
            duringCommand.cancelAndJoin()
        }
        done.countDown()
        assertNoClientThreads()

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silent ->
            val whileConnecting = async(Dispatchers.Default) { lsRemote(server.remote.copy(port = silent.localPort)) }
            withTimeout(5.seconds) {
                silent.accept().use { whileConnecting.cancelAndJoin() }
            }
        }
        assertNoClientThreads()
    }

    private companion object {
        val testKey = TestKeys.rsa()
    }
}
