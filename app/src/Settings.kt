package no.rosbach.pass.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.files.PrivateFile
import no.rosbach.pass.core.generator.CharacterClass
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import java.io.IOException

/** What the user has chosen. Holds no secrets. [SettingsFile] only gives and takes numbers within the ranges here. */
@Serializable
data class Settings(
    /** The card's SSH key, as `CardSshIdentity.toLine()`. Null until a card is chosen. */
    val cardIdentity: String? = null,
    /** The primary fingerprints of the keys that new passwords may be encrypted to, as [Fingerprint.hex]. */
    val trustedKeys: Set<String> = emptySet(),
    val activeProfile: String? = null,
    val pinIdleMinutes: Int = 15,
    val clipboardSeconds: Int = 45,
    val expiryWarningDays: Int = 60,
    val syncAfterMinutes: Int = 10,
    val generator: GeneratorSettings = GeneratorSettings(),
    /** The [Hotkey] for the popup. Null is the system's default, and empty is none. Linux has none. */
    val popupHotkey: String? = null,
    /**
     * Whether the PIN is remembered until the user forgets it, and not for [pinIdleMinutes]. Null is the default of the
     * device: yes on a phone, whose notification shows it, and no on a computer. See [PhoneRules].
     */
    val pinUntilForgotten: Boolean? = null,
    /** Whether the PIN is typed with the keyboard where there is a pad for it, as a PIN with letters needs. */
    val pinKeyboard: Boolean = false,
) {
    /** What is wrong with these settings, without quoting them, or null when they can be used. */
    internal fun problem(): String? = when {
        !trustedKeys.all(::isFingerprint) -> "the setting trustedKeys has a key that isn't a fingerprint"
        !popupHotkey.isNullOrEmpty() && Hotkey.parse(popupHotkey) == null -> "the setting popupHotkey isn't a hotkey"
        else -> outOfRange("pinIdleMinutes", pinIdleMinutes, PIN_IDLE_MINUTES)
            ?: outOfRange("clipboardSeconds", clipboardSeconds, CLIPBOARD_SECONDS)
            ?: outOfRange("expiryWarningDays", expiryWarningDays, EXPIRY_WARNING_DAYS)
            ?: outOfRange("syncAfterMinutes", syncAfterMinutes, SYNC_AFTER_MINUTES)
            ?: generator.toOptions().problem()?.let { "the setting generator can't be used. $it" }
    }

    companion object {
        val PIN_IDLE_MINUTES: IntRange = 1..1440
        val CLIPBOARD_SECONDS: IntRange = 5..600
        val EXPIRY_WARNING_DAYS: IntRange = 1..365
        val SYNC_AFTER_MINUTES: IntRange = 1..1440

        private fun outOfRange(name: String, value: Int, range: IntRange): String? =
            if (value in range) null else "the setting $name must be from ${range.first} to ${range.last}"

        private fun isFingerprint(hex: String): Boolean = try {
            Fingerprint(hex).hex == hex
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}

/**
 * What the last generated password was like, as [GeneratorOptions]. For each class of characters it is how many there
 * must be at least, or null when the class isn't used.
 */
@Serializable
data class GeneratorSettings(
    val length: Int = GeneratorOptions().length,
    val lowercase: Int? = 1,
    val uppercase: Int? = 1,
    val digits: Int? = 1,
    val symbols: Int? = 1,
    val symbolCharacters: String = GeneratorOptions().symbols,
) {
    fun toOptions(): GeneratorOptions {
        val minimums = CharacterClass.entries.mapNotNull { characterClass ->
            minimumOf(characterClass)?.let { characterClass to it }
        }
        return GeneratorOptions(length, minimums.toMap(), symbolCharacters)
    }

    private fun minimumOf(characterClass: CharacterClass): Int? = when (characterClass) {
        CharacterClass.LOWERCASE -> lowercase
        CharacterClass.UPPERCASE -> uppercase
        CharacterClass.DIGITS -> digits
        CharacterClass.SYMBOLS -> symbols
    }

    companion object {
        fun of(options: GeneratorOptions): GeneratorSettings = GeneratorSettings(
            options.length,
            options.minimums[CharacterClass.LOWERCASE],
            options.minimums[CharacterClass.UPPERCASE],
            options.minimums[CharacterClass.DIGITS],
            options.minimums[CharacterClass.SYMBOLS],
            options.symbols,
        )
    }
}

/**
 * The [Settings] on disk, in [AppPaths.settings]. Can be used from several threads, but only one instance may exist for
 * a file, or they undo each other's updates.
 *
 * A damaged file is an error and is never replaced by the defaults, since it holds the keys the user trusts. A missing
 * one gives the defaults. Settings this version doesn't know are ignored, and are gone after the next [update].
 */
class SettingsFile private constructor(private val file: PrivateFile, initial: Settings) {
    private val state = MutableStateFlow(initial)

    /** What is on disk, or the defaults until something is. */
    val current: StateFlow<Settings> = state.asStateFlow()

    /**
     * Saves the result of [change], which gets the current settings and is called once. When the result has a number
     * out of range or a malformed key, or can't be written, the settings stay as they are. Waits for the disk, so don't
     * call this on the UI thread.
     */
    @Synchronized
    fun update(change: (Settings) -> Settings): Outcome<Unit, AppFileUnusable> {
        val changed = change(state.value)
        changed.problem()?.let { return unusable(file, it).err() }
        io(file) { file.write(JSON.encodeToString(changed).encodeToByteArray()) }.ifError { return it.err() }
        state.value = changed
        return Unit.ok()
    }

    companion object {
        private val JSON = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }

        /** Reads the settings. Creates nothing. */
        fun open(paths: AppPaths): Outcome<SettingsFile, AppFileUnusable> {
            val file = PrivateFile(paths.settings)
            // Text that isn't UTF-8 is an IOException too.
            val text = io(file) { file.read()?.decodeToString(throwOnInvalidSequence = true) }
                .ifError { return it.err() }
                ?: return SettingsFile(file, Settings()).ok()
            val settings = try {
                JSON.decodeFromString<Settings>(text)
            } catch (_: SerializationException) {
                // Its message quotes the file.
                return unusable(file, "not valid settings").err()
            }
            settings.problem()?.let { return unusable(file, it).err() }
            return SettingsFile(file, settings).ok()
        }

        private fun unusable(file: PrivateFile, detail: String) = AppFileUnusable(file.path.toString(), detail)

        private inline fun <T> io(file: PrivateFile, block: () -> T): Outcome<T, AppFileUnusable> = try {
            block().ok()
        } catch (e: IOException) {
            unusable(file, listOfNotNull(e::class.simpleName, e.message).joinToString(": ")).err()
        }
    }
}
