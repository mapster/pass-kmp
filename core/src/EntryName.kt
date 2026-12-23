package no.rosbach.pass.core

import no.rosbach.pass.core.errors.InvalidEntryName
import kotlin.jvm.JvmInline

/**
 * A validated store-relative entry name such as `personal/example.com`, without the `.gpg` suffix. Segments are
 * separated by `/`, are non-empty, and never start with `.` (dot-leading names are reserved for store metadata
 * such as `.git`, `.gpg-id` and `.passkmp`, and this also rules out `.` and `..`). Segments also never contain
 * `\` (a path separator on Windows), control characters or line separators, so a name is always on one line. Anything
 * else, including `:`, is allowed; a name that a particular filesystem can't represent is a store error, not a name
 * error. Text-direction characters are allowed too, so take care when showing a name.
 */
@JvmInline
value class EntryName private constructor(val path: String) : Comparable<EntryName> {
    val segments: List<String> get() = path.split(SEPARATOR)

    val leaf: String get() = path.substringAfterLast(SEPARATOR)

    /** The containing directory, `a/b` for `a/b/c`; `null` for a name at the store root. */
    val parent: String? get() = if (SEPARATOR in path) path.substringBeforeLast(SEPARATOR) else null

    /** Case-insensitive, with a case-sensitive tiebreak so the order is total and stable. */
    override fun compareTo(other: EntryName): Int {
        val ignoringCase = path.compareTo(other.path, ignoreCase = true)
        return if (ignoringCase != 0) ignoringCase else path.compareTo(other.path)
    }

    override fun toString(): String = path

    companion object {
        private const val SEPARATOR = '/'

        /** Those that aren't control characters. */
        private const val LINE_SEPARATORS = "\u2028\u2029"

        fun parse(path: String): Outcome<EntryName, InvalidEntryName> {
            if (path.isEmpty()) return InvalidEntryName(path, "name is empty").err()
            // First, since the other reasons quote the name.
            if (path.any { it.isISOControl() || it in LINE_SEPARATORS }) {
                return InvalidEntryName(path, "name contains a control character or a line separator").err()
            }
            if (path.startsWith(SEPARATOR)) return InvalidEntryName(path, "name starts with '/'").err()
            if (path.endsWith(SEPARATOR)) return InvalidEntryName(path, "name ends with '/'").err()
            for (segment in path.split(SEPARATOR)) {
                if (segment.isEmpty()) return InvalidEntryName(path, "name contains an empty segment").err()
                if (segment.startsWith('.')) {
                    return InvalidEntryName(path, "segment '$segment' starts with '.'").err()
                }
                if ('\\' in segment) return InvalidEntryName(path, "segment '$segment' contains '\\'").err()
            }
            return EntryName(path).ok()
        }
    }
}
