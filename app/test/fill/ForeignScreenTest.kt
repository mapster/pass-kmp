package no.rosbach.pass.app.fill

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ForeignScreenTest {
    private val failures = mutableListOf<Throwable>()

    private fun <T : Any> read(read: () -> T?): T? = readForeign(failures::add, read)

    private fun depth(node: Int): Int = 1 + depth(node + 1)

    @Test
    fun `a screen that can't be read is none, also when it is too deep`() {
        assertEquals("screen", read { "screen" })
        assertNull(read { null })
        assertEquals(0, failures.size)
        assertNull(read<String> { throw IllegalStateException("gone") })
        assertNull(read { depth(0) })
        assertIs<IllegalStateException>(failures[0])
        assertIs<StackOverflowError>(failures[1])
    }

    @Test
    fun `a cancellation and any other error go on`() {
        assertFailsWith<CancellationException> { read<String> { throw CancellationException("cancelled") } }
        assertFailsWith<OutOfMemoryError> { read<String> { throw OutOfMemoryError() } }
        assertEquals(0, failures.size)
    }

    @Test
    fun `who comes back from the settings has left nothing`() = runTest {
        var left = 0
        val away = AwayInSettings(backgroundScope)
        away.begin { left++ }
        advanceTimeBy(1.minutes)
        away.onBack()
        away.giveUp()
        advanceTimeBy(5.minutes)
        assertEquals(0, left)
    }

    @Test
    fun `who goes elsewhere, or stays away for long, has left it once`() = runTest {
        var left = 0
        val away = AwayInSettings(backgroundScope)
        away.begin { left++ }
        away.giveUp()
        advanceTimeBy(5.minutes)
        assertEquals(1, left)

        away.begin { left++ }
        advanceTimeBy(2.minutes - 1.seconds)
        assertEquals(1, left)
        advanceTimeBy(2.seconds)
        assertEquals(2, left)
        away.giveUp()
        assertEquals(2, left)

        // A second one takes its place.
        away.begin { left += 10 }
        away.begin { left += 100 }
        assertEquals(12, left)
        advanceTimeBy(3.minutes)
        assertEquals(112, left)
    }
}
