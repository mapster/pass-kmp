package no.rosbach.pass.test

import android.util.Log
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.text.NEW_PASSWORD
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.cardsim.TestKey
import java.io.File
import kotlin.io.encoding.Base64

// Nothing else on the phone may have any of these. What is typed is ASCII, as a keyboard can't type the rest.
private const val PIN = "73914682"
private const val LOGIN = "e2e-login@example.invalid"
private const val OWN_PASSWORD = "own-Kettle-5820"
private const val OTHER_PASSWORD = "other-Søppel-7093"

/** The title of the notification. */
private const val PIN_REMEMBERED = "YubiKey PIN remembered"

/**
 * What a person does with the app, from the first start on: fills in a web page, makes an account, settles a conflict
 * with another device, and has the PIN forgotten. Then no secret may be in any file of the app, nor in what Android
 * logs or tells of it, as in `DesktopEndToEndTest`.
 */
fun TestPhone.`from the setup to daily use and no secret is left anywhere`() {
    application.key.pin = PIN
    setUp(PIN)
    fillOtherApps()

    withPages("login" to page("<form>$USER_FIELD<br>$PASSWORD_FIELD</form>")) {
        takeSuggestion("Web user", SEARCH)
        chooseEntry()
        agree()
        // The PIN is still there from the setup.
        tapKey("The page has alice and $PASSWORD")
    }

    val name = newName()
    var generated = ""
    withPages("login" to form(SIGN_UP_FIELDS)) {
        takeSuggestion("Web user", NEW_PASSWORD)
        screen.waitFor("Save and fill")
        generated = draftPassword()
        screen.fill("Name", name)
        screen.fill("User name", LOGIN)
        screen.tap("Save and fill")
        screen.waitFor("The page has $LOGIN and $generated and $generated")
    }
    openApp()
    syncNow()
    tapKey("Synced just now")
    check(isAllPushed()) { "The server doesn't have the new account" }

    changeOnAnotherDevice(name)
    changeHere(name)
    syncNow()
    tapKey("Sync stopped: 1 conflict")
    settle(name)
    checkInAnotherClone(name, "after-the-conflict")

    val _ = run("cmd statusbar expand-notifications")
    screen.swipe(PIN_REMEMBERED)
    waitUntil("the notification is gone") { notices().isEmpty() }
    val _ = run("cmd statusbar collapse")
    openApp()
    waitUntil("the PIN is forgotten") { !application.phone.app.card.pinCached.value }

    checkNothingIsLeft(listOf(PIN, LOGIN, PASSWORD, generated, OWN_PASSWORD, OTHER_PASSWORD))
}

/** From the list of entries, or the sync below it. */
private fun TestPhone.syncNow() {
    screen.waitFor("Search")
    screen.tap("Details")
    screen.tap("Sync now")
}

/** With another password. It is encrypted and pushed as the app does. */
private fun TestPhone.changeOnAnotherDevice(name: String) {
    val key = TestKey.loadSecret(application.serverFile("key.asc").readBytes())
    val crypto = PassCrypto(
        PublicKeyring.of(key.publicRing), setOf(key.primaryFingerprint), application.phone.app.card.session,
    )
    anotherClone("another-device").use { clone ->
        val content = Plaintext("$OTHER_PASSWORD\nlogin: $LOGIN\n".encodeToByteArray())
            .use { crypto.encrypt(it, listOf(key.recipient)) }.throwIfError()
        move(SimulatedKey.Move.HOLD)
        runBlocking {
            clone.exclusive { change("Edit $name.", listOf(FileChange("$name.gpg", content))) }.throwIfError()
            check(clone.sync().throwIfError() == SyncResult.Synced(pulled = 0, pushed = 1)) { "It wasn't pushed" }
        }
        move(SimulatedKey.Move.TAKE_AWAY)
    }
}

private fun TestPhone.changeHere(name: String) {
    screen.back()
    screen.fill("Search", name.substringAfter('/').dropLast(1))
    screen.hideKeyboard()
    screen.tap(name.substringAfter('/'))
    screen.waitFor(name)
    screen.tap("Unlock")
    tapKey(LOGIN)
    screen.scrollTo("Edit")
    screen.tap("Edit")
    screen.waitFor("Edit $name")
    screen.fill("Password", OWN_PASSWORD)
    screen.tap("Save")
    screen.waitFor("Unlock")
    screen.back()
    // The search still has what was typed.
    screen.fill("Search", "")
}

/** Looks at the version of the other device, and keeps that. */
private fun TestPhone.settle(name: String) {
    screen.tap("Choose which to keep")
    screen.waitFor("Other device")
    screen.scrollTo("Show Other device of $name")
    screen.tap("Show Other device of $name")
    tapKey("From the other device:")
    screen.screenshot("conflict")
    screen.scrollTo("Hide this version")
    screen.tap("Hide this version")
    screen.tap("Other device")
    screen.scrollTo("Keep the chosen versions")
    screen.tap("Keep the chosen versions")
    tapKey { waitUntil("the choice is pushed") { isAllPushed() } }
    check(application.phone.main.value?.syncState?.value?.conflicts?.isEmpty() == true) { "It isn't settled" }
}

private fun TestPhone.checkNothingIsLeft(secrets: List<String>) {
    val forms = secrets.flatMap(::formsOf)
    val directories = listOfNotNull(application.dataDir, application.getExternalFilesDir(null))
    fun inFiles() = directories.flatMap { directory ->
        directory.walkTopDown().flatMap { file ->
            val content = if (file.isFile) file.readBytes().asCharacters() else ""
            val name = file.name.encodeToByteArray().asCharacters()
            forms.filter { it.isIn(name) || it.isIn(content) }.map { it to file }
        }
    }
    fun inOutput(command: String): List<Form> {
        val output = run(command).encodeToByteArray().asCharacters()
        return forms.filter { it.isIn(output) }
    }
    check(inFiles().isEmpty()) { "They are in files: ${inFiles()}" }
    for (command in listOf("dumpsys activity", "dumpsys notification --noredact", LOG)) {
        check(inOutput(command).isEmpty()) { "They are in $command: ${inOutput(command)}" }
    }

    // It has looked at the right places, and finds each of them there.
    val control = File(storeDirectory, ".git/control")
    control.writeBytes(forms.map { it.bytes }.reduce { all, next -> all + " and ".encodeToByteArray() + next })
    check(inFiles().toSet() == forms.map { it to control }.toSet()) { "The search in files doesn't find all" }
    check(control.delete())
    // Android logs text. The rest can only be there as text, too.
    for (form in forms.filter { it.isText }) Log.i("control", form.bytes.decodeToString())
    waitUntil("the search in the log finds all") { inOutput(LOG).containsAll(forms.filter { it.isText }) }
}

private const val LOG = "logcat -d -b all"

/** Every byte is one of them, so that it can be searched. */
private fun ByteArray.asCharacters() = toString(Charsets.ISO_8859_1)

/** A secret as it could end up in a file or a log. */
private class Form(private val description: String, val bytes: ByteArray, val isText: Boolean = true) {
    private val characters = bytes.asCharacters()

    fun isIn(content: String) = characters in content

    override fun toString() = description
}

private fun formsOf(secret: String): List<Form> {
    val bytes = secret.encodeToByteArray()
    val hex = bytes.toHexString()
    // What Base64 makes of it depends on how many bytes come before it. Its ends depend on what those are.
    val encoded = (0..2).map { before ->
        val whole = Base64.encode(ByteArray(before) + bytes)
        whole.substring(if (before == 0) 0 else before + 1, (before + bytes.size) * 8 / 6)
    }
    return listOf(
        Form("$secret as text", bytes),
        Form("$secret as UTF-16", secret.toByteArray(Charsets.UTF_16LE), isText = false),
        Form("$secret as UTF-16BE", secret.toByteArray(Charsets.UTF_16BE), isText = false),
        Form("$secret as hex", hex.encodeToByteArray()),
        Form("$secret as upper-case hex", hex.uppercase().encodeToByteArray()),
        Form("$secret as an array", bytes.joinToString(", ").encodeToByteArray()),
    ) + encoded.mapIndexed { before, text -> Form("$secret in Base64 after $before bytes", text.encodeToByteArray()) }
}
