package no.rosbach.pass.app.store

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.LocalNetworkBlocked
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** The user, who is asked for the local network. */
class FakePermission(override var isGiven: Boolean = false) : LocalNetworkPermission {
    var answer = false
    var asked = 0

    override suspend fun ask(): Boolean {
        asked++
        isGiven = answer
        return answer
    }
}

/** Syncs with a server that seems to have the [address]. */
@Timeout(60)
class LocalNetworkTest {
    @TempDir
    lateinit var directory: Path

    private var address = "192.168.1.2"
    private val permission = FakePermission()
    private val clone by lazy {
        val network = LocalNetwork(permission) { listOf(InetAddress.getByName(address)) }
        ClonedStore(directory, network = network)
    }
    private val lastError get() = clone.store.sync?.state?.value?.lastError

    @AfterEach
    fun close() = clone.close()

    private suspend fun change() {
        val opened = clone.open(MAIL)
        val changed = Entry.parse(Plaintext("changed\n".encodeToByteArray()))
        clone.sync.change { it.edit(clone.name(MAIL), changed, opened.version) }.throwIfError()
    }

    @Test
    fun `a sync that the user starts asks once, and works after a yes`() = runBlocking {
        clone.start(MAIL to "secret\n")
        assertEquals(LocalNetworkBlocked.err(), clone.sync.now())
        assertEquals(LocalNetworkBlocked, lastError)
        assertEquals(1, permission.asked)

        permission.answer = true
        clone.syncNow()
        assertEquals(null, lastError)
        clone.syncNow()
        assertEquals(2, permission.asked)
    }

    @Test
    fun `a sync in the background never asks`() = runBlocking {
        clone.start(MAIL to "secret\n")
        permission.answer = true
        change()
        clone.sync.afterChange()
        assertEquals(LocalNetworkBlocked, lastError)
        clone.sync.inBackground()
        assertEquals(0, permission.asked)
        assertEquals(1, clone.unpushed)

        permission.isGiven = true
        clone.syncNow()
        assertEquals(0, clone.unpushed)
        assertEquals(0, permission.asked)
    }

    @Test
    fun `nobody is asked for a server on the internet`() = runBlocking {
        address = "192.0.2.1"
        clone.start(MAIL to "secret\n")
        clone.syncNow()
        assertEquals(0, permission.asked)
    }

    private companion object {
        const val MAIL = "personal/mail"
    }
}
