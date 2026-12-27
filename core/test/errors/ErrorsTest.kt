package no.rosbach.pass.core.errors

import no.rosbach.pass.core.crypto.Fingerprint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class ErrorsTest {
    @Test
    fun `CardUnavailableReason user messages match the copy`() {
        val expected = mapOf(
            CardUnavailableReason.NO_SERVICE to "No smart-card service is running (on Linux: start pcscd).",
            CardUnavailableReason.NO_READER to "No smart-card reader found. Insert your YubiKey.",
            CardUnavailableReason.NO_CARD to "Insert or tap your YubiKey.",
            CardUnavailableReason.HELD_BY_OTHER_PROCESS to
                "gpg is holding your YubiKey. Run \"gpgconf --kill scdaemon\" and try again.",
            CardUnavailableReason.NOT_OPENPGP to "The connected card has no OpenPGP application.",
            CardUnavailableReason.REMOVED to "The YubiKey was removed during the operation. Try again.",
            CardUnavailableReason.NOT_ANSWERING to "The YubiKey doesn't answer. Pull it out and plug it in again.",
            CardUnavailableReason.TRYING_AGAIN to "The YubiKey didn't answer. Trying again.",
            CardUnavailableReason.SHORT_COMMANDS_ONLY to "This phone's NFC can't do this. Plug the YubiKey in.",
        )
        assertEquals(CardUnavailableReason.entries.toSet(), expected.keys)
        for ([reason, message] in expected) assertEquals(message, reason.userMessage, reason.name)
    }

    /** Exhaustive, no `else`: adding a [ReadEntryError] leaf without updating this breaks the build. */
    private fun describe(error: ReadEntryError): String = when (error) {
        is EntryNotFound -> "EntryNotFound"
        is StoreIoFailure -> "StoreIoFailure"
        is CardUnavailable -> "CardUnavailable"
        is CardStatusError -> "CardStatusError"
        is MalformedCardData -> "MalformedCardData"
        is WrongPin -> "WrongPin"
        PinBlocked -> "PinBlocked"
        PinTooLong -> "PinTooLong"
        PinKdfUnsupported -> "PinKdfUnsupported"
        PinEntryCancelled -> "PinEntryCancelled"
        is NoMatchingKey -> "NoMatchingKey"
        IntegrityCheckFailed -> "IntegrityCheckFailed"
        NotIntegrityProtected -> "NotIntegrityProtected"
        is UnsupportedMessage -> "UnsupportedMessage"
        is MalformedMessage -> "MalformedMessage"
    }

    @Test
    fun `exhaustive when over ReadEntryError covers every leaf`() {
        val leaves: List<ReadEntryError> = listOf(
            EntryNotFound("personal/example.com"),
            StoreIoFailure("read", "detail"),
            CardUnavailable(CardUnavailableReason.NO_CARD),
            CardStatusError(0x6982),
            MalformedCardData("detail"),
            WrongPin(2),
            PinBlocked,
            PinTooLong,
            PinKdfUnsupported,
            PinEntryCancelled,
            NoMatchingKey(listOf("0123456789ABCDEF"), null),
            IntegrityCheckFailed,
            NotIntegrityProtected,
            UnsupportedMessage("detail"),
            MalformedMessage("detail"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: CopyError): String = when (error) {
        is ReadEntryError -> describe(error)
        is FieldMissing -> "FieldMissing"
        ClipboardBusy -> "ClipboardBusy"
    }

    @Test
    fun `exhaustive when over CopyError covers every leaf`() {
        val leaves: List<CopyError> = listOf(EntryNotFound("personal/example.com"), FieldMissing("login"), ClipboardBusy)
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    /** Exhaustive, no `else`, over the write-side sets. */
    private fun describe(error: WriteEntryError): String = when (error) {
        is NoGpgId -> "NoGpgId"
        is StoreIoFailure -> "StoreIoFailure"
        is RecipientNotFound -> "RecipientNotFound"
        is RecipientUntrusted -> "RecipientUntrusted"
        is RecipientExpired -> "RecipientExpired"
        is RecipientRevoked -> "RecipientRevoked"
        is GitIoFailure -> "GitIoFailure"
    }

    @Test
    fun `exhaustive when over WriteEntryError covers every leaf`() {
        val leaves: List<WriteEntryError> = listOf(
            NoGpgId("personal/example.com"),
            StoreIoFailure("write", "detail"),
            RecipientNotFound("test@example.invalid"),
            RecipientUntrusted("test@example.invalid", Fingerprint("0123456789ABCDEF0123456789ABCDEF01234567")),
            RecipientExpired("test@example.invalid", "0123456789ABCDEF", Instant.fromEpochSeconds(0)),
            RecipientRevoked("test@example.invalid", "0123456789ABCDEF"),
            GitIoFailure("commit", "detail"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: CreateEntryError): String = when (error) {
        is WriteEntryError -> describe(error)
        is EntryAlreadyExists -> "EntryAlreadyExists"
        is NameTooSimilar -> "NameTooSimilar"
        is InvalidEntryName -> "InvalidEntryName"
    }

    @Test
    fun `exhaustive when over CreateEntryError covers every leaf`() {
        val leaves: List<CreateEntryError> = listOf(
            NoGpgId("personal/example.com"),
            EntryAlreadyExists("personal/example.com"),
            NameTooSimilar("personal/Example.com", "personal/example.com"),
            InvalidEntryName("a//b", "reason"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: EditEntryError): String = when (error) {
        is WriteEntryError -> describe(error)
        is EntryNotFound -> "EntryNotFound"
        is EntryChanged -> "EntryChanged"
    }

    @Test
    fun `exhaustive when over EditEntryError covers every leaf`() {
        val leaves: List<EditEntryError> = listOf(
            NoGpgId("personal/example.com"),
            EntryNotFound("personal/example.com"),
            EntryChanged("personal/example.com"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: EditorError): String = when (error) {
        is CreateEntryError -> describe(error)
        is EditEntryError -> describe(error)
    }

    @Test
    fun `exhaustive when over EditorError covers every leaf`() {
        val leaves: List<EditorError> = listOf(
            NoGpgId("personal/example.com"),
            EntryAlreadyExists("personal/example.com"),
            EntryChanged("personal/example.com"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: ChangeError): String = when (error) {
        is NotChanged -> "NotChanged"
        is GitIoFailure -> "GitIoFailure"
    }

    @Test
    fun `exhaustive when over ChangeError covers every leaf`() {
        val leaves: List<ChangeError> = listOf(NotChanged("detail"), GitIoFailure("save", "detail"))
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: SaveError): String = when (error) {
        is StoreIoFailure -> "StoreIoFailure"
        is GitIoFailure -> "GitIoFailure"
    }

    @Test
    fun `exhaustive when over SaveError covers every leaf`() {
        val leaves: List<SaveError> = listOf(StoreIoFailure("save", "detail"), GitIoFailure("save", "detail"))
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: StoreMoveError): String = when (error) {
        is EntryNotFound -> "EntryNotFound"
        is EntryAlreadyExists -> "EntryAlreadyExists"
        is StoreIoFailure -> "StoreIoFailure"
    }

    @Test
    fun `exhaustive when over StoreMoveError covers every leaf`() {
        val leaves: List<StoreMoveError> = listOf(
            EntryNotFound("personal/example.com"),
            EntryAlreadyExists("personal/example.com"),
            StoreIoFailure("move", "detail"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: DeleteEntryError): String = when (error) {
        is EntryNotFound -> "EntryNotFound"
        is StoreIoFailure -> "StoreIoFailure"
        is GitIoFailure -> "GitIoFailure"
        is EntryChanged -> "EntryChanged"
    }

    @Test
    fun `exhaustive when over DeleteEntryError covers every leaf`() {
        val leaves: List<DeleteEntryError> = listOf(
            EntryNotFound("personal/example.com"),
            StoreIoFailure("delete", "detail"),
            GitIoFailure("commit", "detail"),
            EntryChanged("personal/example.com"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: MoveEntryError): String = when (error) {
        is EntryNotFound -> "EntryNotFound"
        is EntryAlreadyExists -> "EntryAlreadyExists"
        is StoreIoFailure -> "StoreIoFailure"
        is GitIoFailure -> "GitIoFailure"
        is NameTooSimilar -> "NameTooSimilar"
        is OtherRecipients -> "OtherRecipients"
        is InvalidEntryName -> "InvalidEntryName"
    }

    @Test
    fun `exhaustive when over MoveEntryError covers every leaf`() {
        val leaves: List<MoveEntryError> = listOf(
            EntryNotFound("personal/example.com"),
            EntryAlreadyExists("personal/example.com"),
            StoreIoFailure("move", "detail"),
            GitIoFailure("commit", "detail"),
            NameTooSimilar("personal/Example.com", "personal/example.com"),
            OtherRecipients("work"),
            InvalidEntryName("a//b", "reason"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: SshIdentityError): String = when (error) {
        is CardUnavailable -> "CardUnavailable"
        is CardStatusError -> "CardStatusError"
        is MalformedCardData -> "MalformedCardData"
        NoAuthenticationKey -> "NoAuthenticationKey"
        is UnsupportedCardKey -> "UnsupportedCardKey"
    }

    @Test
    fun `exhaustive when over SshIdentityError covers every leaf`() {
        val leaves: List<SshIdentityError> = listOf(
            CardUnavailable(CardUnavailableReason.NO_CARD),
            CardStatusError(0x6982),
            MalformedCardData("detail"),
            NoAuthenticationKey,
            UnsupportedCardKey("detail"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: RemoteError): String = when (error) {
        is RemoteUnreachable -> "RemoteUnreachable"
        is UnknownHostKey -> "UnknownHostKey"
        is HostKeyChanged -> "HostKeyChanged"
        is AuthenticationRejected -> "AuthenticationRejected"
        is AuthenticationTimedOut -> "AuthenticationTimedOut"
        is RemoteRejected -> "RemoteRejected"
        LocalNetworkBlocked -> "LocalNetworkBlocked"
        is GitIoFailure -> "GitIoFailure"
        is CardUnavailable -> "CardUnavailable"
        is CardStatusError -> "CardStatusError"
        is MalformedCardData -> "MalformedCardData"
        is WrongPin -> "WrongPin"
        PinBlocked -> "PinBlocked"
        PinTooLong -> "PinTooLong"
        PinKdfUnsupported -> "PinKdfUnsupported"
        PinEntryCancelled -> "PinEntryCancelled"
        is NoMatchingKey -> "NoMatchingKey"
    }

    @Test
    fun `exhaustive when over RemoteError covers every leaf`() {
        val leaves: List<RemoteError> = listOf(
            RemoteUnreachable("example.com"),
            UnknownHostKey("example.com", 22, "key", "SHA256:fingerprint"),
            HostKeyChanged("example.com", 22, "SHA256:fingerprint"),
            AuthenticationRejected("example.com"),
            AuthenticationTimedOut("example.com"),
            RemoteRejected("detail"),
            LocalNetworkBlocked,
            GitIoFailure("read", "detail"),
            CardUnavailable(CardUnavailableReason.NO_CARD),
            CardStatusError(0x6982),
            MalformedCardData("detail"),
            WrongPin(2),
            PinBlocked,
            PinTooLong,
            PinKdfUnsupported,
            PinEntryCancelled,
            NoMatchingKey(listOf("0123456789ABCDEF"), null),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: CloneError): String = when (error) {
        is RemoteUnreachable -> "RemoteUnreachable"
        is UnknownHostKey -> "UnknownHostKey"
        is HostKeyChanged -> "HostKeyChanged"
        is AuthenticationRejected -> "AuthenticationRejected"
        is AuthenticationTimedOut -> "AuthenticationTimedOut"
        is RemoteRejected -> "RemoteRejected"
        LocalNetworkBlocked -> "LocalNetworkBlocked"
        is GitIoFailure -> "GitIoFailure"
        is CardUnavailable -> "CardUnavailable"
        is CardStatusError -> "CardStatusError"
        is MalformedCardData -> "MalformedCardData"
        is WrongPin -> "WrongPin"
        PinBlocked -> "PinBlocked"
        PinTooLong -> "PinTooLong"
        PinKdfUnsupported -> "PinKdfUnsupported"
        PinEntryCancelled -> "PinEntryCancelled"
        is NoMatchingKey -> "NoMatchingKey"
        CloneTargetNotEmpty -> "CloneTargetNotEmpty"
        RemoteHasNoBranch -> "RemoteHasNoBranch"
        is UnrepresentableNames -> "UnrepresentableNames"
    }

    @Test
    fun `exhaustive when over CloneError covers every leaf`() {
        val leaves: List<CloneError> = listOf(
            RemoteUnreachable("example.com"),
            UnknownHostKey("example.com", 22, "key", "SHA256:fingerprint"),
            HostKeyChanged("example.com", 22, "SHA256:fingerprint"),
            AuthenticationRejected("example.com"),
            AuthenticationTimedOut("example.com"),
            RemoteRejected("detail"),
            LocalNetworkBlocked,
            GitIoFailure("read", "detail"),
            CardUnavailable(CardUnavailableReason.NO_CARD),
            CardStatusError(0x6982),
            MalformedCardData("detail"),
            WrongPin(2),
            PinBlocked,
            PinTooLong,
            PinKdfUnsupported,
            PinEntryCancelled,
            NoMatchingKey(listOf("0123456789ABCDEF"), null),
            CloneTargetNotEmpty,
            RemoteHasNoBranch,
            UnrepresentableNames(listOf("personal/Example.com.gpg", "personal/example.com.gpg")),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: OpenError): String = when (error) {
        is NotAClone -> "NotAClone"
        is UnsupportedRemote -> "UnsupportedRemote"
        is GitIoFailure -> "GitIoFailure"
    }

    @Test
    fun `exhaustive when over OpenError covers every leaf`() {
        val leaves: List<OpenError> = listOf(
            NotAClone("detail"),
            UnsupportedRemote("reason"),
            GitIoFailure("open", "detail"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: IntegrateError): String = when (error) {
        is GitIoFailure -> "GitIoFailure"
        is UnrepresentableNames -> "UnrepresentableNames"
        is FilesChangedOutside -> "FilesChangedOutside"
    }

    @Test
    fun `exhaustive when over IntegrateError covers every leaf`() {
        val leaves: List<IntegrateError> = listOf(
            GitIoFailure("integrate", "detail"),
            UnrepresentableNames(listOf("personal/Example.com.gpg", "personal/example.com.gpg")),
            FilesChangedOutside("/store", listOf("personal/example.com.gpg")),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: SyncError): String = when (error) {
        is RemoteUnreachable -> "RemoteUnreachable"
        is UnknownHostKey -> "UnknownHostKey"
        is HostKeyChanged -> "HostKeyChanged"
        is AuthenticationRejected -> "AuthenticationRejected"
        is AuthenticationTimedOut -> "AuthenticationTimedOut"
        is RemoteRejected -> "RemoteRejected"
        LocalNetworkBlocked -> "LocalNetworkBlocked"
        is GitIoFailure -> "GitIoFailure"
        is CardUnavailable -> "CardUnavailable"
        is CardStatusError -> "CardStatusError"
        is MalformedCardData -> "MalformedCardData"
        is WrongPin -> "WrongPin"
        PinBlocked -> "PinBlocked"
        PinTooLong -> "PinTooLong"
        PinKdfUnsupported -> "PinKdfUnsupported"
        PinEntryCancelled -> "PinEntryCancelled"
        is NoMatchingKey -> "NoMatchingKey"
        is UnrepresentableNames -> "UnrepresentableNames"
        is FilesChangedOutside -> "FilesChangedOutside"
        RemoteHistoryRewritten -> "RemoteHistoryRewritten"
    }

    @Test
    fun `exhaustive when over SyncError covers every leaf`() {
        val leaves: List<SyncError> = listOf(
            RemoteUnreachable("example.com"),
            UnknownHostKey("example.com", 22, "key", "SHA256:fingerprint"),
            HostKeyChanged("example.com", 22, "SHA256:fingerprint"),
            AuthenticationRejected("example.com"),
            AuthenticationTimedOut("example.com"),
            RemoteRejected("detail"),
            LocalNetworkBlocked,
            GitIoFailure("read", "detail"),
            CardUnavailable(CardUnavailableReason.NO_CARD),
            CardStatusError(0x6982),
            MalformedCardData("detail"),
            WrongPin(2),
            PinBlocked,
            PinTooLong,
            PinKdfUnsupported,
            PinEntryCancelled,
            NoMatchingKey(listOf("0123456789ABCDEF"), null),
            UnrepresentableNames(listOf("personal/Example.com.gpg", "personal/example.com.gpg")),
            RemoteHistoryRewritten,
            FilesChangedOutside("/store", listOf("personal/example.com.gpg")),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: UseCardError): String = when (error) {
        is RemoteUnreachable -> "RemoteUnreachable"
        is UnknownHostKey -> "UnknownHostKey"
        is HostKeyChanged -> "HostKeyChanged"
        is AuthenticationRejected -> "AuthenticationRejected"
        is AuthenticationTimedOut -> "AuthenticationTimedOut"
        is RemoteRejected -> "RemoteRejected"
        LocalNetworkBlocked -> "LocalNetworkBlocked"
        is GitIoFailure -> "GitIoFailure"
        is CardUnavailable -> "CardUnavailable"
        is CardStatusError -> "CardStatusError"
        is MalformedCardData -> "MalformedCardData"
        is WrongPin -> "WrongPin"
        PinBlocked -> "PinBlocked"
        PinTooLong -> "PinTooLong"
        PinKdfUnsupported -> "PinKdfUnsupported"
        PinEntryCancelled -> "PinEntryCancelled"
        is NoMatchingKey -> "NoMatchingKey"
        is UnrepresentableNames -> "UnrepresentableNames"
        is FilesChangedOutside -> "FilesChangedOutside"
        RemoteHistoryRewritten -> "RemoteHistoryRewritten"
        NoAuthenticationKey -> "NoAuthenticationKey"
        is UnsupportedCardKey -> "UnsupportedCardKey"
        is AppFileUnusable -> "AppFileUnusable"
    }

    @Test
    fun `exhaustive when over UseCardError covers every leaf`() {
        val leaves: List<UseCardError> = listOf(
            RemoteUnreachable("example.com"),
            UnknownHostKey("example.com", 22, "key", "SHA256:fingerprint"),
            HostKeyChanged("example.com", 22, "SHA256:fingerprint"),
            AuthenticationRejected("example.com"),
            AuthenticationTimedOut("example.com"),
            RemoteRejected("detail"),
            LocalNetworkBlocked,
            GitIoFailure("read", "detail"),
            CardUnavailable(CardUnavailableReason.NO_CARD),
            CardStatusError(0x6982),
            MalformedCardData("detail"),
            WrongPin(2),
            PinBlocked,
            PinTooLong,
            PinKdfUnsupported,
            PinEntryCancelled,
            NoMatchingKey(listOf("0123456789ABCDEF"), null),
            UnrepresentableNames(listOf("personal/Example.com.gpg", "personal/example.com.gpg")),
            RemoteHistoryRewritten,
            FilesChangedOutside("/store", listOf("personal/example.com.gpg")),
            NoAuthenticationKey,
            UnsupportedCardKey("detail"),
            AppFileUnusable("settings.json", "detail"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: SetupError): String = when (error) {
        is RemoteUnreachable -> "RemoteUnreachable"
        is UnknownHostKey -> "UnknownHostKey"
        is HostKeyChanged -> "HostKeyChanged"
        is AuthenticationRejected -> "AuthenticationRejected"
        is AuthenticationTimedOut -> "AuthenticationTimedOut"
        is RemoteRejected -> "RemoteRejected"
        LocalNetworkBlocked -> "LocalNetworkBlocked"
        is GitIoFailure -> "GitIoFailure"
        is CardUnavailable -> "CardUnavailable"
        is CardStatusError -> "CardStatusError"
        is MalformedCardData -> "MalformedCardData"
        is WrongPin -> "WrongPin"
        PinBlocked -> "PinBlocked"
        PinTooLong -> "PinTooLong"
        PinKdfUnsupported -> "PinKdfUnsupported"
        PinEntryCancelled -> "PinEntryCancelled"
        is NoMatchingKey -> "NoMatchingKey"
        CloneTargetNotEmpty -> "CloneTargetNotEmpty"
        RemoteHasNoBranch -> "RemoteHasNoBranch"
        is UnrepresentableNames -> "UnrepresentableNames"
        NoAuthenticationKey -> "NoAuthenticationKey"
        is UnsupportedCardKey -> "UnsupportedCardKey"
        is UnsupportedRemote -> "UnsupportedRemote"
        is AppFileUnusable -> "AppFileUnusable"
        is StoreIoFailure -> "StoreIoFailure"
        is NoGpgId -> "NoGpgId"
        is RecipientNotFound -> "RecipientNotFound"
    }

    @Test
    fun `exhaustive when over SetupError covers every leaf`() {
        val leaves: List<SetupError> = listOf(
            RemoteUnreachable("example.com"),
            UnknownHostKey("example.com", 22, "key", "SHA256:fingerprint"),
            HostKeyChanged("example.com", 22, "SHA256:fingerprint"),
            AuthenticationRejected("example.com"),
            AuthenticationTimedOut("example.com"),
            RemoteRejected("detail"),
            LocalNetworkBlocked,
            GitIoFailure("read", "detail"),
            CardUnavailable(CardUnavailableReason.NO_CARD),
            CardStatusError(0x6982),
            MalformedCardData("detail"),
            WrongPin(2),
            PinBlocked,
            PinTooLong,
            PinKdfUnsupported,
            PinEntryCancelled,
            NoMatchingKey(listOf("0123456789ABCDEF"), null),
            CloneTargetNotEmpty,
            RemoteHasNoBranch,
            UnrepresentableNames(listOf("personal/Example.com.gpg", "personal/example.com.gpg")),
            NoAuthenticationKey,
            UnsupportedCardKey("detail"),
            UnsupportedRemote("reason"),
            AppFileUnusable("settings.json", "detail"),
            StoreIoFailure("list", "detail"),
            NoGpgId(""),
            RecipientNotFound("test@example.invalid"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: StartError): String = when (error) {
        is AppFileUnusable -> "AppFileUnusable"
        is StoreIoFailure -> "StoreIoFailure"
    }

    @Test
    fun `exhaustive when over StartError covers every leaf`() {
        val leaves: List<StartError> = listOf(
            AppFileUnusable("settings.json", "detail"),
            StoreIoFailure("list", "detail"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: ImportKeyError): String = when (error) {
        is AppFileUnusable -> "AppFileUnusable"
        is RecipientNotFound -> "RecipientNotFound"
    }

    @Test
    fun `exhaustive when over ImportKeyError covers every leaf`() {
        val leaves: List<ImportKeyError> = listOf(
            AppFileUnusable("key.asc", "detail"),
            RecipientNotFound("test@example.invalid"),
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }

    private fun describe(error: TrustKeyError): String = when (error) {
        is AppFileUnusable -> "AppFileUnusable"
        is StoreIoFailure -> "StoreIoFailure"
        KeyChanged -> "KeyChanged"
    }

    @Test
    fun `exhaustive when over TrustKeyError covers every leaf`() {
        val leaves: List<TrustKeyError> = listOf(
            AppFileUnusable("settings.json", "detail"),
            StoreIoFailure("list", "detail"),
            KeyChanged,
        )
        assertEquals(leaves.map { it::class.simpleName }, leaves.map(::describe))
    }
}
