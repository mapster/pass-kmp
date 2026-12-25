package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.card.PcscCardConnector
import no.rosbach.pass.cardsim.SerialGuard
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.RemoteHasNoBranch
import no.rosbach.pass.core.errors.RemoteRejected
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.KeyInspector
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.SubkeyUsage
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.api.Git
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.fail
import kotlin.time.Clock

/**
 * Clones, commits and pushes with the authentication key of a real test YubiKey. Agents must not run it. Set the card
 * up with `scripts/setup-hw-test-card.sh`, and connect only that card. Then:
 * ```
 * source ~/pass-kmp-hw-test/hw-test.env
 * read -rs PASSKMP_HW_PIN && export PASSKMP_HW_PIN
 * ./kotlin test -m git -p jvm --include-tag hardware
 * ```
 * Expected: it prints the card's SSH public key and each step, and passes. Touch the YubiKey whenever it blinks; it
 * makes four signatures. It is skipped when a variable is missing or another card is connected.
 *
 * The variables are those of `PcscHardwareTest`: `PASSKMP_HW_TEST=1`, `PASSKMP_HW_CARD_SERIAL`, `PASSKMP_HW_PUBKEY` and
 * `PASSKMP_HW_PIN`. A wrong PIN costs one attempt, and ends the test.
 *
 * The server is in this process, unless `PASSKMP_HW_GIT_URL` names a real test repository, such as
 * `git@github.com:<owner>/<test-store>.git`. To prepare it:
 * 1. Give it one commit, with a `.gpg-id` that has the fingerprint of the test key and nothing else. The test prints
 *    the fingerprint.
 * 2. On GitHub, add the public key that the test prints as a **write-enabled deploy key** of the repository.
 *
 * The test adds an entry `personal/hw-test-<timestamp>` there and removes it again, which leaves two commits. If it
 * fails in between, the entry may be left behind. Only GitHub's host keys are trusted, so another host fails.
 */
@Tag("hardware")
class GitHardwareTest {
    @TempDir
    lateinit var directory: Path

    /** One test, so that a mistyped `PASSKMP_HW_PIN` costs a single PIN attempt. */
    @Test
    fun `syncs with the test card`() = runBlocking<Unit> {
        assumeTrue(System.getenv("PASSKMP_HW_TEST") == "1", "PASSKMP_HW_TEST is not 1")
        val connector = SerialGuard(PcscCardConnector(), serial = requiredEnv("PASSKMP_HW_CARD_SERIAL")) {
            abort("The inserted card is not PASSKMP_HW_CARD_SERIAL")
        }
        val pin = requiredEnv("PASSKMP_HW_PIN")
        val session = CardSession(connector, CachingPinProvider(GivesPinOnce(pin), PinCachePolicy.UntilCleared))
        val keyring = PublicKeyring.load(listOf(Path.of(requiredEnv("PASSKMP_HW_PUBKEY"))))
        val ring = assertNotNull(
            keyring.resolve(TEST_EMAIL),
            "PASSKMP_HW_PUBKEY has no key for $TEST_EMAIL: ${keyring.warnings}",
        )
        val recipient = Fingerprint.of(ring.publicKey.fingerprint)
        println("Test key: $recipient")

        val retries = session.withCard { _, info -> info.userPinRetriesLeft }.orFail("Reading the card")
        assumeTrue(retries > 0, "The test card's PIN is blocked")
        val identity = CardSshIdentity.read(session).orFail("Reading the SSH key")
        println("Public key of the card:\n${identity.toLine()}")
        val authenticationKeys = KeyInspector.subkeys(ring, SubkeyUsage.AUTHENTICATION)
            .map { Fingerprint.of(it.key.fingerprint) }
        assertContains(authenticationKeys, identity.fingerprint, "The card's key isn't the [A] subkey of the test key")

        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(session, identity)).ok()
        }
        val access = GitAccess(credentials, KnownHosts(directory.resolve("known_hosts")))
        val crypto = PassCrypto(keyring, setOf(recipient), session)
        val url = System.getenv("PASSKMP_HW_GIT_URL")
        if (!url.isNullOrEmpty()) {
            return@runBlocking syncWith(RemoteUrl.parse(url).orFail("PASSKMP_HW_GIT_URL"), access, crypto, recipient)
        }
        GitTestServer(directory.resolve("remote.git"), identity.publicKey).use { server ->
            server.repository.commitFiles("main", file(".gpg-id", "$recipient\n"))
            access.knownHosts.trust(server.hostKey("ssh-ed25519")).orFail("Trusting the test server")
            syncWith(server.remote, access, crypto, recipient)
        }
    }

    /** Adds an entry, removes it, and checks that [remote] got both commits. */
    private suspend fun syncWith(remote: RemoteUrl, access: GitAccess, crypto: PassCrypto, recipient: Fingerprint) {
        val name = EntryName.parse("personal/hw-test-${Clock.System.now().epochSeconds}").orFail("The entry name")
        val target = directory.resolve("store")
        clone(remote, target, access, recipient).use { repository ->
            val store = PasswordStore(target)
            // Before anything is written, in case the URL is that of another store.
            val recipients = store.recipientsFor(name).ifError { emptyList() }
            assertEquals(listOf(recipient.hex), recipients, "The test repository's .gpg-id must have only the test key")

            val service = PassService(store, crypto, history = repository)
            service.create(name, Entry.new("test".toCharArray(), login = null, url = null)).orFail("Writing the entry")
            push(repository, "the new entry")
            service.delete(name, service.versionOf(name).orFail("Reading the entry")).orFail("Deleting the entry")
            push(repository, "its removal")
        }

        // What the server has, and not what the first clone thinks it has.
        val check = directory.resolve("check")
        clone(remote, check, access, recipient).close()
        val messages = Git.open(check.toFile()).use { git -> git.log().setMaxCount(2).call().map { it.fullMessage } }
        val expected = listOf("Remove $name from store.", "Add given password for $name to store.")
        assertEquals(expected, messages, "the last commits on the server")
        println("Done. The server has both commits.")
    }

    private suspend fun clone(
        remote: RemoteUrl,
        target: Path,
        access: GitAccess,
        recipient: Fingerprint,
    ): GitStoreRepository {
        println("Cloning from ${remote.host}. $TOUCH")
        val author = CommitIdentity("pass-kmp test", TEST_EMAIL)
        return GitStoreRepository.clone(remote, target, author, access).ifError { error ->
            when (error) {
                is UnknownHostKey -> fail(
                    "${error.host} is unknown, and this test trusts only GitHub. Its key is ${error.fingerprint}.",
                )
                RemoteHasNoBranch -> fail(
                    "The test repository is empty. Give it one commit, with a .gpg-id that has the line $recipient",
                )
                is AuthenticationRejected -> fail(
                    "${error.host} refused the card's key. Add the public key above as a write-enabled deploy key.",
                )
                else -> failed("Cloning", error)
            }
        }
    }

    private suspend fun push(repository: GitStoreRepository, what: String) {
        println("Pushing $what. $TOUCH")
        val result = repository.sync().ifError { error ->
            if (error is RemoteRejected) fail("The server refused the push. Is the deploy key write-enabled? $error")
            failed("Pushing $what", error)
        }
        assertEquals(Synced(pulled = 0, pushed = 1), result)
    }

    /**
     * [UnhandledErrorException][no.rosbach.pass.core.UnhandledErrorException] would only give the name of the error.
     */
    private fun <T, E : Any> Outcome<T, E>.orFail(step: String): T = ifError { failed(step, it) }

    private fun failed(step: String, error: Any): Nothing =
        fail(if (error is WrongPin) "PASSKMP_HW_PIN is wrong: $error" else "$step failed: $error")

    /** Has [pin] for one request only, so that a rejected PIN is never sent again. The cache has it after that. */
    private class GivesPinOnce(pin: String) : PinProvider {
        private var left: String? = pin

        override suspend fun requestPin(request: PinRequest): Pin? =
            left?.let { Pin(it.toCharArray()) }.also { left = null }
    }

    private fun requiredEnv(name: String): String {
        val value = System.getenv(name)
        assumeTrue(!value.isNullOrEmpty(), "$name is not set")
        return value
    }

    private companion object {
        const val TEST_EMAIL = "test@example.invalid"
        const val TOUCH = "Touch the YubiKey if it blinks."
    }
}
