package no.rosbach.pass.crypto.keys

import org.bouncycastle.bcpg.ArmoredInputStream
import org.bouncycastle.openpgp.PGPException
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** The public keys that entries can be encrypted to. Versions of the same key are merged into one ring. */
class PublicKeyring private constructor(
    private val rings: List<PGPPublicKeyRing>,
    /** One line per unreadable file: `<file name>: <reason>`. */
    val warnings: List<String>,
) {
    /**
     * Finds the key for a `.gpg-id` line: a primary fingerprint (40 hex digits, spaces allowed), a long key ID of a
     * primary or subkey (16 hex digits), or an email address. Hex forms may start with `0x`. The first loaded match
     * wins, and primary key IDs go before subkey IDs. Null when nothing matches or the form isn't supported.
     */
    fun resolve(spec: String): PGPPublicKeyRing? {
        val trimmed = spec.trim()
        FINGERPRINT.matchEntire(trimmed.replace(" ", ""))?.let { match ->
            val fingerprint = match.groupValues[1].hexToByteArray()
            return rings.firstOrNull { it.publicKey.hasFingerprint(fingerprint) }
        }
        LONG_KEY_ID.matchEntire(trimmed)?.let { match ->
            val keyId = match.groupValues[1].hexToLong()
            return rings.firstOrNull { it.publicKey.keyID == keyId }
                ?: rings.firstOrNull { KeyInspector.hasBoundSubkey(it, keyId) }
        }
        if (!EMAIL.matches(trimmed)) return null
        return rings.firstOrNull { ring ->
            ring.publicKey.userIDs.asSequence().any { it.contains("<$trimmed>", ignoreCase = true) }
        }
    }

    companion object {
        private val FINGERPRINT = Regex("(?:0[xX])?([0-9a-fA-F]{40})")
        private val LONG_KEY_ID = Regex("(?:0[xX])?([0-9a-fA-F]{16})")
        private val EMAIL = Regex("[^\\s<>@]+@[^\\s<>@]+")

        /** Loads armored or binary key files. A file that can't be read is skipped as a whole, with a warning. */
        fun load(files: List<Path>): PublicKeyring {
            var rings = emptyList<PGPPublicKeyRing>()
            val warnings = mutableListOf<String>()
            for (file in files) {
                try {
                    val loaded = parse(Files.readAllBytes(file))
                    if (loaded.isEmpty()) warnings += "${file.fileName}: contains no public key"
                    rings = loaded.fold(rings, ::merge)
                } catch (e: IOException) {
                    warnings += "${file.fileName}: ${e.reason()}"
                } catch (e: PGPException) {
                    warnings += "${file.fileName}: ${e.reason()}"
                } catch (e: RuntimeException) {
                    // Bouncy Castle's parser throws various unchecked exceptions on malformed packets. One bad file
                    // must not take down the whole keyring.
                    warnings += "${file.fileName}: ${e.reason()}"
                }
            }
            return PublicKeyring(rings, warnings)
        }

        fun of(vararg rings: PGPPublicKeyRing): PublicKeyring =
            PublicKeyring(rings.fold(emptyList(), ::merge), emptyList())

        private fun merge(rings: List<PGPPublicKeyRing>, added: PGPPublicKeyRing): List<PGPPublicKeyRing> {
            val index = rings.indexOfFirst { it.publicKey.hasFingerprint(added.publicKey.fingerprint) }
            if (index < 0) return rings.plusElement(added) // A ring is itself iterable, so `+` would add its keys.
            return rings.toMutableList().also { it[index] = PGPPublicKeyRing.join(it[index], added) }
        }

        private fun parse(content: ByteArray): List<PGPPublicKeyRing> {
            // Binary OpenPGP packets always start with the high bit set; armor is ASCII.
            val isBinary = content.isNotEmpty() && content[0] < 0
            if (isBinary) return publicKeyRings(PGPObjectFactory(content, BcKeyFingerprintCalculator()))

            val input = ByteArrayInputStream(content)
            return buildList {
                // Each armored stream ends with its block; a file may hold several.
                while (input.available() > 0) {
                    addAll(publicKeyRings(PGPObjectFactory(ArmoredInputStream(input), BcKeyFingerprintCalculator())))
                }
            }
        }

        private fun publicKeyRings(objects: PGPObjectFactory): List<PGPPublicKeyRing> =
            generateSequence { objects.nextObject() }.filterIsInstance<PGPPublicKeyRing>().toList()

        private fun Exception.reason(): String = when (this) {
            is NoSuchFileException -> "file not found"
            is AccessDeniedException -> "access denied"
            else -> message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: this::class.java.simpleName
        }
    }
}
