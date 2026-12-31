package no.rosbach.pass.app.about

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What an app contains from others, and the texts of the licences for that. `scripts/licences.py` makes the file, from
 * `packaging/licences`.
 */
@Serializable
data class Licences(val components: List<LicensedComponent>, val texts: List<LicenceText>) {
    companion object {
        /** Reads the resource [path] of the app that [owner] is in. Not on the main thread. */
        fun read(owner: Class<*>, path: String): Licences {
            val file = checkNotNull(owner.getResourceAsStream(path)) { "The app doesn't have $path" }
            return Json.decodeFromString(file.use { it.readBytes() }.decodeToString())
        }
    }
}

/**
 * Something by others. [copyright] has its lines without "Copyright" or "©". [licence] names one or more licences, with
 * " and " between them. The text of each is in [texts][Licences.texts] by that name, or [note] says where it is.
 */
@Serializable
data class LicensedComponent(
    val name: String,
    val licence: String,
    val copyright: List<String>,
    val source: String,
    val note: String? = null,
)

@Serializable
data class LicenceText(val name: String, val paragraphs: List<String>)
