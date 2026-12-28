package no.rosbach.pass.test

import android.util.Log
import java.io.File
import kotlin.io.encoding.Base64

private const val LOG = "logcat -d -b all"
private const val LOG_BEGINS = "The search for secrets begins here"

/** Has [checkNowhere] find what is logged from now on, also when much else is logged after it. */
internal fun TestPhone.keepLog() {
    // Android's log is a ring, and forgets the oldest.
    val _ = run("logcat -b all -G 16M")
    Log.i("control", LOG_BEGINS)
}

/**
 * Checks that none of [secrets] is in a file of the app, nor in what Android logs or tells of it. [moment] is what the
 * exception says about when that was. Needs [keepLog] at the start of the test.
 */
internal fun TestPhone.checkNowhere(secrets: List<String>, moment: String) {
    val forms = secrets.flatMap(::formsOf)
    val files = inFiles(forms)
    check(files.isEmpty()) { "$moment: they are in files: $files" }
    for (command in listOf("dumpsys activity", "dumpsys notification --noredact", LOG)) {
        val output = outputOf(command)
        check(output.length > 1000) { "$command says nothing: $output" }
        check(command != LOG || LOG_BEGINS in output) { "$moment: the log doesn't go back to the start of the test" }
        val found = forms.filter { it.isIn(output) }
        check(found.isEmpty()) { "$moment: they are in $command: $found" }
    }
}

/**
 * Checks that [checkNowhere] looks at the right places, and finds each form of [secrets] there. They are in the log
 * after this, so it has to come last.
 */
internal fun TestPhone.checkSearchFinds(secrets: List<String>) {
    val forms = secrets.flatMap(::formsOf)
    val control = File(storeDirectory, ".git/control")
    control.writeBytes(forms.map { it.bytes }.reduce { all, next -> all + " and ".encodeToByteArray() + next })
    check(inFiles(forms).toSet() == forms.map { it to control }.toSet()) { "The search in files doesn't find all" }
    check(control.delete())
    // Android logs text. The rest can only be there as text, too.
    val texts = forms.filter { it.isText }
    for (form in texts) Log.i("control", form.bytes.decodeToString())
    waitUntil("the search in the log finds all") { outputOf(LOG).let { log -> texts.all { it.isIn(log) } } }
}

private fun TestPhone.outputOf(command: String) = run(command).encodeToByteArray().asCharacters()

/** What is in which file, or in its name. */
private fun TestPhone.inFiles(forms: List<Form>): List<Pair<Form, File>> =
    listOfNotNull(application.dataDir, application.getExternalFilesDir(null)).flatMap { directory ->
        directory.walkTopDown().flatMap { file ->
            val content = if (file.isFile) file.readBytes().asCharacters() else ""
            val name = file.name.encodeToByteArray().asCharacters()
            forms.filter { it.isIn(name) || it.isIn(content) }.map { it to file }
        }
    }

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
