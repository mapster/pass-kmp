package no.rosbach.pass.core

import no.rosbach.pass.core.errors.InvalidEntryName
import no.rosbach.pass.core.errors.NameTooSimilar
import java.text.Normalizer

/**
 * The name that a user means by [text]: without spaces around each part, and as NFC, whichever form the keyboard or
 * another app gave. A folder in [existing] keeps the form that it is stored in, so that an entry can be added to it.
 * The case is left as typed.
 */
fun EntryName.Companion.fromInput(text: String, existing: List<EntryName>): Outcome<EntryName, InvalidEntryName> {
    // Only spaces, and not line breaks or tabs: a name with one of those is refused.
    val parts = text.split('/').map { part -> part.trim { it.category == CharCategory.SPACE_SEPARATOR }.toNfc() }
    val typed = parse(parts.joinToString("/")).ifError { return it.err() }

    val stored = existing.flatMapTo(HashSet()) { it.folders() }.groupBy { it.toNfc() }
    var folder: String? = null
    for (part in typed.segments.dropLast(1)) {
        val path = folder.child(part)
        val forms = stored[path.toNfc()].orEmpty().filter { it.substringBeforeLast('/', "") == folder.orEmpty() }
        folder = if (path in forms) path else forms.minOrNull() ?: path
    }
    return parse(folder.child(typed.leaf))
}

private fun String?.child(name: String): String = if (this == null) name else "$this/$name"

/**
 * Why some system can't have a file with this name, or null: `<>:"|?*`, a part that ends with a dot or space, `CON` and
 * the like. The other devices of a store may have such a system, also when this one doesn't. It is part of a sentence,
 * without a full stop.
 */
fun EntryName.portabilityProblem(): String? = segments.firstNotNullOfOrNull { part ->
    val forbidden = part.find { it in "<>:\"|?*" }
    // Windows doesn't look at what comes after the first dot, nor at spaces before it.
    val device = part.substringBefore('.').trimEnd(' ')
    when {
        forbidden != null -> "Windows doesn't allow '$forbidden' in a name"
        part.endsWith('.') || part.endsWith(' ') -> "Windows doesn't allow a dot or a space at the end of a name"
        DEVICE.matches(device) -> "Windows keeps the name $device for itself"
        else -> null
    }
}

/** Windows takes the superscript digits for the ordinary ones. */
private val DEVICE =
    Regex("con|prn|aux|nul|conin\\$|conout\\$|(com|lpt)[1-9\u00B9\u00B2\u00B3]", RegexOption.IGNORE_CASE)

/**
 * What in [existing] some system would take for the same as this name, or for the same as a folder that it is in, or
 * null. What is spelled exactly the same doesn't count.
 */
internal fun EntryName.findSimilar(existing: List<EntryName>): NameTooSimilar? {
    val onDisk = existing.flatMapTo(LinkedHashSet()) { it.places() }
    val byKey = onDisk.associateBy { it.path.similarityKey() }
    for (place in places()) {
        if (place in onDisk) continue
        byKey[place.path.similarityKey()]?.let { return NameTooSimilar(place.shown, it.shown) }
    }
    return null
}

/** A file or folder in the store, and what to call it. */
private data class Place(val path: String, val shown: String)

/** The folders that the entry is in, from the outermost, and then its file. */
private fun EntryName.places(): List<Place> = folders().map { Place(it, it) } + Place(path + ENTRY_SUFFIX, path)

private fun EntryName.folders(): List<String> =
    path.indices.filter { path[it] == '/' }.map { path.substring(0, it) }

/** Systems don't agree on every letter. This rather takes two names for the same than misses one that is. */
private fun String.similarityKey(): String = toNfc().uppercase().lowercase().toNfc()

private fun String.toNfc(): String = Normalizer.normalize(this, Normalizer.Form.NFC)
