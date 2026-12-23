package no.rosbach.pass.git.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.ifError
import no.rosbach.pass.git.ssh.SshPublicKey
import no.rosbach.pass.git.ssh.SshSignatureAlgorithm
import no.rosbach.pass.git.ssh.SshSigner
import org.apache.sshd.agent.SshAgent
import org.apache.sshd.agent.SshAgentFactory
import org.apache.sshd.agent.SshAgentKeyConstraint
import org.apache.sshd.agent.SshAgentServer
import org.apache.sshd.common.FactoryManager
import org.apache.sshd.common.channel.ChannelFactory
import org.apache.sshd.common.session.ConnectionService
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionContext
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.PublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.AbstractMap.SimpleImmutableEntry

/**
 * Makes [signers] available to MINA, which calls it like an SSH agent. MINA asks for a signature only after the host key
 * was accepted and the server has said that it accepts the public key.
 *
 * An agent can only fail with exceptions, which MINA buries, so a signer's error is handed to [onFailure] first. The
 * signer runs as a child of [job], on MINA's thread: cancelling [job] cancels a PIN prompt.
 */
internal class SignerAgent(
    signers: List<SshSigner>,
    private val job: CompletableJob,
    private val onFailure: (CardFailure) -> Unit,
) : SshAgent {
    /** In the order given. Keys that aren't RSA are left out, as there is no signature algorithm for them. */
    private val signersByKey: Map<PublicKey, SshSigner> = buildMap {
        for (signer in signers) putIfAbsent(signer.publicKey.toJcaOrNull() ?: continue, signer)
    }

    /** Whether a signer is at work, which includes waiting for the user. */
    @Volatile
    var isSigning: Boolean = false
        private set

    override fun getIdentities(): Iterable<Map.Entry<PublicKey, String>> =
        signersByKey.keys.map { SimpleImmutableEntry(it, "") }

    /** Refuses every algorithm but those of [SshSignatureAlgorithm], such as `ssh-rsa`, which uses SHA-1. */
    override fun sign(
        session: SessionContext?,
        key: PublicKey,
        algo: String?,
        data: ByteArray,
    ): Map.Entry<String, ByteArray> {
        val algorithm = SshSignatureAlgorithm.entries.firstOrNull { it.sshName == algo }
            ?: throw IOException("Refused the signature algorithm")
        val signer = signersByKey[key] ?: throw IOException("Unknown key")

        isSigning = true
        val result = try {
            runBlocking(job) { signer.sign(data, algorithm) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // A bug. MINA would bury it, so it goes to the caller through the job.
            val _ = job.completeExceptionally(e)
            throw e
        } finally {
            isSigning = false
        }
        val signature = result.ifError {
            onFailure(it)
            throw IOException("The signer failed")
        }
        return SimpleImmutableEntry(algorithm.sshName, signature)
    }

    override fun resolveLocalIdentity(key: PublicKey?): KeyPair? = null

    override fun addIdentity(key: KeyPair?, comment: String?, vararg constraints: SshAgentKeyConstraint?) =
        throw UnsupportedOperationException()

    override fun removeIdentity(key: PublicKey?) = throw UnsupportedOperationException()

    override fun removeAllIdentities() = throw UnsupportedOperationException()

    override fun isOpen(): Boolean = true

    /** Nothing to release: the signers belong to the caller. */
    override fun close() = Unit
}

/** Gives MINA [agent] to log in with. It is never forwarded to the server. */
internal class SignerAgentFactory(private val agent: SignerAgent) : SshAgentFactory {
    override fun createClient(session: Session?, manager: FactoryManager?): SshAgent = agent

    override fun getChannelForwardingFactories(manager: FactoryManager?): List<ChannelFactory> = emptyList()

    override fun createServer(service: ConnectionService?): SshAgentServer = throw UnsupportedOperationException()
}

private fun SshPublicKey.toJcaOrNull(): PublicKey? =
    toRsaOrNull()?.let { KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(it.modulus, it.exponent)) }
