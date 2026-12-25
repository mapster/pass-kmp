package no.rosbach.pass.core.generator

import no.rosbach.pass.core.generator.CharacterClass.DIGITS
import no.rosbach.pass.core.generator.CharacterClass.LOWERCASE
import no.rosbach.pass.core.generator.CharacterClass.SYMBOLS
import no.rosbach.pass.core.generator.CharacterClass.UPPERCASE
import java.security.SecureRandom
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PasswordGeneratorTest {
    /** The same every time, so that no test fails by chance. */
    private class Seeded(seed: Int) : SecureRandom() {
        private val random = Random(seed)

        override fun nextBytes(bytes: ByteArray) {
            random.nextBytes(bytes)
        }
    }

    private val generator = PasswordGenerator(Seeded(1))

    private fun count(password: CharArray, characters: String) = password.count { it in characters }

    @Test
    fun `it has the length and the minimums`() {
        repeat(500) {
            val password = generator.generate(
                GeneratorOptions(12, mapOf(LOWERCASE to 0, UPPERCASE to 2, DIGITS to 3, SYMBOLS to 4)),
            )

            assertEquals(12, password.size)
            assertTrue(count(password, UPPER) >= 2)
            assertTrue(count(password, DIGIT) >= 3)
            assertTrue(count(password, GeneratorOptions().symbols) >= 4)
        }
        val default = generator.generate(GeneratorOptions())
        assertEquals(24, default.size)
        for (characters in listOf(LOWER, UPPER, DIGIT, "!#$%&*+-=?@^_")) assertTrue(count(default, characters) >= 1)
    }

    @Test
    fun `it only uses what is allowed`() {
        fun used(options: GeneratorOptions) = List(200) { generator.generate(options).toList() }.flatten().toSet()

        assertEquals((DIGIT + "~|").toSet(), used(GeneratorOptions(20, mapOf(DIGITS to 1, SYMBOLS to 0), "~|")))
        assertEquals((LOWER + UPPER).toSet(), used(GeneratorOptions(128, mapOf(LOWERCASE to 0, UPPERCASE to 0))))
    }

    @Test
    fun `every character is equally likely`() {
        // A symbol that is given twice isn't more likely.
        val options = GeneratorOptions(100, CharacterClass.entries.associateWith { 0 }, "!#$%&*+-=?@^_!!")
        val counts = List(2000) { generator.generate(options).toList() }.flatten().groupingBy { it }.eachCount()

        assertEquals(26 + 26 + 10 + 13, counts.size)
        val likelihood = 1.0 / counts.size
        val expected = 200_000 * likelihood
        val deviation = sqrt(expected * (1 - likelihood))
        for ([character, count] in counts) {
            assertTrue(abs(count - expected) < 5 * deviation, "'$character' $count times, not about $expected")
        }
    }

    @Test
    fun `minimums that fill the whole length`() {
        val options = GeneratorOptions(6, mapOf(LOWERCASE to 1, UPPERCASE to 2, DIGITS to 3))
        val passwords = List(6000) { generator.generate(options) }

        for (password in passwords) {
            assertEquals(listOf(1, 2, 3), listOf(LOWER, UPPER, DIGIT).map { count(password, it) })
        }
        // The one lowercase letter is as often in each place, so they are shuffled.
        for (place in 0..<6) {
            val times = passwords.count { it[place] in LOWER }
            assertTrue(abs(times - 1000) < 5 * sqrt(6000 * 1.0 / 6 * 5 / 6), "$times times in place $place")
        }
    }

    @Test
    fun `it is as random as what it is given`() {
        assertContentEquals(
            PasswordGenerator(Seeded(7)).generate(GeneratorOptions()),
            PasswordGenerator(Seeded(7)).generate(GeneratorOptions()),
        )
        assertTrue(!PasswordGenerator().generate(GeneratorOptions())
            .contentEquals(PasswordGenerator().generate(GeneratorOptions())))
    }

    @Test
    fun `the default options and those at the limits are fine`() {
        assertNull(GeneratorOptions().problem())
        assertNull(GeneratorOptions(4).problem())
        assertNull(GeneratorOptions(128).problem())
        assertNull(GeneratorOptions(symbols = "!~").problem())
    }

    @Test
    fun `a length outside of 4 to 128 is a problem`() {
        val few = mapOf(DIGITS to 0)
        assertProblem("The length must be from 4 to 128.", GeneratorOptions(3, few))
        assertProblem("The length must be from 4 to 128.", GeneratorOptions(129, few))
    }

    @Test
    fun `no class is a problem`() =
        assertProblem("Choose at least one kind of character.", GeneratorOptions(minimums = emptyMap()))

    @Test
    fun `a minimum below 0 is a problem`() =
        assertProblem("A minimum can't be below 0.", GeneratorOptions(minimums = mapOf(DIGITS to -1, LOWERCASE to 5)))

    @Test
    fun `minimums over the length are a problem`() {
        val problem = "The minimums add up to more than the length."
        assertProblem(problem, GeneratorOptions(8, mapOf(DIGITS to 5, LOWERCASE to 4)))
        assertProblem(problem, GeneratorOptions(8, mapOf(DIGITS to Int.MAX_VALUE, LOWERCASE to Int.MAX_VALUE)))
    }

    @Test
    fun `no symbols is a problem, but only when they are used`() {
        assertProblem("Enter at least one symbol.", GeneratorOptions(symbols = ""))
        assertNull(GeneratorOptions(minimums = mapOf(DIGITS to 1), symbols = "").problem())
    }

    @Test
    fun `a symbol that is a letter, digit, space or not printable ASCII is a problem`() {
        for (symbol in listOf("a", "Z", "5", " ", "\n", "\u007F", "\u00E5", "\u20AC", "\uD83D\uDE00")) {
            assertProblem(
                "Only ASCII symbols can be used, and no letters, digits or spaces.",
                GeneratorOptions(symbols = "!$symbol"),
            )
        }
    }

    private fun assertProblem(expected: String, options: GeneratorOptions) {
        assertEquals(expected, assertNotNull(options.problem()))
        assertFailsWith<IllegalArgumentException> { generator.generate(options) }
    }

    private companion object {
        const val LOWER = "abcdefghijklmnopqrstuvwxyz"
        const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        const val DIGIT = "0123456789"
    }
}
