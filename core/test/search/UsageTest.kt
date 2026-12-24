package no.rosbach.pass.core.search

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.throwIfError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class UsageTest {
    private val now = Instant.parse("2026-01-31T12:00:00Z")
    private val name = name("personal/example.com")
    private val other = name("work/example.org")

    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun assertScore(expected: Double, actual: Double) = assertEquals(expected, actual, 1e-9)

    @Test
    fun `an entry that was never used scores zero`() {
        assertEquals(0.0, Usage.NONE.score(name, now))
        assertEquals(0.0, Usage.NONE.recorded(other, now).score(name, now))
    }

    @Test
    fun `a use counts half after two weeks`() {
        val usage = Usage.NONE.recorded(name, now)

        assertScore(1.0, usage.score(name, now))
        assertScore(0.5, usage.score(name, now + 14.days))
        assertScore(0.25, usage.score(name, now + 28.days))
        assertScore(1.5, usage.recorded(name, now + 14.days).score(name, now + 14.days))
    }

    @Test
    fun `more uses beat a more recent single use`() {
        var usage = Usage.NONE
        repeat(3) { usage = usage.recorded(name, now - 7.days) }
        usage = usage.recorded(other, now)

        assertTrue(usage.score(name, now) > usage.score(other, now))
    }

    @Test
    fun `recording leaves the original alone`() {
        val before = Usage.NONE.recorded(name, now)
        val after = before.recorded(name, now)

        assertScore(1.0, before.score(name, now))
        assertScore(2.0, after.score(name, now))
        assertEquals(Usage.NONE, Usage.of(emptyMap()))
    }

    @Test
    fun `a clock set back doesn't raise a score`() {
        val usage = Usage.NONE.recorded(name, now)

        assertScore(1.0, usage.score(name, now - 28.days))
        assertScore(2.0, usage.recorded(name, now - 28.days).score(name, now - 28.days))
        assertScore(1.0, usage.score(name, Instant.DISTANT_PAST))
        assertEquals(0.0, usage.score(name, Instant.DISTANT_FUTURE))
    }

    @Test
    fun `entries that fade away are dropped`() {
        val usage = Usage.NONE.recorded(name, now)

        // 0.5^(91/14) is 0.011, and 0.5^(98/14) is 0.0078.
        assertEquals(setOf(name.path, other.path), usage.recorded(other, now + 91.days).toMap().keys)
        assertEquals(setOf(other.path), usage.recorded(other, now + 98.days).toMap().keys)
    }

    @Test
    fun `usage survives being stored`() {
        val usage = Usage.NONE.recorded(name, now - 3.days).recorded(name, now).recorded(other, now)

        assertEquals(usage, Usage.of(usage.toMap()))
    }

    @Test
    fun `stored uses that can't be right are left out`() {
        val bad = listOf(-1.0, 0.0, -0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        val stored = bad.withIndex().associate { [i, count] -> "bad-$i" to Use(count, now) } +
            mapOf("../escape" to Use(1.0, now), "" to Use(1.0, now), name.path to Use(2.5, now))

        assertEquals(mapOf(name.path to Use(2.5, now)), Usage.of(stored).toMap())
    }

    @Test
    fun `changing the stored map later doesn't change the usage`() {
        val stored = mutableMapOf(name.path to Use(1.0, now))
        val usage = Usage.of(stored)
        stored[name.path] = Use(Double.NaN, now)

        assertScore(1.0, usage.score(name, now))
    }
}
