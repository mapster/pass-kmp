package no.rosbach.pass.cardsim

import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.openpgp.PGPEncryptedDataGenerator
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPLiteralDataGenerator
import org.bouncycastle.openpgp.operator.bc.BcPGPDataEncryptorBuilder
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyKeyEncryptionMethodGenerator
import java.io.ByteArrayOutputStream
import java.util.Date

/** [content] encrypted to these keys without integrity protection, as an old gpg may do. The app never writes that. */
fun List<TestKey>.encryptUnprotected(content: ByteArray): ByteArray {
    val literal = ByteArrayOutputStream()
    PGPLiteralDataGenerator().open(literal, PGPLiteralData.BINARY, "", content.size.toLong(), Date())
        .use { it.write(content) }
    val cipher = BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256).setWithIntegrityPacket(false)
    val generator = PGPEncryptedDataGenerator(cipher)
    for (key in this) {
        generator.addMethod(BcPublicKeyKeyEncryptionMethodGenerator(key.publicRing.getPublicKey(key.encryptionKeyId)))
    }
    val message = ByteArrayOutputStream()
    generator.open(message, literal.size().toLong()).use { it.write(literal.toByteArray()) }
    return message.toByteArray()
}
