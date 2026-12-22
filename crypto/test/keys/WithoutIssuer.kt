package no.rosbach.pass.crypto.keys

import org.bouncycastle.bcpg.BCPGInputStream
import org.bouncycastle.bcpg.BCPGOutputStream
import org.bouncycastle.bcpg.SignaturePacket
import org.bouncycastle.openpgp.PGPSignature
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * This signature without its unhashed subpackets, where Bouncy Castle puts the issuer. They aren't covered by the
 * signature, so it stays valid. Its key ID reads as 0.
 */
internal fun PGPSignature.withoutIssuer(): PGPSignature {
    val packet = assertIs<SignaturePacket>(BCPGInputStream(encoded.inputStream()).readPacket())
    val stripped = SignaturePacket(
        packet.version,
        packet.signatureType,
        0L,
        packet.keyAlgorithm,
        packet.hashAlgorithm,
        packet.hashedSubPackets,
        emptyArray(),
        packet.fingerPrint,
        packet.signature,
    )
    val out = ByteArrayOutputStream()
    BCPGOutputStream(out).use { stripped.encode(it) }
    return PGPSignature(BCPGInputStream(out.toByteArray().inputStream())).also { assertEquals(0L, it.keyID) }
}
