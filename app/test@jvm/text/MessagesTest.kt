package no.rosbach.pass.app.text

import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.browse.ChangeState
import no.rosbach.pass.app.conflict.Conflict
import no.rosbach.pass.app.conflict.ConflictText
import no.rosbach.pass.app.store.ImportedKey
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.store.TrustedKey
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.ExpiredRecipient
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.errors.*
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.sync.ConflictSide.LOCAL
import no.rosbach.pass.core.sync.ConflictSide.REMOTE
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.SubkeyUsage.AUTHENTICATION
import no.rosbach.pass.crypto.keys.SubkeyUsage.ENCRYPTION
import no.rosbach.pass.git.SetAside
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class MessagesTest {
    @TempDir
    lateinit var directory: Path

    private val fingerprint = Fingerprint("0123456789ABCDEF0123456789ABCDEF01234567")
    private val expiry = Instant.parse("2026-12-01T12:00:00Z")

    /** At least one of each leaf, with [text] wherever there can be text from outside. */
    private fun errors(text: String): List<Any> = listOf(
        EntryNotFound(text), StoreIoFailure(text, text), FieldMissing(text), ClipboardBusy,
        CardStatusError(0x6982), MalformedCardData(text), WrongPin(3), WrongPin(1), WrongPin(0), PinBlocked, PinTooLong,
        PinKdfUnsupported, PinEntryCancelled, NoMatchingKey(listOf(text, text), text),
        NoMatchingKey(listOf(text), null),
        IntegrityCheckFailed, NotIntegrityProtected, UnsupportedMessage(text), MalformedMessage(text),
        RemoteUnreachable(text), UnknownHostKey(text, 22, text, text), HostKeyChanged(text, 2222, text),
        AuthenticationRejected(text), AuthenticationTimedOut(text), RemoteRejected(text), LocalNetworkBlocked,
        GitIoFailure(text, text), CloneTargetNotEmpty, RemoteHasNoBranch, UnrepresentableNames(List(5) { text }), RemoteHistoryRewritten,
        NoAuthenticationKey, UnsupportedCardKey(text), UnsupportedRemote(text), AppFileUnusable(text, text),
        NoGpgId(""), NoGpgId(text), RecipientNotFound(text), NotAClone(text),
        FilesChangedOutside(text, List(5) { text }),
        InvalidEntryName(text, text), EntryAlreadyExists(text), EntryChanged(text), NameTooSimilar(text, text),
        OtherRecipients(""), OtherRecipients(text), RecipientUntrusted(text, fingerprint),
        RecipientExpired(text, text, expiry), RecipientRevoked(text, text), KeyChanged,
    ) + CardUnavailableReason.entries.map(::CardUnavailable)

    private fun warnings(text: String): List<KeyWarning> = listOf(
        KeyWarning.NotFound(text),
        KeyWarning.Untrusted(text, fingerprint),
        KeyWarning.Revoked(text, ENCRYPTION),
        KeyWarning.Expired(text, ENCRYPTION, expiry),
        KeyWarning.ExpiresSoon(text, AUTHENTICATION, expiry, 30),
    )

    /** What each set says about [error], for the sets that have it. */
    private fun messages(error: Any): List<String> = listOfNotNull(
        (error as? CopyError)?.message(),
        (error as? SyncError)?.message(),
        (error as? UseCardError)?.message(),
        (error as? SetupError)?.message(),
        (error as? StartError)?.message(),
        (error as? OpenError)?.message(),
        (error as? CardIoError)?.message(),
        (error as? CardFailure)?.message(),
        (error as? RemoteError)?.message(),
        (error as? AppFileUnusable)?.message(),
        (error as? CreateEntryError)?.message(),
        (error as? EditEntryError)?.message(),
        (error as? DeleteEntryError)?.message(),
        (error as? MoveEntryError)?.message(),
        (error as? WriteEntryError)?.message(),
        (error as? EncryptError)?.message(),
        (error as? EditorError)?.message(),
        (error as? TrustKeyError)?.message(),
    )

    private fun allMessages(text: String) = errors(text).flatMap(::messages) + warnings(text).map { it.message() } +
        errors(text).filterIsInstance<ImportKeyError>().map { it.message() }

    @Test
    fun `a phone asks for the tap, and says why the last one didn't do`() {
        val hold = "Hold your YubiKey to the back of the phone, or plug it in."
        assertEquals(hold, tapMessage(null))
        assertEquals(hold, tapMessage(CardUnavailable(CardUnavailableReason.NO_CARD)))
        assertEquals(
            "The YubiKey was gone too soon. Hold it a little longer.",
            tapMessage(CardUnavailable(CardUnavailableReason.REMOVED)),
        )
        assertEquals(
            "That isn't a YubiKey with your keys. Try the right one.",
            tapMessage(CardUnavailable(CardUnavailableReason.NOT_OPENPGP)),
        )
        assertEquals(
            "The YubiKey doesn't answer. Pull it out and plug it in again.",
            tapMessage(CardUnavailable(CardUnavailableReason.NOT_ANSWERING)),
        )
        assertEquals(
            "The YubiKey didn't answer. Trying again.", tapMessage(CardUnavailable(CardUnavailableReason.TRYING_AGAIN)),
        )
        assertEquals("Reading the YubiKey. Keep it there.", READING_CARD)
    }

    @Test
    fun `a failed import is about the file that was chosen, and not about the store`() {
        val errors: List<ImportKeyError> =
            listOf(AppFileUnusable("/tmp/key.asc", "it has a secret key"), RecipientNotFound("a@example.invalid"))
        assertEquals(
            listOf(
                "No key was imported. /tmp/key.asc can't be used. It has a secret key.",
                "No key was imported. The file has no key that can be used for a@example.invalid. Choose another file.",
            ),
            errors.map { it.message() },
        )
    }

    @Test
    fun `a conflict has the name of the entry or the file, through forDisplay`() {
        val version = ConflictVersion("1", expiry)
        val titles = listOf("work/a\u202Eb.gpg", ".gpg-id")
            .map { Conflict(listOf(ConflictedFile(it, version, version))).title() }
        assertEquals(listOf("work/a\uFFFDb", ".gpg-id"), titles)
    }

    @Test
    fun `an entry that wasn't repaired is named, through forDisplay`() {
        val name = EntryName.parse("work/a\u202Eb").throwIfError()
        val message = EntryChanged("work/a\u202Eb").notRepaired(name)
        assertTrue(message.startsWith("work/a\uFFFDb wasn't repaired. "), message)
        assertFalse('\u202E' in message)
    }

    @Test
    fun `a key that was saved without the store being read says that it was`() {
        val unread = StoreIoFailure("list", "no\u202E access")
        val imported = assertNotNull(ImportedKey(isUsed = false, hasOther = false, unread).note("a@example.invalid"))
        assertTrue(imported.startsWith("The key was imported, but the store can't be read now. "), imported)
        val trusted = assertNotNull(TrustedKey(unread).note())
        assertTrue(trusted.startsWith("The key is trusted now, but the store can't be read. "), trusted)
        for (note in listOf(imported, trusted)) assertContains(note, unread.message())
        assertNull(TrustedKey(unread = null).note())
        assertNull(ImportedKey(isUsed = true, hasOther = false, unread = null).note("a@example.invalid"))
        assertEquals(
            "Your file's key was imported, but it isn't used: there is another key for a\uFFFD, which goes first.",
            ImportedKey(isUsed = false, hasOther = true, unread = null).note("a\u202E"),
        )
        // It may have been trusted before, and there needn't be another one.
        assertTrue(imported.endsWith("asks you to trust the key, unless you have done that already."), imported)
        assertEquals(
            "Your file's key was imported, but the app still finds no key for a\uFFFD. Import it again.",
            ImportedKey(isUsed = false, hasOther = false, unread = null).note("a\u202E"),
        )
    }

    @Test
    fun `an entry that was renamed on one side says where it is, and what choosing that loses`() {
        val changed = ConflictVersion("1", expiry)
        val renamed = ConflictVersion(id = null, expiry, renamedTo = "work/\u202Enew.gpg")
        val here = Conflict(listOf(ConflictedFile("work/a.gpg", local = renamed, remote = changed)))
        val there = Conflict(listOf(ConflictedFile("work/a.gpg", local = changed, remote = renamed)))
        assertEquals(
            listOf(
                "Renamed to work/\uFFFDnew just now. It has the password from before the change on the other device.",
                "Renamed to work/\uFFFDnew just now. It has the password from before the change on this device.",
            ),
            listOf(here.renamedNote(LOCAL, "just now"), there.renamedNote(REMOTE, "just now")),
        )
        assertEquals(
            "This keeps only work/\uFFFDnew, with the older password. The newer one will then only be in the git " +
                "history. Choose \"Other device\" to keep both entries: work/a with the newer password, and " +
                "work/\uFFFDnew with the older one.",
            here.renamedWarning(LOCAL, "Other device"),
        )
        for (side in listOf(LOCAL, REMOTE)) {
            val [renames, keeps] = if (side == LOCAL) here to there else there to here
            assertNotNull(renames.renamedWarning(side, "x"))
            assertNull(keeps.renamedWarning(side, "x"))
            assertNull(keeps.renamedNote(side, "x"))
        }
    }

    /** The classes in a sealed set. `KClass.sealedSubclasses` would need kotlin-reflect. */
    private fun leaves(set: Class<*>): Set<Class<*>> =
        if (set.isSealed) set.permittedSubclasses.flatMap(::leaves).toSet() else setOf(set)

    private fun leaves(vararg sets: KClass<*>): Set<Class<*>> = sets.flatMap { leaves(it.java) }.toSet()

    @Test
    fun `every error has a message`() {
        val shown = leaves(
            CopyError::class, SyncError::class, UseCardError::class, SetupError::class, StartError::class,
            OpenError::class, CardIoError::class, AppFileUnusable::class, CreateEntryError::class,
            EditEntryError::class, DeleteEntryError::class, MoveEntryError::class,
            EditorError::class, TrustKeyError::class,
        )
        assertTrue(shown.size > 30, "$shown")
        assertEquals(shown, errors("text").map { it.javaClass }.toSet())
        assertEquals(leaves(KeyWarning::class), warnings("text").map { it.javaClass }.toSet())

        for (message in allMessages("text")) {
            assertTrue(message.endsWith("."), message)
            assertFalse(message.endsWith(".."), message)
        }
    }

    @Test
    fun `an error says the same in every set, but for a change that git recorded`() {
        for (error in errors("text")) {
            val expected = if (error is GitIoFailure) 2 else 1
            assertEquals(expected, messages(error).toSet().size, "$error: ${messages(error)}")
        }
    }

    @Test
    fun `a change that failed names the entry`() {
        val name = EntryName.parse("personal/a\u202Eb").throwIfError()
        assertEquals(
            "personal/a\uFFFDb wasn't renamed. There is an entry work/new already. Choose another name.",
            ChangeState.Renaming(name, isBusy = false, EntryAlreadyExists("work/new")).failure(),
        )
        assertEquals(
            "personal/a\uFFFDb wasn't deleted. ${EntryNotFound("x").message()}",
            ChangeState.Deleting(name, isBusy = false, EntryNotFound("x")).failure(),
        )
        assertNull(ChangeState.Deleting(name, isBusy = true, error = null).failure())
    }

    @Test
    fun `a change that git recorded isn't to be made again`() {
        val error = GitIoFailure("save", "the disk is full")
        val expected = "The change is saved, so don't make it again. But the store's files don't have it yet, since " +
            "git failed (save). The disk is full. They get it with the next change or sync, or when the app starts."
        assertEquals(expected, error.recordedMessage())
        assertEquals(expected, (error as CreateEntryError).message())
        assertEquals(expected, (error as EditEntryError).message())
        assertEquals(expected, (error as DeleteEntryError).message())
        assertEquals(expected, (error as MoveEntryError).message())
        assertEquals(expected, (error as EditorError).message())
    }

    @Test
    fun `no message has a control character`() {
        for (message in allMessages("a\u0000\u001B[2J\r\n\t\u202E\u200B\u2028\uDB40\uDC41z")) {
            assertFalse(message.any { it.isISOControl() }, message)
            assertEquals(message.forDisplay(), message)
        }
    }

    @Test
    fun `a wrong PIN says how many attempts are left`() {
        assertEquals("Wrong PIN. 2 attempts left.", WrongPin(2).message())
        assertEquals("Wrong PIN. 1 attempt left before the PIN is blocked.", WrongPin(1).message())
        assertEquals(PinBlocked.message(), WrongPin(0).message())
        assertEquals(
            "The PIN is blocked. Unblock it with the reset code or admin PIN, for example with \"gpg --card-edit\".",
            PinBlocked.message(),
        )
    }

    @Test
    fun `a card that can't be used says why`() {
        for (reason in CardUnavailableReason.entries) {
            assertEquals(reason.userMessage, CardUnavailable(reason).message())
        }
        assertContains(CardStatusError(0x0A82).message(), "0A82")
    }

    @Test
    fun `a changed host key names the host and the fingerprint`() {
        val message = HostKeyChanged("example.com", 2222, "SHA256:abc").message()
        assertTrue(message.startsWith("Someone may be intercepting the connection."), message)
        for (part in listOf("example.com", "2222", "SHA256:abc")) assertContains(message, part)
    }

    @Test
    fun `an expired key says whose it is, when, and what to do`() {
        assertEquals(
            "The encryption subkey of alice@example.com expired on 2026-12-01. Renew it and commit the new public key to " +
                ".gpg-identities/.",
            KeyWarning.Expired("alice@example.com", ENCRYPTION, expiry).message(ZoneOffset.UTC),
        )
        assertEquals(
            "The authentication subkey of alice@example.com expires on 2026-12-01. Renew it and commit the new public " +
                "key to .gpg-identities/.",
            KeyWarning.ExpiresSoon("alice@example.com", AUTHENTICATION, expiry, 30).message(ZoneOffset.UTC),
        )
    }

    @Test
    fun `dates are in the time zone of the user`() {
        val warning = KeyWarning.Expired("test@example.invalid", ENCRYPTION, Instant.parse("2026-12-01T23:30:00Z"))
        assertContains(warning.message(ZoneId.of("Europe/Oslo")), "2026-12-02")
        assertContains(warning.message(ZoneId.of("America/New_York")), "2026-12-01")
    }

    @Test
    fun `files that were changed outside the app are named, but only the first three`() {
        assertEquals(
            "Files in the app's copy of the store were changed outside the app, so nothing was synced: a, b. " +
                "Put the files back, or undo the changes in /example/store, and sync again.",
            FilesChangedOutside("/example/store", listOf("a", "b")).message(),
        )
        assertContains(FilesChangedOutside("/", List(5) { "f$it" }).message(), "synced: f0, f1, f2 and 2 more. Put")
    }

    @Test
    fun `putting files back names them, and says where they go`() {
        val aside = Path.of("/example/aside")
        val question = FilesChangedOutside("/example/store", listOf("a", "b\u202E")).question(aside)
        assertEquals(
            "Put these files back as the app left them? a, b\uFFFD. Those that were changed or added are moved to a new " +
                "folder in $aside first, and those that were deleted come back.",
            question,
        )
        assertContains(FilesChangedOutside("/", List(102) { "f$it" }).question(Path.of("/a")), "f99 and 2 more. Those")

        val directory = Path.of("/example/aside/1")
        val both = SetAside(directory, listOf("a"), listOf("a", "b"))
        assertEquals("1 file moved to /example/aside/1. 2 files put back.", both.message())
        assertEquals("1 file put back.", SetAside(directory, emptyList(), listOf("a")).message())
    }

    @Test
    fun `a file that is cut says how much isn't shown`() {
        assertNull(ConflictText("a", notShown = 0).notShownMessage())
        fun message(notShown: Int) = ConflictText("a", notShown).notShownMessage().orEmpty()
        assertContains(message(1), "1 byte at the end of this file isn't shown")
        assertContains(message(9), "9 bytes at the end of this file aren't shown")
    }

    @Test
    fun `a change that is refused says why`() {
        assertEquals(
            "personal/example.com was changed on another device, or by another program, since you opened it. Nothing " +
                "was changed.",
            EntryChanged("personal/example.com").message(),
        )
        assertEquals("This name can't be used: name is empty.", InvalidEntryName("", "name is empty").message())
        assertEquals(
            "There is an entry personal/example.com already. Choose another name.",
            EntryAlreadyExists("personal/example.com").message(),
        )
        assertEquals(
            "personal/Example.com is too much like personal/example.com, which is in the store already: some " +
                "computers can't tell them apart. Choose another name.",
            NameTooSimilar("personal/Example.com", "personal/example.com").message(),
        )
        assertEquals(
            "The entries in work are for other recipients than this one, so it can't be moved there. Make a new " +
                "entry there instead.",
            OtherRecipients("work").message(),
        )
        assertContains(OtherRecipients("").message(), "The entries at the top of the store are for")
    }

    @Test
    fun `a key that can't be encrypted to says the same as its warning`() {
        val [spec, id] = "test@example.invalid" to "0123456789ABCDEF"
        assertEquals(KeyWarning.Untrusted(spec, fingerprint).message(), RecipientUntrusted(spec, fingerprint).message())
        val expired = KeyWarning.Expired(spec, ENCRYPTION, expiry)
        assertEquals(expired.message(), RecipientExpired(spec, id, expiry).message())
        assertEquals(KeyWarning.Revoked(spec, ENCRYPTION).message(), RecipientRevoked(spec, id).message())
    }

    @Test
    fun `details are sentences`() {
        assertEquals(
            "Git failed (log in). No card has been chosen in the settings.",
            GitIoFailure("log in", "no card has been chosen in the settings").message(),
        )
        assertEquals("The store can't be synced. There is no repository.", NotAClone("There is no repository.").message())
    }

    @Test
    fun `what a server says keeps its letters, since it can start with a name`() {
        assertEquals(
            "The server refused the request: ssh://git@example.com/store.git: no access.",
            RemoteRejected("ssh://git@example.com/store.git: no access").message(),
        )
        assertEquals("The server refused the request.", RemoteRejected("").message())
    }

    @Test
    fun `a setting that is out of range keeps its name`() {
        val settings = SettingsFile.open(AppPaths(directory)).throwIfError()
        for ([name, change] in listOf<Pair<String, (Settings) -> Settings>>(
            "pinIdleMinutes" to { it.copy(pinIdleMinutes = 0) },
            "trustedKeys" to { it.copy(trustedKeys = setOf("x")) },
        )) {
            val error = assertIs<Outcome.Err<AppFileUnusable>>(settings.update(change)).error
            assertContains(error.message(), ". The setting $name ")
        }
    }

    @Test
    fun `the question about expired keys names each of them, and says how to renew them`() {
        val first = ExpiredRecipient("a@example.invalid", "AAAA", Instant.parse("2026-01-02T12:00:00Z"))
        val second = ExpiredRecipient("b\u202E", "BBBB", Instant.parse("2026-03-04T12:00:00Z"))
        assertEquals(
            "The encryption key of a@example.invalid expired on 2026-01-02. Encrypt to the expired key anyway? The app " +
                "doesn't ask again until it is restarted.",
            listOf(first).question(ZoneOffset.UTC),
        )
        assertEquals(
            "The encryption key of a@example.invalid expired on 2026-01-02. The encryption key of b\uFFFD expired on " +
                "2026-03-04. Encrypt to the expired keys anyway? The app doesn't ask again until it is restarted.",
            listOf(first, second).question(ZoneOffset.UTC),
        )
        assertContains(listOf(first).renewHint(), "Renew it")
        assertContains(listOf(first, second).renewHint(), "Renew them")
    }

    @Test
    fun `a name that some devices can't have gets a warning`() {
        assertContains(
            assertNotNull(EntryName.parse("work/a:b").throwIfError().portabilityWarning()),
            "Windows doesn't allow ':' in a name.",
        )
        assertNull(EntryName.parse("work/a").throwIfError().portabilityWarning())
    }

    @Test
    fun `a long list is cut`() {
        val message = UnrepresentableNames(List(1000) { "name$it" }).message()
        assertContains(message, "name0, name1, name2 and 997 more.")
    }

    @Test
    fun `a store without any gpg-id says so`() =
        assertTrue(NoGpgId("").message().startsWith("There is no .gpg-id in this store."))
}
