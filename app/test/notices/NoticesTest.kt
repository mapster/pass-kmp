package no.rosbach.pass.app.notices

import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.text.mayBeOldMessage
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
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
import no.rosbach.pass.core.errors.UseCardError
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.SubkeyUsage
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** What the notifications say, and when. */
class NoticesTest {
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
    fun `a copy is told about with the name and the time that is left`() {
        val name = EntryName.parse("personal/example.com").throwIfError()
        assertEquals(
            Notice(NoticeKind.COPIED, "Copied personal/example.com", "Clears in 45 seconds", isBrief = true),
            copiedNotice(name, 45),
        )
        assertEquals("Clears in 1 second", copiedNotice(name, 1).body)
        val misleading = EntryName.parse("personal/a\u202Eb").throwIfError()
        assertEquals("Copied personal/a\uFFFDb", copiedNotice(misleading, 45).title)
        assertEquals("Copied the new password", copiedNotice(null, 45).title)
    }

    @Test
    fun `a copy that may be old is told about as such, for as long as it takes to read`() {
        val name = EntryName.parse("personal/example.com").throwIfError()
        val notice = copiedNotice(name, 45, mayBeOld = true)
        assertEquals("Copied personal/example.com", notice.title)
        assertEquals("${name.mayBeOldMessage()} Clears in 45 seconds", notice.body)
        assertFalse(notice.isBrief)
    }

    @Test
    fun `only the most urgent key warning is told about, and once`() {
        val notices = Notices()
        assertNull(notices.forKeys(emptyList()))

        val notice = assertNotNull(notices.forKeys(listOf(expired, soon)))

        assertEquals(NoticeKind.KEY, notice.kind)
        assertContains(notice.body, "expired on")
        assertFalse("expires on" in notice.body)
        assertNull(notices.forKeys(listOf(revoked, expired)))
        assertNull(notices.forKeys(emptyList()))
        assertNull(notices.forKeys(listOf(expired)))
    }

    @Test
    fun `a sync that needs the user is told about once, until it works again`() {
        val notices = Notices()
        assertNull(notices.forSync(synced.copy(lastSynced = null)))

        assertEquals(NoticeKind.SYNC, assertNotNull(notices.forSync(failed(unknownHost))).kind)
        assertNull(notices.forSync(failed(unknownHost).copy(running = true)))
        assertNull(notices.forSync(failed(RemoteUnreachable("git.example.com"))))
        assertNull(notices.forSync(failed(unknownHost)))

        assertNull(notices.forSync(synced))
        assertNotNull(notices.forSync(failed(unknownHost)))
    }

    @Test
    fun `another problem with the sync is told about too, but none of them twice`() {
        val notices = Notices()
        assertNotNull(notices.forSync(failed(unknownHost)))

        val conflict = assertNotNull(notices.forSync(conflicted))
        assertContains(conflict.body, "two devices")
        assertNull(notices.forSync(conflicted.copy(lastError = RemoteUnreachable("git.example.com"))))
        assertContains(
            assertNotNull(notices.forSync(conflicted.copy(lastError = AuthenticationRejected("git.example.com")))).body,
            "doesn't accept",
        )
        assertNull(notices.forSync(conflicted.copy(lastError = unknownHost)))
        assertNull(notices.forSync(conflicted))

        assertNull(notices.forSync(synced))
        assertNotNull(notices.forSync(conflicted))
    }

    @Test
    fun `a sync from the tray tells what came of it`() {
        val notices = Notices()
        fun told(outcome: Outcome<SyncResult, UseCardError>) = notices.forOutcome(outcome).let { it.title to it.body }

        assertEquals("Synced" to "Nothing had changed", told(SyncResult.Synced(0, 0).ok()))
        assertEquals("Synced" to "Pulled 1 commit", told(SyncResult.Synced(1, 0).ok()))
        assertEquals("Synced" to "Pushed 2 commits", told(SyncResult.Synced(0, 2).ok()))
        assertEquals("Synced" to "Pulled 2 commits and pushed 1", told(SyncResult.Synced(2, 1).ok()))
        assertEquals("Not synced", told(RemoteUnreachable("git.example.com").err()).first)

        assertEquals("Sync needs you", told(SyncResult.Conflicted(emptyList()).ok()).first)
        assertNull(notices.forSync(conflicted), "it was just told about")
        assertEquals("Sync needs you", told(unknownHost.err()).first)
        assertEquals("Sync needs you", told(unknownHost.err()).first, "it was asked for again")
        assertNull(notices.forSync(failed(unknownHost)))
    }

    @Test
    fun `what doesn't need the user isn't told about`() {
        val notices = Notices()
        for (error in notForUser) assertNull(notices.forSync(failed(error)), "$error")
        for (error in forUser) assertNotNull(Notices().forSync(failed(error)), "$error")
    }

    @Test
    fun `a conflict is told about without the names`() {
        val notice = assertNotNull(Notices().forSync(conflicted))
        assertFalse("example.com" in notice.title + notice.body, "$notice")
    }

    @Test
    fun `a phone tells only about keys that expire, and a conflict`() {
        fun told(sync: SyncState?, vararg warnings: KeyWarning) =
            Notices("pass").forPhone(sync, warnings.toList(), canShow = true).new.map { it.kind }

        assertEquals(emptyList(), told(null))
        assertEquals(emptyList(), told(synced, untrusted, revoked, KeyWarning.NotFound("test@example.invalid")))
        for (error in forUser + notForUser) assertEquals(emptyList(), told(failed(error)), "$error")
        assertEquals(listOf(NoticeKind.KEY), told(synced, untrusted, soon))
        assertEquals(listOf(NoticeKind.KEY), told(null, expired))
        assertEquals(listOf(NoticeKind.SYNC), told(conflicted))
        assertEquals(listOf(NoticeKind.KEY, NoticeKind.SYNC), told(conflicted.copy(lastError = unknownHost), expired))
    }

    @Test
    fun `a phone tells about each once, and about the next conflict, by the name of the app there`() {
        val notices = Notices("pass")
        fun told(sync: SyncState?, vararg warnings: KeyWarning) =
            notices.forPhone(sync, warnings.toList(), canShow = true).new
        val conflict = told(conflicted, soon).last()
        assertContains(conflict.body, "Open pass to see more.")
        assertEquals(emptyList(), told(conflicted.copy(lastError = unknownHost), expired))
        assertEquals(emptyList(), told(synced, expired))
        assertEquals(listOf(conflict), told(conflicted, expired))
    }

    @Test
    fun `a phone keeps what it can't show until it can`() {
        val notices = Notices("pass")
        fun told(sync: SyncState?, canShow: Boolean) = notices.forPhone(sync, listOf(soon), canShow).new.map { it.kind }
        assertEquals(emptyList(), told(conflicted, canShow = false))
        assertEquals(emptyList(), told(conflicted, canShow = false))
        assertEquals(listOf(NoticeKind.KEY, NoticeKind.SYNC), told(conflicted, canShow = true))
        assertEquals(emptyList(), told(conflicted, canShow = false))
        assertEquals(emptyList(), told(conflicted, canShow = true), "it was told about")

        // That one is settled unseen, and there is another one by the time that it can be shown.
        assertEquals(emptyList(), told(synced, canShow = false))
        assertEquals(listOf(NoticeKind.SYNC), told(conflicted, canShow = true))
    }

    @Test
    fun `a phone takes away what isn't true any more, and tells of the next one`() {
        val notices = Notices("pass")
        fun gone(sync: SyncState?, vararg warnings: KeyWarning) =
            notices.forPhone(sync, warnings.toList(), canShow = true).gone
        assertEquals(emptySet(), gone(conflicted, soon))
        assertEquals(emptySet(), gone(conflicted.copy(running = true, lastError = unknownHost), soon, expired))
        assertEquals(setOf(NoticeKind.SYNC), gone(synced, expired))
        // The phone never tells about this one.
        assertEquals(setOf(NoticeKind.KEY), gone(conflicted, untrusted))
        assertEquals(setOf(NoticeKind.KEY, NoticeKind.SYNC), gone(null))
        val next = notices.forPhone(conflicted, listOf(expired), canShow = true).new
        assertEquals(listOf(NoticeKind.KEY, NoticeKind.SYNC), next.map { it.kind })
    }
}
