package no.rosbach.pass.core.search

import no.rosbach.pass.core.EntryName

/** The top-level folder, or null for an entry at the root. */
val EntryName.profile: String? get() = if ('/' in path) path.substringBefore('/') else null

/**
 * An entry that matches a search. [matched] are the indices in `name.path` to highlight, sorted and each once. They
 * count UTF-16 units, as `String` does, and never cover half of a surrogate pair.
 */
data class SearchHit(val name: EntryName, val matched: List<Int>)

/** Finds entries by parts of their names. */
object EntrySearch {
    /**
     * The entries that match every word of [query], best first. An empty query matches all.
     *
     * Words are separated by spaces, and case is ignored. A word matches best when it starts a part of the name (at the
     * start, or after `/`, `.`, `-`, `_` or a space), then somewhere in it, then with its letters there in order. An
     * entry ranks by its worst word, then by [score] (highest first), then by the shorter path, then by name. For an
     * empty query, the length of the path doesn't count.
     *
     * When a word is in several places, the first one of the best kind is the match. [score] is called once per match.
     */
    fun search(query: String, entries: List<EntryName>, score: (EntryName) -> Double): List<SearchHit> {
        val words = query.split(' ').filter { it.isNotEmpty() }.map(::foldedCodePoints)
        if (words.isEmpty()) {
            return entries.map { Candidate(SearchHit(it, emptyList()), MatchKind.PART_START, score(it)) }
                .sortedWith(byScore.then(byName)).map { it.hit }
        }
        return entries.mapNotNull { match(it, words, score) }
            .sortedWith(compareBy(Candidate::worst).then(byScore).thenBy { it.hit.name.path.length }.then(byName))
            .map { it.hit }
    }

    /** How a word matches a name, best first. */
    private enum class MatchKind {
        /** It starts a part of the name: at the start, or after one of [PART_SEPARATORS]. */
        PART_START,

        /** It is somewhere in the name. */
        MIDDLE,

        /** Its letters are in the name, in order. */
        SCATTERED,
    }

    private class Candidate(val hit: SearchHit, val worst: MatchKind, val score: Double)

    private val byScore = compareByDescending(Candidate::score)
    private val byName = compareBy<Candidate> { it.hit.name }

    private fun match(name: EntryName, words: List<IntArray>, score: (EntryName) -> Double): Candidate? {
        val text = foldedCodePoints(name.path)
        val isMatched = BooleanArray(text.size)
        val worst = words.maxOf { word -> matchWord(text, word, isMatched) ?: return null }
        return Candidate(SearchHit(name, utf16Indices(name.path, isMatched)), worst, score(name))
    }

    /** The best way that [word] matches [text], or null when it doesn't. Marks the match in [isMatched]. */
    private fun matchWord(text: IntArray, word: IntArray, isMatched: BooleanArray): MatchKind? {
        // First, as it takes one pass, and rules out the other kinds for most names.
        val scattered = scatteredMatch(text, word) ?: return null
        var middle = -1
        for (start in 0..text.size - word.size) {
            if (!text.hasAt(start, word)) continue
            if (start == 0 || text[start - 1].isPartSeparator()) {
                isMatched.fill(true, start, start + word.size)
                return MatchKind.PART_START
            }
            if (middle < 0) middle = start
        }
        if (middle >= 0) {
            isMatched.fill(true, middle, middle + word.size)
            return MatchKind.MIDDLE
        }
        for (index in scattered) isMatched[index] = true
        return MatchKind.SCATTERED
    }

    /** The first index of each letter of [word] after the one before it, or null when they aren't all there. */
    private fun scatteredMatch(text: IntArray, word: IntArray): IntArray? {
        val indices = IntArray(word.size)
        var found = 0
        for (index in text.indices) {
            if (text[index] != word[found]) continue
            indices[found++] = index
            if (found == word.size) return indices
        }
        return null
    }

    private fun IntArray.hasAt(start: Int, word: IntArray): Boolean = word.indices.all { this[start + it] == word[it] }

    private fun Int.isPartSeparator(): Boolean = PART_SEPARATORS.any { it.code == this }

    /**
     * The code points of [text], without differences in case. Each is folded by itself, unlike with
     * `String.lowercase()`, which can change the length and so shift the indices.
     */
    private fun foldedCodePoints(text: String): IntArray {
        val folded = IntArray(text.length)
        var count = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            folded[count++] = Character.toLowerCase(Character.toUpperCase(codePoint))
            index += Character.charCount(codePoint)
        }
        return folded.copyOf(count)
    }

    /** The indices in [text] of the code points that [isMatched] says. */
    private fun utf16Indices(text: String, isMatched: BooleanArray): List<Int> = buildList {
        var index = 0
        for (matched in isMatched) {
            val next = index + Character.charCount(text.codePointAt(index))
            if (matched) addAll(index until next)
            index = next
        }
    }

    private const val PART_SEPARATORS = "/.-_ "
}
