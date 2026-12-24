package no.rosbach.pass.app

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.notExists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class UsageFileTest {
    @TempDir
    lateinit var directory: Path

    private val paths get() = AppPaths(directory.resolve("app"))
    private var now = Instant.parse("2026-01-31T12:00:00Z")
    private val clock = object : Clock {
        override fun now(): Instant = now
    }
    private val name = EntryName.parse("personal/example.com").throwIfError()
    private val other = EntryName.parse("work/example.org").throwIfError()

    private fun open() = UsageFile(paths, clock)

    private fun assertScore(expected: Double, actual: Double, message: String? = null) =
        assertEquals(expected, actual, 1e-9, message)

    @Test
    fun `nothing is created before the first use`() {
        assertScore(0.0, open().score(name))
        assertTrue(paths.root.notExists())
    }

    @Test
    fun `uses survive a restart`() {
        val usage = open()
        usage.record(name)
        usage.record(name)
        usage.record(other)
        assertScore(2.0, usage.score(name))

        now += 14.days
        val reopened = open()

        assertScore(1.0, reopened.score(name))
        assertScore(0.5, reopened.score(other))
    }

    @Test
    fun `a damaged file starts over`() {
        val use = """{"count":1.0,"lastMillis":0}"""
        for (text in listOf("", "[]", """{"personal/example.com":$use""", """{"personal/example.com":1}""")) {
            paths.root.createDirectories()
            paths.usage.writeText(text)

            val usage = open()
            assertScore(0.0, usage.score(name), text)
            usage.record(name)

            assertScore(1.0, open().score(name), text)
        }
    }

    @Test
    fun `a use in the future counts from now`() {
        open().record(name)
        now -= 28.days

        val usage = open()
        assertScore(1.0, usage.score(name))
        now += 14.days

        assertScore(0.5, usage.score(name))
    }

    @Test
    fun `a failed write doesn't disturb the caller`() {
        paths.usage.createDirectories()
        val usage = open()

        usage.record(name)

        assertScore(1.0, usage.score(name), "kept until the app stops")
    }

    @Test
    fun `concurrent uses are all kept`() {
        val usage = open()

        List(8) { thread { repeat(5) { usage.record(name) } } }.forEach { it.join() }

        assertScore(40.0, usage.score(name))
        assertScore(40.0, open().score(name))
    }
}
