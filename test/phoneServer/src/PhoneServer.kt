package no.rosbach.pass.phoneserver

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.moveTo
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** What the store has, all with the login `alice`. */
private val entries = listOf(
    "client-a/vpn",
    "personal/example.com",
    "personal/mail.example/alice",
    "work/example.org",
    "work/wiki.example",
)

/**
 * Serves a store with [entries] over SSH until it is ended, for a new test key that it writes to the directory in the
 * argument: `key.asc`, the secret key, `url`, the address of the store, and `port`, the last of them.
 */
fun main(args: Array<String>) {
    val directory = Path(args.single())
    val key = TestKeys.rsa()
    val pins = object : PinProvider {
        override suspend fun requestPin(request: PinRequest): Pin? = null
    }
    val session = CardSession(SimCardConnector(SoftwareOpenPgpCard(key)), pins)
    val identity = runBlocking { CardSshIdentity.read(session) }.throwIfError()
    val server = GitTestServer(directory.resolve("remote.git"), identity.publicKey)

    val crypto = PassCrypto(PublicKeyring.of(key.publicRing), setOf(key.primaryFingerprint), session)
    fun encrypted(content: String): ByteArray = Plaintext(content.encodeToByteArray())
        .use { crypto.encrypt(it, listOf(key.recipient)) }.throwIfError().bytes

    val files = entries.map { name ->
        RemoteFile("$name.gpg", encrypted("pw-$name\nlogin: alice\nurl: https://example.com/$name\n"))
    }
    server.repository.commitFiles(
        "main",
        file(".gpg-id", key.recipient + "\n"),
        RemoteFile(".gpg-identities/0.asc", key.publicArmored()),
        *files.toTypedArray(),
    )

    directory.resolve("key.asc").writeBytes(key.secretArmored())
    directory.resolve("url").writeText("ssh://git@127.0.0.1:${server.remote.port}${server.remote.path}")
    directory.writeWhole("port", server.remote.port.toString())
    Thread.currentThread().join()
}

/** So that whoever waits for the file never sees a part of it. */
private fun Path.writeWhole(name: String, text: String) {
    val part = resolve("$name.part")
    part.writeText(text)
    val _ = part.moveTo(resolve(name))
}
