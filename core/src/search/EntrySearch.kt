package no.rosbach.pass.core.search

import no.rosbach.pass.core.EntryName
import java.text.Normalizer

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
     * Words are separated by spaces. Case is ignored, and so is whether an `å` is one character or an `a` and a ring:
     * the name and the query are compared as NFC. A word matches best when it starts a part of the name (at the
     * start, or after `/`, `.`, `-`, `_` or a space), then somewhere in it, then with its letters there in order. An
     * entry ranks by its worst word, then by [score] (highest first), then by the shorter path, then by name. For an
     * empty query, the length of the path doesn't count.
     *
     * When a word is in several places, the first one of the best kind is the match. [score] is called once per match.
     */
    fun search(query: String, entries: List<EntryName>, score: (EntryName) -> Double): List<SearchHit> {
        val words = query.toNfc().split(' ').filter { it.isNotEmpty() }.map(::foldedCodePoints)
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
        // Nearly all names are NFC already.
        val parts = if (Normalizer.isNormalized(name.path, Normalizer.Form.NFC)) null else nfcParts(name.path)
        val text = foldedCodePoints(parts?.joinToString("") { it.nfc } ?: name.path)
        val isMatched = BooleanArray(text.size)
        val worst = words.maxOf { word -> matchWord(text, word, isMatched) ?: return null }
        val matched = if (parts == null) utf16Indices(name.path, isMatched) else storedIndices(parts, isMatched)
        return Candidate(SearchHit(name, matched), worst, score(name))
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

    private fun String.toNfc(): String = Normalizer.normalize(this, Normalizer.Form.NFC)

    /** A piece of a name as it is [stored], and the same as [nfc]. */
    private class NfcPart(val stored: String, val nfc: String)

    /** [text] in the smallest pieces that can be normalized one by one, usually a letter with its marks. */
    private fun nfcParts(text: String): List<NfcPart> = buildList {
        var start = 0
        while (start < text.length) {
            var end = start + Character.charCount(text.codePointAt(start))
            while (end < text.length) {
                val next = text.codePointAt(end)
                if (!changesWith(text, start, end, next)) break
                end += Character.charCount(next)
            }
            val stored = text.substring(start, end)
            add(NfcPart(stored, stored.toNfc()))
            start = end
        }
    }

    /** Whether [next] is normalized together with what is before it in [text], from [start] until [end]. */
    private fun changesWith(text: String, start: Int, end: Int, next: Int): Boolean {
        if (next < FIRST_MARK) return false
        when (Character.getType(next).toByte()) {
            Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> return true
        }
        // The parts of a Hangul letter aren't marks.
        val before = text.substring(start, end)
        val added = String(Character.toChars(next))
        return (before + added).toNfc() != before.toNfc() + added.toNfc()
    }

    /** As [utf16Indices], for a name of [parts]. A part that isn't NFC is matched whole. */
    private fun storedIndices(parts: List<NfcPart>, isMatched: BooleanArray): List<Int> = buildList {
        var codePoint = 0
        var index = 0
        for (part in parts) {
            val count = part.nfc.codePointCount(0, part.nfc.length)
            val matched = isMatched.copyOfRange(codePoint, codePoint + count)
            if (part.stored == part.nfc) {
                utf16Indices(part.stored, matched).mapTo(this) { index + it }
            } else if (matched.any { it }) {
                addAll(index until index + part.stored.length)
            }
            codePoint += count
            index += part.stored.length
        }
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

    /** No character before this one is normalized together with the one before it. */
    private const val FIRST_MARK = 0x300
}
