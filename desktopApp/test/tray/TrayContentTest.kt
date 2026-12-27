package no.rosbach.pass.tray

import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.AuthenticationTimedOut
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.HostKeyChanged
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.RemoteHistoryRewritten
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.crypto.keys.SubkeyUsage
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** What the tray says, and when. */
class TrayContentTest {
    private val now = Clock.System.now()
    private val synced = SyncState(running = false, unpushed = 0, lastSynced = now, lastError = null, emptyList())
    private val conflicted = synced.copy(
        conflicts = listOf(
            ConflictedFile("personal/example.com.gpg", ConflictVersion("a", now), ConflictVersion("b", now)),
        ),
    )
    private val expired = KeyWarning.Expired("test@example.invalid", SubkeyUsage.ENCRYPTION, now - 1.days)
    private val revoked = KeyWarning.Revoked("test@example.invalid", SubkeyUsage.ENCRYPTION)
    private val soon = KeyWarning.ExpiresSoon("test@example.invalid", SubkeyUsage.ENCRYPTION, now + 9.days, 9)
    private val untrusted = KeyWarning.Untrusted("test@example.invalid", Fingerprint("AB".repeat(20)))
    private val unknownHost = UnknownHostKey("git.example.com", 22, "key", "SHA256:abc")

    private val forUser: List<SyncError> = listOf(
        unknownHost,
        HostKeyChanged("git.example.com", 22, "SHA256:abc"),
        NoMatchingKey(emptyList(), null),
        AuthenticationRejected("git.example.com"),
        RemoteHistoryRewritten,
        FilesChangedOutside("/example/store", listOf("personal/example.com.gpg")),
    )
    private val notForUser: List<SyncError> = listOf(
        RemoteUnreachable("git.example.com"),
        AuthenticationTimedOut("git.example.com"),
        PinEntryCancelled,
        WrongPin(2),
    )

    private fun failed(error: SyncError) = synced.copy(lastError = error)

    @Test
    fun `attention is for an expired or revoked key, a conflict and a sync that needs the user`() {
        fun attention(sync: SyncState?, vararg warnings: KeyWarning) =
            trayStatus(sync, warnings.toList(), pinCached = false).attention

        assertFalse(attention(synced))
        assertFalse(attention(null))
        assertFalse(attention(synced.copy(unpushed = 2), soon, untrusted))
        assertTrue(attention(synced, untrusted, expired))
        assertTrue(attention(null, revoked))
        assertTrue(attention(conflicted))
        for (error in forUser) assertTrue(attention(failed(error)), "$error")
        for (error in notForUser) assertFalse(attention(failed(error)), "$error")
    }

    @Test
    fun `the tooltip has what is going on, and nothing from the store`() {
        val status = trayStatus(conflicted.copy(unpushed = 2), listOf(expired), pinCached = true)

        assertTrue(status.pinCached)
        assertContains(status.tooltip, "2 commits")
        assertContains(status.tooltip, "PIN is remembered")
        assertContains(status.tooltip, "expired")
        assertFalse("example" in status.tooltip, status.tooltip)
        assertContains(trayStatus(synced, emptyList(), pinCached = false).tooltip, "PIN isn't remembered")
        assertContains(trayStatus(synced.copy(unpushed = 1), emptyList(), pinCached = false).tooltip, "1 commit ")
    }

    @Test
    fun `an app that isn't ready has a status too`() {
        val status = trayStatus(AppState.Starting, pinCached = false)
        assertFalse(status.attention || status.pinCached)
        assertTrue(status.tooltip.isNotEmpty())
    }
}
