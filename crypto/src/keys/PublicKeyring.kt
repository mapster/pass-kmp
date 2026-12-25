package no.rosbach.pass.crypto.keys

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.ok
import org.bouncycastle.bcpg.ArmoredInputStream
import org.bouncycastle.openpgp.PGPException
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSecretKeyRing
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * What is in a key file that all could be read: its public keys, and whether it [hasSecretKey] too, which is never
 * among them.
 */
class KeyFile(val keyring: PublicKeyring, val hasSecretKey: Boolean)

/** The public keys that entries can be encrypted to. Versions of the same key are merged into one ring. */
class PublicKeyring private constructor(
    /** One for each key, in the order they were loaded in. */
    val rings: List<PGPPublicKeyRing>,
    /** One line per unreadable file: `<file name>: <reason>`. */
    val warnings: List<String>,
) {
    /**
     * Finds the key for a `.gpg-id` line: a primary fingerprint (40 hex digits, spaces allowed), a long key ID of a
     * primary or subkey (16 hex digits), or an email address in a user ID that the key itself has certified. Hex forms
     * may start with `0x`. The first loaded match wins, and primary key IDs go before subkey IDs. Null when nothing
     * matches or the form isn't supported.
     */
    fun resolve(spec: String): PGPPublicKeyRing? = matches(spec).firstOrNull()

    /** All keys that match as in [resolve], which gives the first of them. */
    fun resolveAll(spec: String): List<PGPPublicKeyRing> = matches(spec).distinct().toList()

    private fun matches(spec: String): Sequence<PGPPublicKeyRing> {
        val trimmed = spec.trim()
        val all = rings.asSequence()
        FINGERPRINT.matchEntire(trimmed.replace(" ", ""))?.let { match ->
            val fingerprint = match.groupValues[1].hexToByteArray()
            return all.filter { it.publicKey.hasFingerprint(fingerprint) }
        }
        LONG_KEY_ID.matchEntire(trimmed)?.let { match ->
            val keyId = match.groupValues[1].hexToLong()
            return all.filter { it.publicKey.keyID == keyId } + all.filter { KeyInspector.hasBoundSubkey(it, keyId) }
        }
        return if (EMAIL.matches(trimmed)) all.filter { KeyInspector.hasEmail(it, trimmed) } else emptySequence()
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
                    val loaded = parse(Files.readAllBytes(file)).filterIsInstance<PGPPublicKeyRing>()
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

        /** Reads the [content] of a key file, armored or binary. It is an error when any of it can't be read. */
        fun parseFile(content: ByteArray): Outcome<KeyFile, MalformedMessage> {
            fun malformed(e: Exception) = MalformedMessage(e.reason()).err()
            return try {
                val objects = parse(content)
                val rings = objects.filterIsInstance<PGPPublicKeyRing>()
                KeyFile(of(*rings.toTypedArray()), hasSecretKey = objects.any { it is PGPSecretKeyRing }).ok()
            } catch (e: IOException) {
                malformed(e)
            } catch (e: PGPException) {
                malformed(e)
            } catch (e: RuntimeException) {
                // As in [load]. Nothing here suspends, so this can't swallow a CancellationException.
                malformed(e)
            }
        }

        fun of(vararg rings: PGPPublicKeyRing): PublicKeyring =
            PublicKeyring(rings.fold(emptyList(), ::merge), emptyList())

        private fun merge(rings: List<PGPPublicKeyRing>, added: PGPPublicKeyRing): List<PGPPublicKeyRing> {
            val index = rings.indexOfFirst { it.publicKey.hasFingerprint(added.publicKey.fingerprint) }
            if (index < 0) return rings.plusElement(added) // A ring is itself iterable, so `+` would add its keys.
            return rings.toMutableList().also { it[index] = PGPPublicKeyRing.join(it[index], added) }
        }

        private fun parse(content: ByteArray): List<Any> {
            // Binary OpenPGP packets always start with the high bit set; armor is ASCII.
            val isBinary = content.isNotEmpty() && content[0] < 0
            if (isBinary) return objects(PGPObjectFactory(content, BcKeyFingerprintCalculator()))

            val input = ByteArrayInputStream(content)
            return buildList {
                // Each armored stream ends with its block; a file may hold several.
                while (input.available() > 0) {
                    addAll(objects(PGPObjectFactory(ArmoredInputStream(input), BcKeyFingerprintCalculator())))
                }
            }
        }

        private fun objects(factory: PGPObjectFactory): List<Any> =
            generateSequence { factory.nextObject() }.toList()

        private fun Exception.reason(): String = when (this) {
            is NoSuchFileException -> "file not found"
            is AccessDeniedException -> "access denied"
            else -> message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: this::class.java.simpleName
        }
    }
}
