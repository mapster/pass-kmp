package no.rosbach.pass.core.generator

import java.security.SecureRandom

/** The kinds of characters that a password is made of. All but [SYMBOLS] are fixed: the ASCII ones. */
enum class CharacterClass { LOWERCASE, UPPERCASE, DIGITS, SYMBOLS }

/**
 * What a generated password is like. [minimums] has the classes to use, and how many of each there must be at least.
 * [symbols] are those to choose from, and only count when [CharacterClass.SYMBOLS] is used.
 */
data class GeneratorOptions(
    val length: Int = 24,
    val minimums: Map<CharacterClass, Int> = CharacterClass.entries.associateWith { 1 },
    val symbols: String = "!#$%&*+-=?@^_",
) {
    /** What is wrong, for the user, or null. */
    fun problem(): String? = when {
        length !in MIN_LENGTH..MAX_LENGTH -> "The length must be from $MIN_LENGTH to $MAX_LENGTH."
        minimums.isEmpty() -> "Choose at least one kind of character."
        minimums.values.any { it < 0 } -> "A minimum can't be below 0."
        minimums.values.sumOf { it.toLong() } > length -> "The minimums add up to more than the length."
        CharacterClass.SYMBOLS !in minimums -> null
        symbols.isEmpty() -> "Enter at least one symbol."
        !symbols.all(::isSymbol) -> "Only ASCII symbols can be used, and no letters, digits or spaces."
        else -> null
    }

    private fun isSymbol(char: Char): Boolean = char in '!'..'~' && !char.isLetterOrDigit()

    companion object {
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 128
    }
}

/** Makes passwords from [random]. */
class PasswordGenerator(private val random: SecureRandom = SecureRandom()) {
    /**
     * A new password, which the caller wipes when done. [options] must have no [GeneratorOptions.problem].
     *
     * It is made in the array that is returned, so there is no other copy to wipe. Every choice is by
     * `nextInt(bound)`, which makes each equally likely.
     */
    fun generate(options: GeneratorOptions): CharArray {
        val problem = options.problem()
        require(problem == null) { "$problem" }

        val password = CharArray(options.length)
        var count = 0
        for ([characterClass, minimum] in options.minimums) {
            val characters = options.charactersOf(characterClass)
            repeat(minimum) { password[count++] = characters.pick() }
        }
        val all = options.minimums.keys.joinToString("") { options.charactersOf(it) }
        while (count < password.size) password[count++] = all.pick()
        shuffle(password)
        return password
    }

    private fun String.pick(): Char = this[random.nextInt(length)]

    /** Fisher-Yates, so that the places of the minimums can't be told. */
    private fun shuffle(password: CharArray) {
        for (last in password.lastIndex downTo 1) {
            val other = random.nextInt(last + 1)
            val char = password[last]
            password[last] = password[other]
            password[other] = char
        }
    }

    /** Each once, so that none is more likely than the others. */
    private fun GeneratorOptions.charactersOf(characterClass: CharacterClass): String = when (characterClass) {
        CharacterClass.LOWERCASE -> "abcdefghijklmnopqrstuvwxyz"
        CharacterClass.UPPERCASE -> "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        CharacterClass.DIGITS -> "0123456789"
        CharacterClass.SYMBOLS -> symbols.toSet().joinToString("")
    }
}
