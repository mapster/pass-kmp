package no.rosbach.pass

/**
 * What kind of failure this is, and where it happened. For the log, instead of the message, which may quote what the
 * code was working on, such as the content of an entry.
 */
internal fun Throwable.withoutMessage(): String {
    val causes = generateSequence(this) { it.cause }.take(5).joinToString(", caused by ") { it.javaClass.name }
    return causes + stackTrace.take(8).joinToString("") { ", at $it" }
}
