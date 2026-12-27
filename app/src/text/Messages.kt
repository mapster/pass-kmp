package no.rosbach.pass.app.text

import no.rosbach.pass.app.browse.ChangeState
import no.rosbach.pass.app.conflict.Conflict
import no.rosbach.pass.app.conflict.ConflictText
import no.rosbach.pass.app.conflict.FailedVersion
import no.rosbach.pass.app.edit.EditorPhase
import no.rosbach.pass.app.edit.EditorState
import no.rosbach.pass.app.store.ImportedKey
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.store.TrustedKey
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.ExpiredRecipient
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.AuthenticationTimedOut
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.CloneError
import no.rosbach.pass.core.errors.CloneTargetNotEmpty
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.CreateEntryError
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.DeleteEntryError
import no.rosbach.pass.core.errors.EditEntryError
import no.rosbach.pass.core.errors.EditorError
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.EntryAlreadyExists
import no.rosbach.pass.core.errors.EntryChanged
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.HostKeyChanged
import no.rosbach.pass.core.errors.ImportKeyError
import no.rosbach.pass.core.errors.IntegrityCheckFailed
import no.rosbach.pass.core.errors.InvalidEntryName
import no.rosbach.pass.core.errors.KeyChanged
import no.rosbach.pass.core.errors.LocalNetworkBlocked
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.MoveEntryError
import no.rosbach.pass.core.errors.NameTooSimilar
import no.rosbach.pass.core.errors.NoAuthenticationKey
import no.rosbach.pass.core.errors.NoGpgId
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.NotIntegrityProtected
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.OtherRecipients
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinKdfUnsupported
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.RecipientRevoked
import no.rosbach.pass.core.errors.RecipientUntrusted
import no.rosbach.pass.core.errors.RemoteError
import no.rosbach.pass.core.errors.RemoteHasNoBranch
import no.rosbach.pass.core.errors.RemoteHistoryRewritten
import no.rosbach.pass.core.errors.RemoteRejected
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.SetupError
import no.rosbach.pass.core.errors.SshIdentityError
import no.rosbach.pass.core.errors.StartError
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.TrustKeyError
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.errors.UnsupportedCardKey
import no.rosbach.pass.core.errors.UnsupportedMessage
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.errors.UseCardError
import no.rosbach.pass.core.errors.WriteEntryError
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.portabilityProblem
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.crypto.keys.SubkeyUsage
import no.rosbach.pass.git.SetAside
import java.nio.file.Path
import java.time.ZoneId
import kotlin.time.Instant
import kotlin.time.toJavaInstant

// What to tell the user about each error: what is wrong, and what to do about it if there is something to do.
//
// Each `message()` is for one set, and leaves what it shares with other sets to theirs, so that every leaf has its
// words in one place. GitIoFailure has two, as it means something else for a change: that this was made. So do those of
// ImportKeyError, which are about a file that the user chose. The function for the narrowest type is the one that is
// called, also after a smart cast.
// Everything from outside the app goes through forDisplay().

/** For a failed copy of an entry. */
fun CopyError.message(): String = when (this) {
    is DecryptError -> message()
    is StoreIoFailure -> message()
    is EntryNotFound -> message()
    is FieldMissing -> "This entry has no ${field.forDisplay()}."
    ClipboardBusy -> "Another program is using the clipboard. Try again."
}

/** For an entry that couldn't be made. */
fun CreateEntryError.message(): String = when (this) {
    is WriteEntryError -> message()
    is EntryAlreadyExists -> message()
    is NameTooSimilar -> message()
    is InvalidEntryName -> message()
}

/** For an entry that couldn't be changed. */
fun EditEntryError.message(): String = when (this) {
    is WriteEntryError -> message()
    is EntryNotFound -> message()
    is EntryChanged -> message()
}

/** For a draft that couldn't be saved. */
fun EditorError.message(): String = when (this) {
    is CreateEntryError -> message()
    is EditEntryError -> message()
}

/** For an entry that couldn't be deleted. */
fun DeleteEntryError.message(): String = when (this) {
    is EntryNotFound -> message()
    is EntryChanged -> message()
    is StoreIoFailure -> message()
    is GitIoFailure -> recordedMessage()
}

/** For an entry that couldn't be renamed. */
fun MoveEntryError.message(): String = when (this) {
    is EntryNotFound -> message()
    is EntryAlreadyExists -> message()
    is NameTooSimilar -> message()
    is InvalidEntryName -> message()
    is OtherRecipients -> {
        val where = if (folder.isEmpty()) "at the top of the store" else "in ${folder.forDisplay()}"
        "The entries $where are for other recipients than this one, so it can't be moved there. Make a new entry " +
            "there instead."
    }
    is StoreIoFailure -> message()
    is GitIoFailure -> recordedMessage()
}

/** For a rename or deletion that failed, when the question that it was about isn't shown. Null when it didn't fail. */
fun ChangeState.failure(): String? = when (this) {
    is ChangeState.Renaming -> error?.let { "${name.path.forDisplay()} wasn't renamed. ${it.message()}" }
    is ChangeState.Deleting -> error?.let { "${name.path.forDisplay()} wasn't deleted. ${it.message()}" }
}

/** For the entry [name], which was to be repaired. */
fun EditEntryError.notRepaired(name: EntryName): String =
    "${name.path.forDisplay()} wasn't repaired. ${message()}"

/** For what both a new entry and a changed one can fail with. */
fun WriteEntryError.message(): String = when (this) {
    is EncryptError -> message()
    is NoGpgId -> message()
    is StoreIoFailure -> message()
    is GitIoFailure -> recordedMessage()
}

/** A key that is there says the same as the warning about it. */
fun EncryptError.message(): String = when (this) {
    is RecipientNotFound -> message()
    is RecipientUntrusted -> KeyWarning.Untrusted(spec, primaryFingerprint).message()
    is RecipientExpired -> KeyWarning.Expired(spec, SubkeyUsage.ENCRYPTION, expiredAt).message()
    is RecipientRevoked -> KeyWarning.Revoked(spec, SubkeyUsage.ENCRYPTION).message()
}

fun DecryptError.message(): String = when (this) {
    is CardFailure -> message()
    IntegrityCheckFailed ->
        "This entry was damaged or changed after it was encrypted. Get an earlier version of it from the git history."
    NotIntegrityProtected ->
        "This entry isn't protected against tampering, so it wasn't opened. Check and repair it with Store health in " +
            "the settings."
    is UnsupportedMessage -> "This entry is encrypted in a way that the app doesn't support. ${detail.sentence()}"
    is MalformedMessage -> "This entry isn't a readable encrypted file. ${detail.sentence()}"
}

fun CardFailure.message(): String = when (this) {
    is CardIoError -> message()
    is WrongPin -> when (retriesLeft) {
        0 -> PinBlocked.message()
        1 -> "Wrong PIN. 1 attempt left before the PIN is blocked."
        else -> "Wrong PIN. $retriesLeft attempts left."
    }
    PinBlocked ->
        "The PIN is blocked. Unblock it with the reset code or admin PIN, for example with \"gpg --card-edit\"."
    PinTooLong -> "This PIN is too long for a YubiKey. Check it and try again."
    PinKdfUnsupported ->
        "This YubiKey wants hashed PINs, which the app doesn't support. Turn that off with \"kdf-setup off\" in " +
            "\"gpg --card-edit\"."
    PinEntryCancelled -> "No PIN was entered."
    is NoMatchingKey -> {
        val has = cardKeyId?.let { "This YubiKey has the key ${it.forDisplay()}" } ?: "This YubiKey has no key for this"
        "$has. Use one with ${messageKeyIds.shortList(" or ")}."
    }
}

fun CardIoError.message(): String = when (this) {
    is CardUnavailable -> reason.userMessage
    is CardStatusError ->
        "The YubiKey refused the request (status ${"%04X".format(statusWord)}). Connect it again, or use another."
    is MalformedCardData -> "The YubiKey gave an answer that can't be understood. Connect it again, or use another."
}

/** For a phone that waits for the card. [lastProblem] is why the last try didn't do, or null when there was none. */
fun tapMessage(lastProblem: CardIoError?): String = when ((lastProblem as? CardUnavailable)?.reason) {
    CardUnavailableReason.REMOVED -> "The YubiKey was gone too soon. Hold it a little longer."
    CardUnavailableReason.NOT_OPENPGP -> "That isn't a YubiKey with your keys. Try the right one."
    CardUnavailableReason.NOT_ANSWERING, CardUnavailableReason.TRYING_AGAIN -> lastProblem.reason.userMessage
    // The others end the request, and are told as its error.
    null, CardUnavailableReason.NO_CARD, CardUnavailableReason.NO_READER, CardUnavailableReason.NO_SERVICE,
    CardUnavailableReason.HELD_BY_OTHER_PROCESS, CardUnavailableReason.SHORT_COMMANDS_ONLY,
    -> "Hold your YubiKey to the back of the phone, or plug it in."
}

/** For a phone that waits for the card, when the user has turned NFC off. */
const val NFC_OFF: String = "NFC is off. Turn it on, or plug the YubiKey in."

/** For a phone, while the card works. */
const val READING_CARD: String = "Reading the YubiKey. Keep it there."

fun SshIdentityError.message(): String = when (this) {
    is CardIoError -> message()
    NoAuthenticationKey ->
        "This YubiKey has no authentication key, which is needed for SSH. Add one with gpg."
    is UnsupportedCardKey ->
        "The authentication key on this YubiKey can't be used. Only RSA keys are supported. ${detail.sentence()}"
}

fun RemoteError.message(): String = when (this) {
    is CardFailure -> message()
    is GitIoFailure -> message()
    is RemoteUnreachable -> "Can't reach ${host.forDisplay()}. Check the network and try again."
    is UnknownHostKey ->
        "${address(host, port)} isn't known yet. Check that its key has the fingerprint ${fingerprint.forDisplay()}."
    is HostKeyChanged ->
        "Someone may be intercepting the connection. ${address(host, port)} has another key than before, with the " +
            "fingerprint ${fingerprint.forDisplay()}. The connection was stopped. Ask whoever runs the host " +
            "if they changed it."
    is AuthenticationRejected ->
        "${host.forDisplay()} doesn't accept the SSH key on this YubiKey. Add the key there and try again."
    is AuthenticationTimedOut ->
        "${host.forDisplay()} stopped waiting for the login. Try again, and be quicker with the PIN or the touch."
    // Not a sentence of its own, since what a server says can start with a URL or the name of a hook.
    is RemoteRejected ->
        if (detail.isBlank()) "The server refused the request."
        else "The server refused the request: ${detail.forDisplay().withFullStop()}"
    LocalNetworkBlocked ->
        "Android doesn't let this app reach your local network. Allow \"Nearby devices\" in the settings."
}

fun CloneError.message(): String = when (this) {
    is RemoteError -> message()
    is UnrepresentableNames -> message()
    CloneTargetNotEmpty -> "There are already files where the store should be. Move them away and try again."
    RemoteHasNoBranch -> "The repository is empty, or has no default branch. Push a store to it and try again."
}

fun SyncError.message(): String = when (this) {
    is RemoteError -> message()
    is UnrepresentableNames -> message()
    is FilesChangedOutside ->
        "Files in the app's copy of the store were changed outside the app, so nothing was synced: " +
            "${paths.shortList(", ")}. Put the files back, or undo the changes in ${directory.forDisplay()}, and sync " +
            "again."
    RemoteHistoryRewritten ->
        "The server's history was replaced, so nothing was synced. Put the old history back, or make a new clone."
}

/** For a failed change to another card. */
fun UseCardError.message(): String = when (this) {
    is SyncError -> message()
    is SshIdentityError -> message()
    is AppFileUnusable -> message()
}

/** For a failed step of the setup. */
fun SetupError.message(): String = when (this) {
    is CloneError -> message()
    is SshIdentityError -> message()
    is UnsupportedRemote -> message()
    is AppFileUnusable -> message()
    is StoreIoFailure -> message()
    is NoGpgId -> message()
    is RecipientNotFound -> message()
}

/** For an app that can't start. */
fun StartError.message(): String = when (this) {
    is AppFileUnusable -> message()
    is StoreIoFailure -> message()
}

/** For a store that can be read, but not synced. */
fun OpenError.message(): String = when (this) {
    is NotAClone -> "The store can't be synced. ${detail.sentence()}"
    is UnsupportedRemote -> message()
    is GitIoFailure -> message()
}

/** For a key that couldn't be imported. */
fun ImportKeyError.message(): String = when (this) {
    is AppFileUnusable -> "No key was imported. ${file.forDisplay()} can't be used. ${detail.sentence()}"
    is RecipientNotFound ->
        "No key was imported. The file has no key that can be used for ${spec.forDisplay()}. Choose another file."
}

/** What to know about a key that was imported for [recipient], or null when there is nothing. */
fun ImportedKey.note(recipient: String): String? = when {
    unread != null ->
        "The key was imported, but the store can't be read now. ${unread.message()} Once it can be, the " +
            "app asks you to trust the key, unless you have done that already."
    isUsed -> null
    !hasOther ->
        "Your file's key was imported, but the app still finds no key for ${recipient.forDisplay()}. Import it again."
    else ->
        "Your file's key was imported, but it isn't used: there is another key for ${recipient.forDisplay()}, which " +
            "goes first."
}

/** What to know about a key that is trusted now, or null when there is nothing. */
fun TrustedKey.note(): String? = unread?.let {
    "The key is trusted now, but the store can't be read. ${it.message()} New passwords are encrypted to the key " +
        "once the store can be read again."
}

/** For a key that isn't trusted, although the user wanted that. */
fun TrustKeyError.message(): String = when (this) {
    is AppFileUnusable -> message()
    is StoreIoFailure -> message()
    KeyChanged -> "The key has changed since you were asked, so it wasn't trusted. Cancel, and look at it again."
}

// Leaves of several sets.

fun EntryNotFound.message(): String = "${name.forDisplay()} is no longer in the store."

fun EntryAlreadyExists.message(): String = "There is an entry ${name.forDisplay()} already. Choose another name."

fun EntryChanged.message(): String =
    "${name.forDisplay()} was changed on another device, or by another program, since you opened it. Nothing " +
        "was changed."

fun NameTooSimilar.message(): String =
    "${name.forDisplay()} is too much like ${existing.forDisplay()}, which is in the store already: some computers " +
        "can't tell them apart. Choose another name."

fun InvalidEntryName.message(): String = "This name can't be used: ${reason.forDisplay().withFullStop()}"

fun NoGpgId.message(): String =
    if (name.isEmpty()) "There is no .gpg-id in this store. If it's the right repository, run \"pass init\" in it."
    else "There is no .gpg-id for ${name.forDisplay()}. Create one with \"pass init\"."

fun RecipientNotFound.message(): String =
    "The store has no key for ${spec.forDisplay()}. Commit the public key to .gpg-identities/ and try again."

fun AppFileUnusable.message(): String =
    "The app can't use its file ${file.forDisplay()}. ${detail.sentence()} Check the file and try again."

/** For starting at login. It may be about a file that isn't the app's, or no file at all, so the detail says it all. */
fun AppFileUnusable.startAtLoginMessage(): String = "Start at login wasn't changed. ${detail.sentence()}"

fun StoreIoFailure.message(): String =
    "The store's files can't be used (${operation.forDisplay()}). ${detail.sentence()}"

fun GitIoFailure.message(): String = "Git failed (${operation.forDisplay()}). ${detail.sentence()}"

/** For a change to the store, which **was recorded**. The user would make it again after [message]. */
fun GitIoFailure.recordedMessage(): String =
    "The change is saved, so don't make it again. But the store's files don't have it yet, since git failed " +
        "(${operation.forDisplay()}). ${detail.sentence()} They get it with the next change or sync, or when the app " +
        "starts."

fun UnsupportedRemote.message(): String = "The address of the repository can't be used. ${reason.sentence()}"

fun UnrepresentableNames.message(): String =
    "This computer can't have files with these names, or not side by side: ${paths.shortList(", ")}. Rename them on " +
        "another computer and try again."

/** Asks whether to put back the files that were changed. [setAside] is where those that are there are moved to. */
fun FilesChangedOutside.question(setAside: Path): String =
    "Put these files back as the app left them? ${paths.shortList(", ", MAX_ASKED)}. Those that were changed or added " +
        "are moved to a new folder in ${"$setAside".forDisplay()} first, and those that were deleted come back."

/** For files that were put back. */
fun SetAside.message(): String {
    fun files(count: Int) = if (count == 1) "1 file" else "$count files"
    val back = "${files(restored.size)} put back."
    return if (moved.isEmpty()) back else "${files(moved.size)} moved to ${"$directory".forDisplay()}. $back"
}

/** Says how much of a file isn't shown, or null when all of it is. */
fun ConflictText.notShownMessage(): String? = when (notShown) {
    0 -> null
    1 -> "1 byte at the end of this file isn't shown. Look at the file elsewhere before you choose."
    else -> "$notShown bytes at the end of this file aren't shown. Look at the file elsewhere before you choose."
}

/** Names the entry, as there are others. */
fun FailedVersion.message(): String = "${file.path.forDisplay()} can't be shown. ${error.message()}"

/** The name of the entry, or of the file when it is another one. */
fun Conflict.title(): String = files.first().let { it.entry?.path ?: it.path }.forDisplay()

/**
 * Where the entry is now on [side], which has renamed it while the other changed it, or null when it hasn't, as far as
 * known. [ago] is how long that is ago.
 */
fun Conflict.renamedNote(side: ConflictSide, ago: String): String? {
    val names = renamedTo(side).ifEmpty { return null }
    val other = when (side) {
        ConflictSide.LOCAL -> "the other device"
        ConflictSide.REMOTE -> "this device"
    }
    val has = if (names.size == 1) "It has" else "They have"
    return "Renamed to ${names.entryNames()} $ago. $has the password from before the change on $other."
}

/** What the user loses by choosing [side], when that has renamed the entry, or null. [other] is the other choice. */
fun Conflict.renamedWarning(side: ConflictSide, other: String): String? {
    val names = renamedTo(side).ifEmpty { return null }.entryNames()
    return "This keeps only $names, with the older password. The newer one will then only be in the git history. " +
        "Choose \"$other\" to keep both entries: ${title()} with the newer password, and $names with the older one."
}

private fun List<ExpiredRecipient>.shownKeys(): String {
    val which = if (size == 1) "the encryption key of" else "the encryption keys of"
    return "$which ${map { it.spec }.shortList(" and ")} ${if (size == 1) "has" else "have"}"
}

private fun List<String>.entryNames() = map { it.removeSuffix(".gpg") }.shortList(" and ")

/** For the question whether to discard a draft that couldn't be saved. Null when no save has failed. */
fun EditorState.notSavedMessage(): String? = when (val phase = phase) {
    is EditorPhase.Failed -> "Your changes couldn't be saved. ${phase.error.message()}"
    // Not the question itself, as the buttons that answer it aren't there.
    is EditorPhase.ConfirmExpired ->
        "Your changes haven't been saved: ${phase.keys.shownKeys()} expired, and you haven't said whether to use " +
            "${if (phase.keys.size == 1) "it" else "them"} anyway."
    EditorPhase.Editing, EditorPhase.Saving ->
        if (failedSaves > 0) "Your changes couldn't be saved the last time you tried." else null
}

/** For an entry that was copied from while its file may not have the last change yet. */
fun EntryName.mayBeOldMessage(): String =
    "The copy from ${path.forDisplay()} may be an old one. The last change to this entry is saved, but its file " +
        "doesn't have that yet."

/** For a new name that has a [portabilityProblem], or null. It can be used all the same. */
fun EntryName.portabilityWarning(): String? = portabilityProblem()?.let { problem ->
    "Some of your devices may not be able to have this entry: ${problem.forDisplay().withFullStop()}"
}

/** Asks whether to encrypt to these keys all the same, of which there is at least one. Dates are those in [zone]. */
fun List<ExpiredRecipient>.question(zone: ZoneId = ZoneId.systemDefault()): String {
    val keys = joinToString(" ") {
        "The encryption key of ${it.spec.forDisplay()} expired on ${it.expiredAt.date(zone)}."
    }
    val which = if (size == 1) "key" else "keys"
    return "$keys Encrypt to the expired $which anyway? The app doesn't ask again until it is restarted."
}

/** What to do rather than saying yes to [question]. */
fun List<ExpiredRecipient>.renewHint(): String =
    if (size == 1) RENEW else "Renew them and commit the new public keys to .gpg-identities/."

/** Dates are those in [zone]. */
fun KeyWarning.message(zone: ZoneId = ZoneId.systemDefault()): String = when (this) {
    is KeyWarning.NotFound ->
        "The store has no key to encrypt to ${recipient.forDisplay()} with. Commit the public key to .gpg-identities/."
    is KeyWarning.Untrusted ->
        "You haven't trusted the key of ${recipient.forDisplay()}. Check that its fingerprint is " +
            "${fingerprint.forDisplay()}."
    is KeyWarning.Revoked ->
        "The ${usage.label} subkey of ${recipient.forDisplay()} was revoked. Commit a new public key to " +
            ".gpg-identities/."
    is KeyWarning.Expired ->
        "The ${usage.label} subkey of ${recipient.forDisplay()} expired on ${at.date(zone)}. $RENEW"
    is KeyWarning.ExpiresSoon ->
        "The ${usage.label} subkey of ${recipient.forDisplay()} expires on ${at.date(zone)}. $RENEW"
}

private const val RENEW = "Renew it and commit the new public key to .gpg-identities/."

private val SubkeyUsage.label: String
    get() = when (this) {
        SubkeyUsage.ENCRYPTION -> "encryption"
        SubkeyUsage.AUTHENTICATION -> "authentication"
    }

private fun Instant.date(zone: ZoneId): String = toJavaInstant().atZone(zone).toLocalDate().toString()

private fun address(host: String, port: Int): String =
    host.forDisplay() + if (port == SSH_PORT) "" else " (port $port)"

/**
 * For the details of an error, some of which are sentences already. Not for one that can start with a name in lower
 * case, which must stay as it is.
 */
private fun String.sentence(): String = forDisplay().replaceFirstChar { it.uppercaseChar() }.withFullStop()

private fun String.withFullStop(): String = if (endsWith('.')) this else "$this."

/** A server can name as many as it likes. */
private fun List<String>.shortList(separator: String, most: Int = MAX_LISTED): String {
    val more = size - most
    return take(most).joinToString(separator) { it.forDisplay() } + if (more > 0) " and $more more" else ""
}

private const val MAX_LISTED = 3

/** Where the user decides about them. */
private const val MAX_ASKED = 100
private const val SSH_PORT = 22
