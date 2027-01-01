package no.rosbach.pass

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.Appender
import ch.qos.logback.core.AppenderBase
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.encoding.Base64
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes

/** [text] as it could end up in a file or a log: the name of each form, and its bytes. */
internal fun formsOf(text: String): Map<String, ByteArray> {
    val bytes = text.encodeToByteArray()
    val hex = bytes.toHexString()
    val forms = mutableMapOf(
        "UTF-8" to bytes,
        "UTF-16LE" to text.toByteArray(Charsets.UTF_16LE),
        "UTF-16BE" to text.toByteArray(Charsets.UTF_16BE),
        "hex" to hex.encodeToByteArray(),
        "upper-case hex" to hex.uppercase().encodeToByteArray(),
        "an array" to bytes.joinToString(", ").encodeToByteArray(),
    )
    // What it looks like in Base64 depends on how many bytes come before it. The characters that also depend on what
    // those are, and on what follows, are left out.
    for (before in 0..2) {
        val encoded = Base64.encode(ByteArray(before) + bytes)
        val whole = encoded.substring(if (before == 0) 0 else before + 1, (before + bytes.size) * 8 / 6)
        forms["Base64 after $before bytes"] = whole.encodeToByteArray()
        forms["URL-safe Base64 after $before bytes"] = whole.replace('+', '-').replace('/', '_').encodeToByteArray()
    }
    return forms
}

/** Which of [secrets] are in [bytes], and in what form. */
internal fun findSecrets(secrets: List<String>, bytes: ByteArray): List<String> {
    // Every byte is one character here.
    val haystack = bytes.toString(Charsets.ISO_8859_1)
    return secrets.flatMap { secret ->
        formsOf(secret).filterValues { it.toString(Charsets.ISO_8859_1) in haystack }.keys.map { "$secret as $it" }
    }
}

/** The first lines of a log that have one of [secrets] as it is, to tell where it comes from. */
internal fun linesWith(secrets: List<String>, log: ByteArray): List<String> =
    log.decodeToString().lineSequence().filter { line -> secrets.any { it in line } }.take(3).toList()

/** Which of [secrets] are in a file below [directory], or in the name of one, and where. */
internal fun findSecrets(secrets: List<String>, directory: Path): List<String> {
    val files = Files.walk(directory).use { paths -> paths.toList() }
    return files.flatMap { file ->
        val name = directory.relativize(file).toString()
        val inside = if (file.isRegularFile()) findSecrets(secrets, file.readBytes()) else emptyList()
        (findSecrets(secrets, name.encodeToByteArray()) + inside).map { "$name: $it" }
    }
}

/**
 * Everything that is logged by anyone from DEBUG, with stack traces, and what is printed, from when this is made until
 * it is closed. None of it is printed meanwhile.
 */
internal class LogRecorder : AutoCloseable {
    private val recorded = ByteArrayOutputStream()
    private val out = System.out
    private val err = System.err
    private val context = LoggerFactory.getILoggerFactory() as LoggerContext
    private val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
    private val levels = context.loggerList.filter { it.level != null }.associateWith { it.level }
    private val printing: Appender<ILoggingEvent>? = root.getAppender("STDERR")
    private val appender = object : AppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
            val trace = event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
            val line = "${event.level} ${event.threadName} ${event.loggerName} ${event.formattedMessage}\n$trace"
            recorded.writeBytes(line.encodeToByteArray())
        }
    }

    init {
        for (logger in levels.keys) logger.level = Level.DEBUG
        appender.context = context
        appender.start()
        printing?.let(root::detachAppender)
        root.addAppender(appender)
        System.setOut(PrintStream(recorded, true))
        System.setErr(PrintStream(recorded, true))
    }

    val bytes: ByteArray get() = recorded.toByteArray()

    override fun close() {
        System.setOut(out)
        System.setErr(err)
        root.detachAppender(appender)
        printing?.let(root::addAppender)
        for ([logger, level] in levels) logger.level = level
    }
}
