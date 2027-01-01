package no.rosbach.pass

import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** What `logback.xml` makes of a message. */
class LogTest {
    private fun logged(message: String, e: Throwable? = null): String {
        val output = ByteArrayOutputStream()
        val before = System.err
        System.setErr(PrintStream(output, true, Charsets.UTF_8))
        try {
            LoggerFactory.getLogger("no.rosbach.pass.LogTest").warn(message, e)
        } finally {
            System.setErr(before)
        }
        return output.toString(Charsets.UTF_8).replace(System.lineSeparator(), "\n")
    }

    @Test
    fun `nothing in a message can control the terminal, start a line or turn the text around`() {
        // ESC, CSI as one character, a new line and right-to-left override.
        val line = logged("a\u001Bb\u009Bc\nd\u202Ee æ")

        assertContains(line, "a?b?c?d?e æ")
        assertEquals(1, line.trimEnd('\n').lines().size)
    }

    @Test
    fun `an exception keeps its lines, and nothing else that controls the terminal`() {
        val lines = logged("failed", IllegalStateException("a\u009Bb\u001Bc"))

        assertContains(lines, "IllegalStateException: a?b?c\n\tat ")
    }

    @Test
    fun `the lines of an exception may end as those of Windows, and nothing else goes back in a line`() {
        val lines = logged("failed", IllegalStateException("a\rb\r\nc"))

        assertContains(lines, "a?b\r\nc".replace(System.lineSeparator(), "\n"))
    }
}
