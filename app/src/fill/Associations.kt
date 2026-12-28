package no.rosbach.pass.app.fill

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.files.PrivateFile
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.site.normalizedHost
import java.io.IOException

/** That [entry] is filled in for the site [host], the app [app], or the one in the other, without a question. */
data class RememberedChoice(val host: String?, val app: AppId?, val entry: EntryName)

/**
 * Which entries the user has chosen for a site or an app, in [AppPaths.associations]. They stay on this device. Can be
 * used from several threads, but only one instance may exist for a file. Everything here can wait for the disk, so
 * don't call it on the UI thread.
 *
 * What is remembered is filled in without a question, so it is for exactly what the user was asked about:
 *
 * - a site by its host, whichever trusted browser shows it. Whether the page is encrypted isn't part of it, so that
 *   must be asked about each time;
 * - an app by its name and certificate, and never when the certificate is [AppId.UNKNOWN];
 * - a site that an app claims to show by all three.
 *
 * Losing this only means that the user is asked again. So a damaged file gives nothing, [problem] tells about it, and
 * the next choice starts over. A file that can't be read just now is never replaced. A rename or a deletion that can't
 * be saved is saved with the next call that can, unless the app ends before that.
 */
class Associations(paths: AppPaths) {
    private val file = PrivateFile(paths.associations)

    /** The latest choice first. Null until the file has been read, which is tried again each time. */
    private var chosen: Map<Asker, List<EntryName>>? = null

    /** Renames and deletions that aren't in [chosen] yet, as the file couldn't be read. In the order they were made. */
    private val waiting = mutableListOf<(Asker, List<EntryName>) -> List<EntryName>>()

    /** Whether [chosen] has a rename or a deletion that the file doesn't have. */
    private var isUnsaved = false

    private val mutableProblem = MutableStateFlow<AppFileUnusable?>(null)

    /** What is wrong with the file, as of the last call here, or null. */
    val problem: StateFlow<AppFileUnusable?> = mutableProblem.asStateFlow()
    private val mutableChoices = MutableStateFlow<List<RememberedChoice>>(emptyList())

    /** All that is remembered, for the user to look at, by site and app. Empty until a call here has read the file. */
    val choices: StateFlow<List<RememberedChoice>> = mutableChoices.asStateFlow()

    /** Reads the file, if that wasn't done yet, so that [choices] and [problem] are what there is. */
    @Synchronized
    fun look() {
        val _ = load()
    }

    /** Whether [remember] does anything for [target]. Can be called on any thread. */
    fun canRemember(target: FillTarget): Boolean = askerOf(target) != null

    /** The entries that were chosen for [target], the latest first. Some may be gone from the store by now. */
    @Synchronized
    fun of(target: FillTarget): List<EntryName> {
        val asker = askerOf(target) ?: return emptyList()
        return load().ifError { return emptyList() }[asker].orEmpty()
    }

    /**
     * Fills in [entry] for [target] without asking from now on. After an error, that isn't so. For an app whose
     * certificate isn't known this does nothing, and the user is asked each time.
     */
    @Synchronized
    fun remember(target: FillTarget, entry: EntryName): Outcome<Unit, AppFileUnusable> {
        val asker = askerOf(target) ?: return Unit.ok()
        val before = load().ifError { return it.err() }
        val after = before + (asker to listOf(entry) + (before[asker].orEmpty() - entry))
        save(after).ifError { return it.err() }
        chose(after)
        return Unit.ok()
    }

    /**
     * [entry] was deleted, or the user doesn't want it to be filled in without a question any more. If that can't be
     * saved yet, it is so all the same, and [problem] says why until it is saved.
     */
    @Synchronized
    fun forget(entry: EntryName): Unit = change { _, entries -> entries - entry }

    /** The same for one site or app, and not for the others that [choice] isn't about. */
    @Synchronized
    fun forget(choice: RememberedChoice): Unit = change { asker, entries ->
        if (asker == Asker(choice.app, choice.host)) entries - choice.entry else entries
    }

    /** [from] is now called [to]. What was remembered for another entry with that name, which is gone, is forgotten. */
    @Synchronized
    fun renamed(from: EntryName, to: EntryName): Unit =
        change { _, entries -> (entries - to).map { if (it == from) to else it } }

    private fun change(change: (Asker, List<EntryName>) -> List<EntryName>) {
        waiting += change
        // When it can't be read, `problem` says so, and the next one that can makes the change.
        val _ = load()
    }

    /** What is chosen, with all renames and deletions. Tries to save those that aren't yet. */
    private fun load(): Outcome<Map<Asker, List<EntryName>>, AppFileUnusable> {
        val before = chosen ?: read().ifError { return it.err() }
        val after = waiting.fold(before) { choices, change ->
            choices.mapValues { [asker, entries] -> change(asker, entries) }.filterValues { it.isNotEmpty() }
        }
        waiting.clear()
        chose(after)
        if (after != before) isUnsaved = true
        if (isUnsaved) {
            // When it can't be saved, `problem` says so.
            val _ = save(after)
        }
        return after.ok()
    }

    private fun chose(now: Map<Asker, List<EntryName>>) {
        chosen = now
        mutableChoices.value = now.flatMap { [asker, entries] ->
            entries.map { RememberedChoice(asker.host, asker.app, it) }
        }.sortedWith(compareBy({ it.host == null }, { it.host }, { it.app?.packageName }))
    }

    private fun read(): Outcome<Map<Asker, List<EntryName>>, AppFileUnusable> {
        val content = io { file.read() }.ifError { return it.err() }
        val parsed = if (content == null) emptyMap() else parse(content)
        mutableProblem.value = if (parsed == null) unusable("not valid choices") else null
        return parsed.orEmpty().ok()
    }

    private fun save(choices: Map<Asker, List<EntryName>>): Outcome<Unit, AppFileUnusable> {
        val stored = choices.map { [asker, entries] ->
            StoredChoice(asker.app?.packageName, asker.app?.certificate, asker.host, entries.map { it.path })
        }
        io { file.write(JSON.encodeToString(stored).encodeToByteArray()) }.ifError { return it.err() }
        mutableProblem.value = null
        isUnsaved = false
        return Unit.ok()
    }

    /** Null when any of it isn't what [save] writes. */
    private fun parse(content: ByteArray): Map<Asker, List<EntryName>>? {
        val stored = try {
            JSON.decodeFromString<List<StoredChoice>>(content.decodeToString(throwOnInvalidSequence = true))
        } catch (_: SerializationException) {
            // Its message quotes the file.
            return null
        } catch (_: CharacterCodingException) {
            return null
        }
        return stored.associate { choice ->
            val entries = choice.entries.map { path -> EntryName.parse(path).ifError { return null } }
            (choice.asker() ?: return null) to entries
        }
    }

    private inline fun <T> io(block: () -> T): Outcome<T, AppFileUnusable> = try {
        block().ok()
    } catch (e: IOException) {
        unusable(listOfNotNull(e::class.simpleName, e.message).joinToString(": "))
            .also { mutableProblem.value = it }.err()
    }

    private fun unusable(detail: String) = AppFileUnusable(file.path.toString(), detail)

    /** What the choices are kept for: at least one of the two. */
    private data class Asker(val app: AppId?, val host: String?)

    private fun askerOf(target: FillTarget): Asker? = when (target) {
        is FillTarget.Website -> Asker(app = null, target.host)
        is FillTarget.App -> Asker(target.id, host = null)
        is FillTarget.Claimed -> Asker(target.id, target.host)
    }.takeUnless { it.app?.certificate == AppId.UNKNOWN }

    /** An [Asker] and its entries as they are in the file, which is a list of these. */
    @Serializable
    private class StoredChoice(
        val packageName: String? = null,
        val certificate: String? = null,
        val host: String? = null,
        val entries: List<String>,
    ) {
        fun asker(): Asker? {
            if (host != null && normalizedHost(host) != host) return null
            if (packageName == null && certificate == null) return host?.let { Asker(app = null, it) }
            if (packageName == null || certificate.isNullOrEmpty()) return null
            val app = try {
                AppId(packageName, certificate)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return Asker(app, host)
        }
    }

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
