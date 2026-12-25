package no.rosbach.pass.app.store

import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.ImportKeyError
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.files.PrivateFile
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.keys.KeyInspector
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.SubkeyUsage
import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.openpgp.PGPPublicKeyRing
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Public keys that the user has given the app for this device, in [AppPaths.keys], as `<fingerprint>.asc`. Not in the
 * store. That one is here doesn't mean that it is trusted, which only the settings say.
 *
 * Everything here reads or writes files, so don't call it on the UI thread.
 */
class LocalKeys(paths: AppPaths) {
    private val directory: Path = paths.keys

    /**
     * Reads [file], and returns the key in it that is for [recipient], without keeping it. The key must have a subkey
     * to encrypt to that it has signed itself. A file with a secret key is refused, whatever else is in it, and so is
     * one with several keys for [recipient].
     */
    fun find(file: Path, recipient: String): Outcome<FoundKey, ImportKeyError> {
        fun unusable(detail: String) = AppFileUnusable(file.toString(), detail).err()
        val content = io(file) {
            // Anything else, such as a pipe, may never end.
            if (!Files.isRegularFile(file)) return unusable("it isn't a file that is there")
            Files.newInputStream(file).use { it.readNBytes(MAX_SIZE + 1) }
        }.ifError { return it.err() }
        if (content.size > MAX_SIZE) return unusable("it is larger than 1 MiB, which no public key should be")
        val keyFile = PublicKeyring.parseFile(content)
            .ifError { return unusable("it can't be read as a key (${it.detail})") }
        if (keyFile.hasSecretKey) return unusable("it has a secret key. Choose a file with only the public key")
        if (keyFile.keyring.rings.isEmpty()) return unusable("it has no public key")

        val matching = keyFile.keyring.resolveAll(recipient)
        if (matching.size > 1) {
            return unusable("it has several keys for $recipient. Choose a file with only the right one")
        }
        val ring = matching.firstOrNull() ?: return RecipientNotFound(recipient).err()
        // Only those that the key has signed are among them.
        val subkeys = KeyInspector.subkeys(ring, SubkeyUsage.ENCRYPTION)
        if (subkeys.isEmpty()) return RecipientNotFound(recipient).err()
        if (subkeys.all { it.revoked }) return unusable("the key for $recipient was revoked")
        return FoundKey(ring).ok()
    }

    /**
     * Keeps [key], and trusts nothing. With a version of it that is here already it becomes one, so that an older file
     * can't undo what the newer one said, such as that a subkey was revoked.
     */
    @Synchronized
    fun keep(key: FoundKey): Outcome<Unit, AppFileUnusable> {
        val file = directory.resolve(key.fingerprint.hex + SUFFIX)
        // One that is broken is replaced.
        val kept = if (Files.exists(file)) read(file).ifError { null } else null
        val whole = PublicKeyring.of(*listOfNotNull(kept, key.ring).toTypedArray()).rings.single()
        val armored = ByteArrayOutputStream()
        ArmoredOutputStream(armored).use { it.write(whole.encoded) }
        return io(file) { PrivateFile(file).write(armored.toByteArray()) }
    }

    /**
     * The files that can be used, and why the others can't. Those of the keys in [trusted] come first, in that order,
     * so that a key that is imported later never takes the place of one that is trusted. Then the newest does, so that
     * one that was imported by mistake can be replaced.
     */
    internal fun load(trusted: Collection<Fingerprint>): LoadedKeys {
        val files = io(directory) {
            try {
                Files.newDirectoryStream(directory, "*$SUFFIX").use { it.toList() }
                    .associateWith { Files.getLastModifiedTime(it) }
            } catch (_: NoSuchFileException) {
                emptyMap()
            }
        }.ifError { return LoadedKeys(emptyList(), listOf(it)) }
        val broken = mutableListOf<AppFileUnusable>()
        val order = trusted.withIndex().associate { [i, fingerprint] -> fingerprint.hex + SUFFIX to i }
        val usable = files.keys.sortedWith(
            compareBy<Path> { order[it.fileName.toString()] ?: Int.MAX_VALUE }
                .thenByDescending { files.getValue(it) }
                .thenBy { it.fileName.toString() },
        ).filter { file ->
            val _ = read(file).ifError {
                broken += it
                return@filter false
            }
            true
        }
        return LoadedKeys(usable, broken)
    }

    /** The key in [file], which must be the one that the file is named after, and nothing else. */
    private fun read(file: Path): Outcome<PGPPublicKeyRing, AppFileUnusable> {
        fun unusable(detail: String) = AppFileUnusable(file.toString(), detail).err()
        val keyFile = PublicKeyring.parseFile(io(file) { Files.readAllBytes(file) }.ifError { return it.err() })
            .ifError { return unusable("it can't be read as a key (${it.detail})") }
        val ring = keyFile.keyring.rings.singleOrNull()
        val isNamedAfterIt =
            ring != null && Fingerprint.of(ring.publicKey.fingerprint).hex + SUFFIX == file.fileName.toString()
        return if (isNamedAfterIt && !keyFile.hasSecretKey) ring.ok()
        else unusable("it doesn't have just the key that it is named after")
    }

    private inline fun <T> io(file: Path, block: () -> T): Outcome<T, AppFileUnusable> = try {
        block().ok()
    } catch (e: IOException) {
        AppFileUnusable(file.toString(), listOfNotNull(e::class.simpleName, e.message).joinToString(": ")).err()
    }

    private companion object {
        const val SUFFIX = ".asc"
        const val MAX_SIZE = 1024 * 1024
    }
}

/** The [files] with a usable key each, and what is wrong with the others. */
internal class LoadedKeys(val files: List<Path>, val broken: List<AppFileUnusable>)

/** A public key from a file that the user chose. */
class FoundKey internal constructor(internal val ring: PGPPublicKeyRing) {
    val fingerprint: Fingerprint = Fingerprint.of(ring.publicKey.fingerprint)

    /** The one that stands for the key. It is text from outside, and null when the key has no valid one. */
    val userId: String? = KeyInspector.primaryUserId(ring)
}
