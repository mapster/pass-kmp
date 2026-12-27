package no.rosbach.pass.core.site

/**
 * Mozilla's Public Suffix List: the ends of host names under which anyone can get a name, such as `co.uk` and
 * `github.io`. What is under one of them belongs to different people.
 *
 * [parse] skips comments; the file keeps its licence notice. The private part of the list, with `github.io` and the
 * like, counts as much as the other.
 */
class PublicSuffixes private constructor(
    private val suffixes: Set<String>,
    /** `ck` for the rule `*.ck`. */
    private val wildcards: Set<String>,
    /** `www.ck` for the rule `!www.ck`. */
    private val exceptions: Set<String>,
) {
    /**
     * The part of [host] that someone has registered: `example.co.uk` for `www.example.co.uk`, as [normalizedHost]
     * gives it. Hosts with the same one belong together.
     *
     * Null means that only the exact host matches. That is so for a public suffix, an address, a name without a dot,
     * and what is no host at all.
     *
     * As the list says, a top-level domain that it doesn't have counts as a suffix. But it may have others under it
     * that nobody knows of, or be made up by a network at home. So ask [isListed] too, before trusting this with a
     * password.
     */
    fun registrable(host: String): String? {
        val labels = labelsOf(host) ?: return null
        val suffix = listedSuffix(labels) ?: 1
        return if (labels.size > suffix) labels.takeLast(suffix + 1).joinToString(".") else null
    }

    /**
     * Whether the list says where the public suffix of [host] is. A public suffix itself is listed too, unless there is
     * only a wildcard under it: `ck` isn't, with the rule `*.ck`.
     */
    fun isListed(host: String): Boolean = labelsOf(host)?.let(::listedSuffix) != null

    private fun labelsOf(host: String): List<String>? =
        normalizedHost(host)?.takeUnless(::isIpAddress)?.split('.')

    /** How many of the last [labels] are the public suffix, or null when no rule is about them. */
    private fun listedSuffix(labels: List<String>): Int? {
        val sizes = labels.size downTo 1
        fun end(size: Int) = labels.takeLast(size).joinToString(".")
        sizes.firstOrNull { end(it) in exceptions }?.let { return it - 1 }
        // The longest rule counts.
        return sizes.firstOrNull { end(it) in suffixes || it > 1 && end(it - 1) in wildcards }
    }

    companion object {
        /**
         * Reads the list. Throws [IllegalArgumentException] for a rule that it doesn't understand, as the sites under
         * that would be taken for one. For the same reason, [lines] must be all of the list: this can't tell.
         */
        fun parse(lines: Sequence<String>): PublicSuffixes {
            val suffixes = HashSet<String>()
            val wildcards = HashSet<String>()
            val exceptions = HashSet<String>()
            for (line in lines) {
                val rule = line.trim().takeWhile { !it.isWhitespace() }
                if (rule.isEmpty() || rule.startsWith("//")) continue
                val [set, name] = when {
                    rule.startsWith("!") -> exceptions to rule.drop(1)
                    rule.startsWith("*.") -> wildcards to rule.drop(2)
                    else -> suffixes to rule
                }
                val host = normalizedHost(name)
                require(host != null && !isIpAddress(host)) { "Not a rule for public suffixes: $rule" }
                set += host
            }
            return PublicSuffixes(suffixes, wildcards, exceptions)
        }
    }
}
