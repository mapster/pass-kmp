package no.rosbach.pass.git.ssh

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SshPublicKeyTest {
    // A throwaway key made with ssh-keygen. The fingerprint is what `ssh-keygen -lf` prints for it.
    private val modulus = BigInteger(
        "d127c77b8ca366599ec21997e38a497f34023fcb0126ea5fd79eee6320804913f88ccaa5e9b33f02c3826d6629aa942c" +
            "83abc47e5cb7fbd9a41f5958147f5d08678f21e1367f53170923c0e927833bafeb6857472b3d714c7c67cacc6ad68364" +
            "4a6240fb3cdca906d4139dbe85cb8e7dd83e3d6078acec4afdcaf03d65f4a532297995d9754b10f74f878665c7b65d55" +
            "2255ac1627e5e137f79b2fd18742774f7e25af5d835224645ea6b3c5acf2b85c3495568401e05cee1b5c4e92e74c141d" +
            "14aaaa312bbc4a6583c0c7b521aa525f73e74dac6121aec6a8e4191b0880441eb508ac75560095257b7cb01da79e741d" +
            "3f8ec2c0fbae129d2e211d17e2861aff",
        16,
    )
    private val base64 =
        "AAAAB3NzaC1yc2EAAAADAQABAAABAQDRJ8d7jKNmWZ7CGZfjikl/NAI/ywEm6l/Xnu5jIIBJE/iMyqXpsz8Cw4JtZimqlCyD" +
            "q8R+XLf72aQfWVgUf10IZ48h4TZ/UxcJI8DpJ4M7r+toV0crPXFMfGfKzGrWg2RKYkD7PNypBtQTnb6Fy4592D49YHis7Er9" +
            "yvA9ZfSlMil5ldl1SxD3T4eGZce2XVUiVawWJ+XhN/ebL9GHQndPfiWvXYNSJGReprPFrPK4XDSVVoQB4FzuG1xOkudMFB0U" +
            "qqoxK7xKZYPAx7UhqlJfc+dNrGEhrsao5BkbCIBEHrUIrHVWAJUle3ywHaeedB0/jsLA+64SnS4hHRfihhr/"
    private val fingerprint = "SHA256:aFuN+Qh7gjYKEkyB60CgVrnjb4WmaZdMaZhdfUDMIVk"

    @Test
    fun `an RSA key is encoded as ssh-keygen does`() {
        val key = SshPublicKey.rsa(modulus, BigInteger.valueOf(65537))

        assertEquals(SshPublicKey(base64), key)
        assertEquals("ssh-rsa", key.type)
        assertEquals(279, key.blob.size)
    }

    @Test
    fun `SshPublicKey fingerprint is the one ssh-keygen prints`() {
        assertEquals(fingerprint, SshPublicKey(base64).fingerprint)
    }

    @Test
    fun `the type of another key is read from the key`() {
        assertEquals("ssh-ed25519", SshPublicKey("AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").type)
    }

    @Test
    fun `text that is not a key is rejected`() {
        // Not base64, no padding, too short for a length, an empty type, and a length beyond the end.
        for (invalid in listOf("", "not base64!", "AAAAAWE", "AAAA", "AAAAAA==", "f////2E=", "/////2E=", " $base64")) {
            assertNull(SshPublicKey.parse(invalid), invalid)
            assertFailsWith<IllegalArgumentException>(invalid) { SshPublicKey(invalid) }
        }
    }
}
