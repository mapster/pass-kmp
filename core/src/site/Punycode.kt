package no.rosbach.pass.core.site

/**
 * The encoding of the labels that start with `xn--`, without that prefix. This is RFC 3492 with its own names.
 *
 * `java.net.IDN` isn't used, as it follows the rules from 2003: it makes `strasse` of `straße`, which is another site
 * in browsers.
 */
internal object Punycode {
    private const val BASE = 36
    private const val T_MIN = 1
    private const val T_MAX = 26
    private const val SKEW = 38
    private const val DAMP = 700
    private const val INITIAL_BIAS = 72
    private const val INITIAL_N = 0x80
    private const val DELIMITER = '-'
    private const val DIGITS = "abcdefghijklmnopqrstuvwxyz0123456789"

    /** Only for a label that isn't much longer than one can be, or the numbers in here get too large. */
    fun encode(text: String): String {
        val input = text.codePoints().toArray()
        val output = StringBuilder()
        input.filter { it < INITIAL_N }.forEach { output.append(it.toChar()) }
        val basic = output.length
        var handled = basic
        if (basic > 0) output.append(DELIMITER)
        var n = INITIAL_N
        var delta = 0
        var bias = INITIAL_BIAS
        while (handled < input.size) {
            val next = input.filter { it >= n }.min()
            delta += (next - n) * (handled + 1)
            n = next
            for (codePoint in input) {
                if (codePoint < n) delta++
                if (codePoint != n) continue
                output.appendNumber(delta, bias)
                bias = adapt(delta, handled + 1, isFirst = handled == basic)
                delta = 0
                handled++
            }
            delta++
            n++
        }
        return output.toString()
    }

    private fun StringBuilder.appendNumber(number: Int, bias: Int) {
        var left = number
        var k = BASE
        while (true) {
            val threshold = threshold(k, bias)
            if (left < threshold) break
            append(DIGITS[threshold + (left - threshold) % (BASE - threshold)])
            left = (left - threshold) / (BASE - threshold)
            k += BASE
        }
        append(DIGITS[left])
    }

    /** The text that [encoded] stands for, or null when it stands for none. It must be in lower case. */
    fun decode(encoded: String): String? {
        val basic = encoded.lastIndexOf(DELIMITER).coerceAtLeast(0)
        val output = encoded.take(basic).map { it.code }.toMutableList()
        var position = if (basic > 0) basic + 1 else 0
        var n = INITIAL_N
        var i = 0
        var bias = INITIAL_BIAS
        while (position < encoded.length) {
            var number = i.toLong()
            var weight = 1L
            var k = BASE
            while (true) {
                val digit = encoded.getOrNull(position++)?.let(DIGITS::indexOf) ?: return null
                if (digit < 0) return null
                number += digit * weight
                if (number > Int.MAX_VALUE) return null
                val threshold = threshold(k, bias)
                if (digit < threshold) break
                weight *= BASE - threshold
                if (weight > Int.MAX_VALUE) return null
                k += BASE
            }
            val size = output.size + 1
            bias = adapt(number.toInt() - i, size, isFirst = i == 0)
            val codePoint = n + number / size
            if (codePoint > Character.MAX_CODE_POINT) return null
            n = codePoint.toInt()
            i = (number % size).toInt()
            output.add(i++, n)
        }
        return buildString { output.forEach(::appendCodePoint) }
    }

    private fun threshold(k: Int, bias: Int): Int = (k - bias).coerceIn(T_MIN, T_MAX)

    private fun adapt(delta: Int, size: Int, isFirst: Boolean): Int {
        var left = if (isFirst) delta / DAMP else delta / 2
        left += left / size
        var k = 0
        while (left > (BASE - T_MIN) * T_MAX / 2) {
            left /= BASE - T_MIN
            k += BASE
        }
        return k + (BASE - T_MIN + 1) * left / (left + SKEW)
    }
}
