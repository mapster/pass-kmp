package no.rosbach.pass.app

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.generator.CharacterClass
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.notExists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SettingsFileTest {
    @TempDir
    lateinit var directory: Path

    private val paths get() = AppPaths(directory.resolve("app"))
    private val fingerprint = "0123456789ABCDEF0123456789ABCDEF01234567"

    private fun open() = SettingsFile.open(paths).throwIfError()

    private fun writeFile(text: String) {
        paths.root.createDirectories()
        paths.settings.writeText(text)
    }

    private fun assertUnusable(
        result: Outcome<*, AppFileUnusable>,
        message: String? = null,
        checkDetail: (String) -> Unit = {},
    ) {
        val error = assertIs<AppFileUnusable>(assertIs<Outcome.Err<*>>(result, message).error, message)
        assertEquals(paths.settings.toString(), error.file, message)
        checkDetail(error.detail)
    }

    @Test
    fun `a missing file gives the defaults and creates nothing`() {
        assertEquals(
            Settings(
                cardIdentity = null,
                trustedKeys = emptySet(),
                activeProfile = null,
                pinIdleMinutes = 15,
                clipboardSeconds = 45,
                expiryWarningDays = 60,
                syncAfterMinutes = 10,
                generator = GeneratorSettings(24, 1, 1, 1, 1, "!#$%&*+-=?@^_"),
                popupHotkey = null,
                pinUntilForgotten = null,
                pinKeyboard = false,
            ),
            open().current.value,
        )
        assertTrue(paths.root.notExists())
    }

    @Test
    fun `settings survive a restart`() {
        val generator = GeneratorSettings(12, null, 0, 3, null, "#")
        val settings =
            Settings("ssh-rsa AAAA example", setOf(fingerprint), "work", 1, 600, 365, 1440, generator, "ctrl+f1", false)
        val file = open()

        assertEquals(Unit.ok(), file.update { settings })

        assertEquals(settings, file.current.value)
        assertEquals(settings, open().current.value)
    }

    @Test
    fun `a damaged file is an error and is left as it is`() {
        val damaged = listOf(
            "",
            "null",
            "[]",
            """{"trustedKeys":["$fingerprint"]""",
            """{"trustedKeys":null}""",
            """{"trustedKeys":"$fingerprint"}""",
            """{"pinIdleMinutes":"$fingerprint"}""",
            """{"pinIdleMinutes":99999999999}""",
        )
        for (text in damaged) {
            writeFile(text)

            assertUnusable(SettingsFile.open(paths), text) { detail ->
                assertFalse("0123" in detail || "9999" in detail, "quotes the file: $detail")
            }

            assertEquals(text, paths.settings.readText())
        }
    }

    @Test
    fun `a file that isn't UTF-8 is an error`() {
        val bytes = """{"activeProfile":"""".encodeToByteArray() + 0xFF.toByte() + "\"}".encodeToByteArray()
        writeFile("")
        paths.settings.writeBytes(bytes)

        assertUnusable(SettingsFile.open(paths))
        assertContentEquals(bytes, paths.settings.readBytes())
    }

    @Test
    fun `a file that can't be read is an error`() {
        paths.settings.createDirectories()

        assertUnusable(SettingsFile.open(paths))
    }

    @Test
    fun `a trusted key that isn't a fingerprint is an error`() {
        for (key in listOf("", "test@example.invalid", fingerprint.lowercase(), "0x$fingerprint")) {
            writeFile("""{"trustedKeys":["$fingerprint","$key"]}""")

            assertUnusable(SettingsFile.open(paths), key) { detail ->
                assertFalse(key.isNotEmpty() && key in detail, detail)
            }
        }
    }

    @Test
    fun `unknown settings are ignored`() {
        writeFile("""{"fromTheFuture":{"a":[1]},"clipboardSeconds":30}""")

        assertEquals(Settings(clipboardSeconds = 30), open().current.value)
    }

    @Test
    fun `a file from before the PIN could be remembered until it is forgotten reads as before`() {
        writeFile("""{"pinIdleMinutes":5,"trustedKeys":["$fingerprint"],"popupHotkey":"ctrl+f1"}""")

        val expected = Settings(pinIdleMinutes = 5, trustedKeys = setOf(fingerprint), popupHotkey = "ctrl+f1")
        assertEquals(expected, open().current.value)
        assertEquals(null, open().current.value.pinUntilForgotten)
        assertEquals(false, open().current.value.pinKeyboard)
    }

    @Test
    fun `numbers out of range are an error`() {
        val ranges = mapOf(
            "pinIdleMinutes" to 1..1440,
            "clipboardSeconds" to 5..600,
            "expiryWarningDays" to 1..365,
            "syncAfterMinutes" to 1..1440,
        )
        for ([name, range] in ranges) {
            for (number in listOf(range.first, range.last)) {
                writeFile("""{"$name":$number}""")
                assertIs<Outcome.Ok<*>>(SettingsFile.open(paths), "$name $number")
            }
            for (number in listOf(range.first - 1, range.last + 1, -1)) {
                writeFile("""{"$name":$number}""")
                assertUnusable(SettingsFile.open(paths), "$name $number") { assertTrue(name in it, it) }
            }
        }
    }

    @Test
    fun `the generator starts with its own defaults, and gives back what it got`() {
        assertEquals(GeneratorOptions(), GeneratorSettings().toOptions())
        val options = GeneratorOptions(30, mapOf(CharacterClass.UPPERCASE to 0, CharacterClass.SYMBOLS to 2), "%")
        assertEquals(options, GeneratorSettings.of(options).toOptions())
    }

    @Test
    fun `options that the generator can't use are an error`() {
        for (generator in listOf(
            """{"length":3}""", """{"length":999}""", """{"digits":-1}""", """{"symbolCharacters":"abc"}""",
            """{"length":4,"digits":5}""", """{"lowercase":null,"uppercase":null,"digits":null,"symbols":null}""",
        )) {
            writeFile("""{"generator":$generator}""")
            assertUnusable(SettingsFile.open(paths), generator) { assertTrue("generator" in it, it) }
        }
    }

    @Test
    fun `a hotkey is one, or empty`() {
        for (hotkey in listOf("", "ctrl+alt+p")) {
            writeFile("""{"popupHotkey":"$hotkey"}""")
            assertEquals(hotkey, open().current.value.popupHotkey)
        }
        for (hotkey in listOf(" ", "p", "shift+p", "ctrl+enter")) {
            writeFile("""{"popupHotkey":"$hotkey"}""")
            assertUnusable(SettingsFile.open(paths), hotkey) { assertTrue("popupHotkey" in it, it) }
        }
    }

    @Test
    fun `an update that isn't valid changes nothing`() {
        val file = open()
        file.update { it.copy(clipboardSeconds = 30) }.throwIfError()
        val before = paths.settings.readText()

        assertUnusable(file.update { it.copy(clipboardSeconds = 0) })
        assertUnusable(file.update { it.copy(trustedKeys = setOf("test@example.invalid")) })

        assertEquals(Settings(clipboardSeconds = 30), file.current.value)
        assertEquals(before, paths.settings.readText())
    }

    @Test
    fun `an update that can't be written isn't shown`() {
        val file = open()
        file.update { it.copy(clipboardSeconds = 30) }.throwIfError()
        paths.settings.deleteExisting()
        paths.settings.createDirectories()

        assertUnusable(file.update { it.copy(clipboardSeconds = 60) })

        assertEquals(30, file.current.value.clipboardSeconds)
    }

    @Test
    fun `concurrent updates are all kept`() {
        val file = open()
        val keys = (0 until 80).map { "%040X".format(it) }

        keys.chunked(10)
            .map { chunk ->
                thread { for (key in chunk) file.update { it.copy(trustedKeys = it.trustedKeys + key) }.throwIfError() }
            }
            .forEach { it.join() }

        assertEquals(keys.toSet(), file.current.value.trustedKeys)
        assertEquals(keys.toSet(), open().current.value.trustedKeys)
    }
}
