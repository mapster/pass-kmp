package no.rosbach.pass.app

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.files.PrivateFile
import no.rosbach.pass.core.search.Usage
import no.rosbach.pass.core.search.Use
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * How often and how recently entries were used, in [AppPaths.usage]. Can be used from several threads, but only one
 * instance may exist for a file.
 *
 * Losing this only costs the order of the search results. So a file that is missing or can't be read counts as no uses,
 * and a use that can't be saved is kept until the app stops. Neither is reported anywhere, since `app` has no log yet.
 */
class UsageFile(paths: AppPaths, private val clock: Clock = Clock.System) {
    private val file = PrivateFile(paths.usage)

    // Volatile, so that a score never waits for a use that is being saved.
    @Volatile
    private var usage: Usage = load()

    /** See [Usage.score]. */
    fun score(name: EntryName): Double = usage.score(name, clock.now())

    /** Counts a use of [name] now. Never throws, but writes a small file, so don't call it on the UI thread. */
    @Synchronized
    fun record(name: EntryName) {
        val recorded = usage.recorded(name, clock.now())
        usage = recorded
        val stored = recorded.toMap().mapValues { [_, use] -> StoredUse(use.count, use.last.toEpochMilliseconds()) }
        try {
            file.write(JSON.encodeToString(stored).encodeToByteArray())
        } catch (_: IOException) {
            // See the class: the use still counts until the app stops.
        }
    }

    private fun load(): Usage {
        val stored = try {
            val text = file.read()?.decodeToString(throwOnInvalidSequence = true) ?: return Usage.NONE
            JSON.decodeFromString<Map<String, StoredUse>>(text)
        } catch (_: IOException) {
            return Usage.NONE
        } catch (_: SerializationException) {
            return Usage.NONE
        }
        // A last use in the future, from before the clock was set back, would keep its full score until that time.
        val now = clock.now()
        return Usage.of(
            stored.mapValues { [_, use] -> Use(use.count, minOf(Instant.fromEpochMilliseconds(use.lastMillis), now)) },
        )
    }

    /** A [Use] as it is in the file, which is a map from entry paths to these. */
    @Serializable
    private class StoredUse(val count: Double, val lastMillis: Long)

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
