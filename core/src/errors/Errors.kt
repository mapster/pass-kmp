package no.rosbach.pass.core.errors

import no.rosbach.pass.core.crypto.Fingerprint
import kotlin.time.Instant

// Error sets. Member-less sealed interfaces; a set extending another set models alias composition.
// Key IDs in error values are uppercase hex without spaces or `0x`.

/** Future: typealias StoreAccessError = EntryNotFound | StoreIoFailure */
sealed interface StoreAccessError : ReadEntryError, EditEntryError, DeleteEntryError

/** Future: typealias StoreMoveError = EntryNotFound | EntryAlreadyExists | StoreIoFailure */
sealed interface StoreMoveError : MoveEntryError

/** Future: typealias RecipientsError = NoGpgId | StoreIoFailure */
sealed interface RecipientsError : WriteEntryError

/** Future: typealias CardIoError = CardUnavailable | CardStatusError | MalformedCardData */
sealed interface CardIoError : AwaitCardError, SshIdentityError

/**
 * For a card that the user is asked to bring, which they may not want to.
 *
 * Future: typealias AwaitCardError = CardIoError | PinEntryCancelled
 */
sealed interface AwaitCardError : CardFailure, ChooseCardError

/**
 * Future: typealias CardFailure =
 *     CardIoError | WrongPin | PinBlocked | PinTooLong | PinKdfUnsupported | PinEntryCancelled | NoMatchingKey
 */
sealed interface CardFailure : DecryptError, RemoteError

/**
 * Future: typealias DecryptError =
 *     CardFailure | IntegrityCheckFailed | NotIntegrityProtected | UnsupportedMessage | MalformedMessage
 */
sealed interface DecryptError : ReadEntryError

/** Future: typealias EncryptError = RecipientNotFound | RecipientUntrusted | RecipientExpired | RecipientRevoked */
sealed interface EncryptError : WriteEntryError

/** Future: typealias ReadEntryError = StoreAccessError | DecryptError */
sealed interface ReadEntryError : CopyError

/** Future: typealias CopyError = ReadEntryError | FieldMissing | ClipboardBusy */
sealed interface CopyError

/** Future: typealias WriteEntryError = RecipientsError | EncryptError | SaveError */
sealed interface WriteEntryError : CreateEntryError, EditEntryError

/** Future: typealias CreateEntryError = WriteEntryError | EntryAlreadyExists | NameTooSimilar | InvalidEntryName */
sealed interface CreateEntryError : EditorError

/** Future: typealias EditEntryError = WriteEntryError | StoreAccessError | EntryChanged */
sealed interface EditEntryError : EditorError

/** Future: typealias EditorError = CreateEntryError | EditEntryError */
sealed interface EditorError

/** Future: typealias DeleteEntryError = StoreAccessError | SaveError | EntryChanged */
sealed interface DeleteEntryError

/**
 * Future: typealias MoveEntryError =
 *     StoreMoveError | SaveError | NameTooSimilar | OtherRecipients | InvalidEntryName
 */
sealed interface MoveEntryError

/** Future: typealias ChangeError = NotChanged | GitIoFailure. With [GitIoFailure], the change **was recorded**. */
sealed interface ChangeError

/** Future: typealias SaveError = StoreIoFailure | GitIoFailure */
sealed interface SaveError : WriteEntryError, DeleteEntryError, MoveEntryError

/** Future: typealias SshIdentityError = CardIoError | NoAuthenticationKey | UnsupportedCardKey */
sealed interface SshIdentityError : ChooseCardError

/** Future: typealias ChooseCardError = SshIdentityError | PinEntryCancelled */
sealed interface ChooseCardError : UseCardError, SetupError

/**
 * Future: typealias RemoteError =
 *     RemoteUnreachable | UnknownHostKey | HostKeyChanged | AuthenticationRejected | AuthenticationTimedOut |
 *     RemoteRejected | LocalNetworkBlocked | GitIoFailure | CardFailure
 */
sealed interface RemoteError : CloneError, SyncError

/**
 * Future: typealias CloneError =
 *     RemoteError | GitIoFailure | CloneTargetNotEmpty | RemoteHasNoBranch | UnrepresentableNames
 */
sealed interface CloneError : SetupError

/** Future: typealias OpenError = NotAClone | UnsupportedRemote | GitIoFailure */
sealed interface OpenError

/** Future: typealias IntegrateError = GitIoFailure | UnrepresentableNames | FilesChangedOutside */
sealed interface IntegrateError : SyncError

/** Future: typealias SyncError = RemoteError | IntegrateError | RemoteHistoryRewritten */
sealed interface SyncError : UseCardError

/** Future: typealias UseCardError = SyncError | ChooseCardError | AppFileUnusable */
sealed interface UseCardError

/**
 * Future: typealias SetupError =
 *     CloneError | ChooseCardError | UnsupportedRemote | AppFileUnusable | StoreIoFailure | NoGpgId |
 *     RecipientNotFound
 */
sealed interface SetupError

/** Future: typealias StartError = AppFileUnusable | StoreIoFailure */
sealed interface StartError

/** Future: typealias ImportKeyError = AppFileUnusable | RecipientNotFound */
sealed interface ImportKeyError

/** Future: typealias TrustKeyError = AppFileUnusable | StoreIoFailure | KeyChanged */
sealed interface TrustKeyError

// Store leaves.

/** An entry name failed validation. The store never returns it, but what the user types can give it. */
data class InvalidEntryName(val raw: String, val reason: String) : CreateEntryError, MoveEntryError

data class EntryNotFound(val name: String) : StoreAccessError, StoreMoveError

data class EntryAlreadyExists(val name: String) : StoreMoveError, CreateEntryError

/**
 * The entry isn't the version that the user saw: another device, or something else, has changed it since. Nothing was
 * changed.
 */
data class EntryChanged(val name: String) : EditEntryError, DeleteEntryError

/**
 * [existing] differs from [name] only in case or in how letters are stored, which some systems take for the same. Each
 * is an entry or a folder, and [name] is the one that would be new. Nothing was changed.
 */
data class NameTooSimilar(val name: String, val existing: String) : CreateEntryError, MoveEntryError

/**
 * Entries in [folder] are encrypted to others than this entry is. [folder] is empty for the top of the store. Nothing
 * was changed.
 */
data class OtherRecipients(val folder: String) : MoveEntryError

/** No `.gpg-id` applies to the entry [name]. When [name] is empty, the store has no recipients anywhere. */
data class NoGpgId(val name: String) : RecipientsError, SetupError

/** A filesystem operation failed; translated from java.nio `IOException` at the boundary. */
data class StoreIoFailure(val operation: String, val detail: String) :
    StoreAccessError, StoreMoveError, RecipientsError, SaveError, SetupError, StartError,
    TrustKeyError

/** A change to the store's files was refused. Nothing was changed. [detail] says why. */
data class NotChanged(val detail: String) : ChangeError

// App leaves.

/**
 * A file of the app's own can't be read, understood or written, or one that the user gave it can't be used. [detail]
 * never quotes its content.
 */
data class AppFileUnusable(val file: String, val detail: String) :
    UseCardError, SetupError, StartError, ImportKeyError, TrustKeyError

/** The key isn't the one that the user was asked about any more, or not for the same recipients. It isn't trusted. */
data object KeyChanged : TrustKeyError

// Copy leaves.

/** The entry has no such line, or nothing on it. [field] is `login` or `url`. */
data class FieldMissing(val field: String) : CopyError

/** Another program is using the clipboard at this moment. Nothing was copied. */
data object ClipboardBusy : CopyError

// Card leaves.

data class CardUnavailable(val reason: CardUnavailableReason) : CardIoError

/** The card answered with a non-success status word (`SW1SW2`). */
data class CardStatusError(val statusWord: Int) : CardIoError

data class MalformedCardData(val detail: String) : CardIoError

data class WrongPin(val retriesLeft: Int) : CardFailure

data object PinBlocked : CardFailure

/** The PIN is longer than the 255 UTF-8 bytes a card command can hold. It was not sent to the card. */
data object PinTooLong : CardFailure

/** The card expects PINs hashed with a KDF (`kdf-setup` in gpg), which isn't supported. No PIN was sent to it. */
data object PinKdfUnsupported : CardFailure

/** The user didn't give the PIN, or stopped the wait for a card that they were to bring. */
data object PinEntryCancelled : AwaitCardError

/**
 * The card's key [cardKeyId] is not one of [messageKeyIds], the keys that would do. When decrypting, these are the
 * message's recipients and the card's decryption key. When authenticating, they are the accepted SSH keys and the
 * card's authentication key. [cardKeyId] is null when the card has no such key.
 */
data class NoMatchingKey(val messageKeyIds: List<String>, val cardKeyId: String?) : CardFailure

// Decrypt leaves.

data object IntegrityCheckFailed : DecryptError

data object NotIntegrityProtected : DecryptError

data class UnsupportedMessage(val detail: String) : DecryptError

data class MalformedMessage(val detail: String) : DecryptError

// Encrypt leaves.

data class RecipientNotFound(val spec: String) : EncryptError, SetupError, ImportKeyError

data class RecipientUntrusted(val spec: String, val primaryFingerprint: Fingerprint) : EncryptError

data class RecipientExpired(val spec: String, val keyId: String, val expiredAt: Instant) : EncryptError

data class RecipientRevoked(val spec: String, val keyId: String) : EncryptError

// SSH and remote leaves.

/** The card has no authentication key, which is the one used for SSH. */
data object NoAuthenticationKey : SshIdentityError

/** The card has an authentication key of a kind that isn't supported. Only RSA is. */
data class UnsupportedCardKey(val detail: String) : SshIdentityError

/** A remote URL that can't be used. [reason] never quotes the URL, since that may hold a password. */
data class UnsupportedRemote(val reason: String) : OpenError, SetupError

/** A local file that git needs, such as the known hosts or the repository, could not be read or written. */
data class GitIoFailure(val operation: String, val detail: String) :
    RemoteError, OpenError, IntegrateError, SaveError, ChangeError

/** No SSH connection to [host] could be made, or it was lost or went silent. */
data class RemoteUnreachable(val host: String) : RemoteError

/** The host is on the local network, which the user doesn't let the app reach. Nothing was tried. */
data object LocalNetworkBlocked : RemoteError

/**
 * [host] presented a key that hasn't been seen before. Nothing was signed. The user compares the [fingerprint], and
 * trusting this value makes the next attempt succeed. [key] is the SSH public key in base64.
 */
data class UnknownHostKey(val host: String, val port: Int, val key: String, val fingerprint: String) : RemoteError

/**
 * [host] presented another key than the trusted one, so someone may be intercepting the connection. Nothing was signed.
 * [fingerprint] is that of the presented key. The app offers no way around this.
 */
data class HostKeyChanged(val host: String, val port: Int, val fingerprint: String) : RemoteError

/** [host] doesn't accept any of the SSH keys. */
data class AuthenticationRejected(val host: String) : RemoteError

/** Time ran out for logging in to [host] while the user was asked for the PIN or a touch. */
data class AuthenticationTimedOut(val host: String) : RemoteError

/** The server refused the request. [detail] may quote the server, without control characters and cut to length. */
data class RemoteRejected(val detail: String) : RemoteError

// Clone leaves.

/** There is already something where the clone should be. It was not touched. */
data object CloneTargetNotEmpty : CloneError

/** The remote is empty, or its default branch doesn't exist, so there is nothing to check out. */
data object RemoteHasNoBranch : CloneError

/**
 * The remote's store has [paths] that can't exist side by side, or at all, on this system. A path may be that of a
 * directory. Nothing was changed.
 */
data class UnrepresentableNames(val paths: List<String>) : CloneError, IntegrateError

/** The directory doesn't hold a clone made by the app. [detail] says what is missing. */
data class NotAClone(val detail: String) : OpenError

// Sync leaves.

/**
 * The remote no longer has commits that it had before: its branch was replaced, or set back. Nothing was taken over from
 * it, and nothing was pushed. Every sync ends like this until the remote has them again, or the user makes a new clone.
 * A branch that was deleted is [RemoteRejected] instead.
 */
data object RemoteHistoryRewritten : SyncError

/**
 * Something other than the app has changed, added or deleted the files [paths] in the clone in [directory], and syncs
 * don't take that for a change to share. Nothing was changed, neither there nor on the remote.
 */
data class FilesChangedOutside(val directory: String, val paths: List<String>) : IntegrateError

/** Why the card can't be reached, with user-facing copy. Not an error leaf; carried by [CardUnavailable]. */
enum class CardUnavailableReason(val userMessage: String) {
    NO_SERVICE("No smart-card service is running (on Linux: start pcscd)."),
    NO_READER("No smart-card reader found. Insert your YubiKey."),
    NO_CARD("Insert or tap your YubiKey."),
    HELD_BY_OTHER_PROCESS("gpg is holding your YubiKey. Run \"gpgconf --kill scdaemon\" and try again."),
    NOT_OPENPGP("The connected card has no OpenPGP application."),
    REMOVED("The YubiKey was removed during the operation. Try again."),

    /** A key that is still in the USB port of a phone, but has failed a few times in a row. */
    NOT_ANSWERING("The YubiKey doesn't answer. Pull it out and plug it in again."),

    /** A key that is still in the USB port of a phone, but has failed. The app tries it again by itself. */
    TRYING_AGAIN("The YubiKey didn't answer. Trying again."),

    /** A phone whose NFC can't carry commands of more than 255 bytes, as those for decrypting are. */
    SHORT_COMMANDS_ONLY("This phone's NFC can't do this. Plug the YubiKey in."),
}
