package no.rosbach.pass.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.sync.PlainFiles
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Instant

class PassServiceTest {
    private val root: Path = createTempDirectory("passkmp-service")
    private val store = PasswordStore(root)
    private val crypto = ScanCrypto()
    private val service = PassService(store, crypto, PlainFiles(store))

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun deleteStore() = root.deleteRecursively()

    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun givenEntry(path: String, content: String = "protected") =
        store.write(name(path), Ciphertext(content.encodeToByteArray())).throwIfError()

    /** Runs [block] while nobody may read [paths]. Skips the test where permissions aren't enforced. */
    private fun withLocked(vararg paths: String, block: () -> Unit) {
        assumeTrue("posix" in root.fileSystem.supportedFileAttributeViews(), "POSIX permissions only")
        val locked = paths.map(root::resolve)
        val before = locked.map { Files.getPosixFilePermissions(it) }
        locked.forEach { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("---------")) }
        try {
            assumeFalse(Files.isReadable(locked.first()), "permissions are not enforced (running as root?)")
            block()
        } finally {
            locked.zip(before).forEach { [path, permissions] -> Files.setPosixFilePermissions(path, permissions) }
        }
    }

    private fun scan() = runBlocking { service.scanIntegrity() }

    @Test
    fun `the integrity scan goes on past an unreadable entry`() = runBlocking {
        givenEntry("a/locked")
        givenEntry("b/hidden")
        givenEntry("c/garbage", "malformed")
        givenEntry("c/old", "unprotected")

        withLocked("b", "a/locked.gpg") {
            assertEquals(
                IntegrityScan(
                    unprotected = listOf(name("c/old")),
                    malformed = listOf(name("c/garbage")),
                    unreadable = listOf("a/locked.gpg", "b"),
                    otherRecipients = emptyList(),
                    entries = 3,
                ).ok(),
                scan(),
            )
        }
    }

    @Test
    fun `an entry deleted during the integrity scan is left out`() = runBlocking {
        givenEntry("a")
        givenEntry("b/deleted")
        givenEntry("c", "unprotected")
        crypto.onJudge = { if (store.exists(name("b/deleted"))) store.delete(name("b/deleted")).throwIfError() }

        assertEquals(IntegrityScan(listOf(name("c")), emptyList(), emptyList(), emptyList(), 2).ok(), scan())
    }

    @Test
    fun `the integrity scan of an unreadable store is an error`() {
        givenEntry("store/a")

        withLocked("store") {
            val unreadable = PasswordStore(root.resolve("store"))
            val result = runBlocking { PassService(unreadable, crypto, PlainFiles(unreadable)).scanIntegrity() }
            assertIs<StoreIoFailure>(assertIs<Outcome.Err<*>>(result).error)
        }
    }

    @Test
    fun `the scan finds entries for others than their folder says`() {
        root.resolve(".gpg-id").writeText("alice\n")
        givenEntry("a", "protected for alice")
        givenEntry("b", "protected for bob")
        givenEntry("c", "protected for ?")
        givenEntry("team/a", "protected for alice")
        givenEntry("team/b", "unprotected for bob")
        root.resolve("team/.gpg-id").writeText("bob\n")
        givenEntry("none/a", "protected for alice")
        root.resolve("none/.gpg-id").writeText("# nobody\n")

        val scan = scan().throwIfError()

        assertEquals(listOf("b", "team/a"), scan.otherRecipients.map { it.path })
        assertEquals(listOf("team/b"), scan.unprotected.map { it.path })
        assertEquals(6, scan.entries)
    }

    @Test
    fun `entries whose gpg-id can't be read are reported`() {
        givenEntry("a")
        givenEntry("team/b")
        root.resolve("team/.gpg-id").writeText("bob\n")
        withLocked("team/.gpg-id") { assertEquals(listOf("team/b.gpg"), scan().throwIfError().unreadable) }
    }

    @Test
    fun `a cancelled scan ends between two entries`() = runBlocking {
        for (path in listOf("a", "b", "c")) givenEntry(path)
        var judged = 0
        val scanning = launch(start = CoroutineStart.LAZY) { val _ = service.scanIntegrity() }
        crypto.onJudge = { if (++judged == 2) scanning.cancel() }

        scanning.join()

        assertEquals(2, judged)
    }

    /** Judges a message by its text, which is `for` those it is encrypted to, if that is known. */
    private class ScanCrypto : EntryCrypto {
        var onJudge: () -> Unit = {}

        override fun isIntegrityProtected(ciphertext: Ciphertext): Outcome<Boolean, MalformedMessage> {
            onJudge()
            return when (ciphertext.bytes.decodeToString().substringBefore(" for ")) {
                "protected" -> true.ok()
                "unprotected" -> false.ok()
                else -> MalformedMessage("test").err()
            }
        }

        override fun matchesRecipients(
            ciphertext: Ciphertext,
            recipients: List<String>,
        ): Outcome<Boolean?, MalformedMessage> {
            val to = ciphertext.bytes.decodeToString().substringAfter(" for ", "?")
            return (if (to == "?") null else listOf(to) == recipients).ok()
        }

        override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean) = error("unused")
        override fun encrypt(plaintext: Plaintext, recipients: List<String>, acceptedExpired: Set<String>) =
            error("unused")
        override fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration): List<KeyHealth> =
            error("unused")
    }
}
