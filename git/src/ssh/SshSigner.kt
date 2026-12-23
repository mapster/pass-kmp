package no.rosbach.pass.git.ssh

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardFailure

/** The signature algorithms for RSA keys (RFC 8332). `ssh-rsa`, which uses SHA-1, is left out on purpose. */
enum class SshSignatureAlgorithm(val sshName: String) {
    RSA_SHA2_512("rsa-sha2-512"),
    RSA_SHA2_256("rsa-sha2-256"),
}

/** Holds, or has access to, the private key that belongs to [publicKey]. */
interface SshSigner {
    val publicKey: SshPublicKey

    /**
     * Signs [data], which is hashed here. The result is the raw RSA signature, as long as the modulus and without the
     * SSH framing.
     */
    suspend fun sign(data: ByteArray, algorithm: SshSignatureAlgorithm): Outcome<ByteArray, CardFailure>
}
