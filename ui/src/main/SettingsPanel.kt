package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.then
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import no.rosbach.pass.app.HiddenBy
import no.rosbach.pass.app.Hotkey
import no.rosbach.pass.app.HotkeyAnswer
import no.rosbach.pass.app.HotkeyStatus
import no.rosbach.pass.app.PhoneRules
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.about.COPYRIGHT
import no.rosbach.pass.app.about.LICENCE
import no.rosbach.pass.app.about.PROJECT_PAGE
import no.rosbach.pass.app.about.VERSION
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.fill.FillRules
import no.rosbach.pass.app.hotkey
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.shownName
import no.rosbach.pass.app.text.startAtLoginMessage
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.StartAtLogin
import no.rosbach.pass.ui.components.Buttons
import no.rosbach.pass.ui.components.ErrorText
import no.rosbach.pass.ui.components.ExactlyText
import no.rosbach.pass.ui.components.NoteText
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.components.PlainText
import no.rosbach.pass.ui.components.ScrollArea
import no.rosbach.pass.ui.components.TextToCopy
import no.rosbach.pass.ui.components.fingerHeight
import no.rosbach.pass.ui.components.onEnter

/** For [hotkey] and [startAtLogin], see `AppScreen`. There is no button for the licences without [onLicences]. */
@Composable
internal fun SettingsPanel(
    model: MainModel,
    guard: PinGuard,
    hotkey: HotkeyStatus?,
    startAtLogin: StartAtLogin?,
    onHealth: () -> Unit,
    onLicences: (() -> Unit)?,
    onQuit: () -> Unit,
) = ScrollArea(Modifier.fillMaxSize()) {
    val settings by model.settings.collectAsState()
    val phone = model.phone
    val isUntilForgotten = phone != null && phone.isUntilForgotten(settings)
    val canShowPin = phone != null && phone.canShowPin.collectAsState().value
    if (phone != null) {
        Title("PIN")
        UntilForgottenSwitch(isUntilForgotten) { model.save { old -> old.copy(pinUntilForgotten = it) } }
        if (isUntilForgotten && !canShowPin) {
            // Without a setting in the way, Android refused, and notifications are what it takes.
            val by = phone.hiddenBy.collectAsState().value ?: HiddenBy.NOTIFICATIONS
            val [note, button] = when (by) {
                HiddenBy.NOTIFICATIONS -> "Allow notifications" to "Allow notifications"
                HiddenBy.BATTERY -> "Allow background usage of the battery" to "Open app settings"
            }
            NoteText("$note to have the PIN remembered until you swipe it away.")
            OutlinedButton({ phone.onAllow(by) }) { Text(button) }
        }
        HorizontalDivider()
        phone.fill?.let { rules ->
            FillSettings(model, rules)
            HorizontalDivider()
        }
    }
    Title("Times")
    if (!isUntilForgotten || !canShowPin) NumberSetting(
        "Forget the PIN after", "minutes without use", settings.pinIdleMinutes, Settings.PIN_IDLE_MINUTES, guard,
    ) { model.save { old -> old.copy(pinIdleMinutes = it) } }
    NumberSetting(
        "Clear the clipboard after", "seconds", settings.clipboardSeconds, Settings.CLIPBOARD_SECONDS, guard,
    ) { model.save { old -> old.copy(clipboardSeconds = it) } }
    // Android doesn't let the app look then.
    if (phone != null) NoteText("In the background, that also clears what you have copied elsewhere since.")
    NumberSetting(
        "Sync by itself after", "minutes, when you use the app", settings.syncAfterMinutes, Settings.SYNC_AFTER_MINUTES,
        guard,
    ) { model.save { old -> old.copy(syncAfterMinutes = it) } }
    NumberSetting(
        "Warn about a key", "days before it expires", settings.expiryWarningDays, Settings.EXPIRY_WARNING_DAYS, guard,
    ) { model.save { old -> old.copy(expiryWarningDays = it) } }

    // A phone has none.
    if (phone == null) {
        HorizontalDivider()
        Title("Popup")
        if (hotkey != null) {
            HotkeySetting(settings.hotkey(hotkey.default), hotkey, guard) {
                model.save { old -> old.copy(popupHotkey = it) }
            }
        } else {
            NoteText("To open it with a key, add this to Sway's config:")
            ExactlyText("bindsym \$mod+p exec passkmp --quick")
        }
    }

    if (startAtLogin != null) {
        HorizontalDivider()
        when (startAtLogin) {
            StartAtLogin.InSwayConfig -> {
                Title("Start at login")
                NoteText("To have the app ready from login, add this to Sway's config:")
                ExactlyText("exec passkmp --background")
            }
            is StartAtLogin.Switch -> StartAtLoginSwitch(startAtLogin)
        }
    }

    HorizontalDivider()
    Title("SSH key of your YubiKey")
    val line = settings.cardIdentity?.takeIf { CardSshIdentity.parse(it) != null }
    if (line != null) {
        TextToCopy(line, "the SSH key", model.clipboard)
    } else {
        PlainText("No YubiKey has been chosen for the sync.")
        if (model.syncState != null) UseConnectedCard(model, guard)
    }

    HorizontalDivider()
    Title("Trusted keys")
    NoteText("New passwords are only encrypted to these.")
    for (key in settings.trustedKeys.sorted()) ExactlyText(Fingerprint(key).forDisplay())

    HorizontalDivider()
    Title("Entries")
    NoteText("Finds those that aren't protected against tampering, or have other problems.")
    OutlinedButton(onHealth) { Text("Store health") }

    HorizontalDivider()
    Title("About")
    PlainText("pass-kmp $VERSION")
    PlainText(COPYRIGHT)
    PlainText(LICENCE)
    TextToCopy(PROJECT_PAGE, "the address", model.clipboard)
    if (onLicences != null) OutlinedButton(onLicences) { Text("Licences") }

    HorizontalDivider()
    val isPinCached by model.pinCached.collectAsState()
    PlainText(if (isPinCached) "The PIN is remembered." else "The PIN isn't remembered.")
    Buttons {
        OutlinedButton(model::forgetPin, enabled = isPinCached) { Text("Forget PIN") }
        OutlinedButton(onQuit) { Text("Quit") }
    }
}

/** Whether this app fills in others, and what it does there without a question. */
@Composable
private fun FillSettings(model: MainModel, rules: FillRules) {
    Title("Fill passwords in other apps")
    if (rules.isOn.collectAsState().value) {
        PlainText("This is on. Tap a field for a user name or a password in another app to see your entries.")
        NoteText("To turn it off, choose another service in the settings of Android.")
    } else {
        PlainText("This is off.")
        OutlinedButton(rules.onTurnOn) { Text("Turn on") }
    }
    if (rules.hasNewChrome.collectAsState().value) {
        NoteText("In Chrome, also choose Settings › Autofill Services › Autofill using another service.")
    }
    LaunchedEffect(model) { model.lookAtFillChoices() }
    model.fillProblem?.collectAsState()?.value?.let { ErrorText(it.message()) }
    val choices = model.fillChoices?.collectAsState()?.value.orEmpty()
    if (choices.isEmpty()) return
    NoteText("These are filled in without a question, as you have chosen them:")
    for (choice in choices) key(choice) {
        val [entry, place] = choice.entry.path.forDisplay() to choice.shownName()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                PlainText(entry)
                NoteText(place)
            }
            OutlinedButton(
                onClick = { model.forgetFillChoice(choice) },
                modifier = Modifier.semantics { contentDescription = "Forget $entry for $place" },
            ) { Text("Forget") }
        }
    }
}

/** Only for a store that can be synced: the sync panel then shows how it goes, and why it fails. */
@Composable
private fun UseConnectedCard(model: MainModel, guard: PinGuard) {
    val isSyncing by model.isSyncing.collectAsState()
    if (!LocalDevice.current.hasTap) NoteText("Connect it first.")
    OutlinedButton(
        onClick = {
            guard.rest()
            model.useConnectedCard()
        },
        // It would do nothing.
        enabled = !isSyncing,
    ) { Text("Use this YubiKey") }
}

@Composable
private fun Title(text: String) = Text(
    text = text,
    modifier = Modifier.semantics { heading() },
    style = MaterialTheme.typography.titleMedium,
)

/** A switch, with its [label] on the left. */
@Composable
private fun LabelledSwitch(
    label: String,
    style: TextStyle,
    isOn: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) = Row(
    modifier = Modifier
        .fingerHeight()
        .toggleable(value = isOn, enabled = enabled, role = Role.Switch, onValueChange = onChange),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(label, Modifier.weight(1f, fill = false), style = style)
    Switch(checked = isOn, onCheckedChange = null, enabled = enabled)
}

/** Only on a phone, see [PhoneRules]. It is saved at once. */
@Composable
private fun UntilForgottenSwitch(isOn: Boolean, save: suspend (Boolean) -> Outcome<Unit, AppFileUnusable>) {
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LabelledSwitch("Remember the PIN until you forget it", MaterialTheme.typography.bodyMedium, isOn) { on ->
        scope.launch { error = (save(on) as? Outcome.Err)?.error?.message() }
    }
    error?.let { ErrorText(it) }
}

/** It shows how it really is, before and after a change, and not what was asked for. */
@Composable
private fun StartAtLoginSwitch(system: StartAtLogin.Switch) {
    var isOn by remember(system) { mutableStateOf<Boolean?>(null) }
    /** While it is read or changed. */
    var isBusy by remember(system) { mutableStateOf(true) }
    var error by remember(system) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(system) {
        isOn = system.isOn()
        isBusy = false
    }

    fun change(on: Boolean) {
        isBusy = true
        scope.launch {
            error = (system.set(on) as? Outcome.Err)?.error?.startAtLoginMessage()
            isOn = system.isOn()
            isBusy = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        LabelledSwitch(
            "Start at login", MaterialTheme.typography.titleMedium, isOn = isOn == true, enabled = !isBusy,
            onChange = ::change,
        )
        NoteText("Has the app ready from the next login, without a window.")
        if (isOn == null && !isBusy) PlainText("The app can't tell whether this is on.")
        error?.let { ErrorText(it) }
    }
}

/**
 * The hotkey for the popup, where [saved] is what the settings ask for. It is saved as [NumberSetting] does. [save]
 * gets null for the default of the system, and an empty text for none.
 */
@Composable
private fun HotkeySetting(
    saved: Hotkey?,
    status: HotkeyStatus,
    guard: PinGuard,
    save: suspend (String?) -> Outcome<Unit, AppFileUnusable>,
) {
    val savedText = saved?.toString().orEmpty()
    val text = remember(saved) { TextFieldState(savedText) }
    var error by remember(saved) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun onSave() {
        val typed = text.text.toString()
        val hotkey = Hotkey.parse(typed)
        if (hotkey == null && typed.isNotBlank()) {
            error = "That isn't a hotkey. Enter one such as ${status.default}."
            return
        }
        scope.launch {
            val outcome = save(if (hotkey == status.default) null else hotkey?.toString().orEmpty())
            error = (outcome as? Outcome.Err)?.error?.message()
            // When it is the one that was saved already, this isn't made anew.
            if (outcome is Outcome.Ok) text.setTextAndPlaceCursorAtEnd(hotkey?.toString().orEmpty())
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PlainText("Hotkey, from any program")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                state = text,
                modifier = Modifier
                    .width(240.dp)
                    .semantics { contentDescription = "Hotkey for the popup" }
                    .onEnter(::onSave),
                isError = error != null,
                inputTransformation = guard.guard.then(InputTransformation.maxLengthReject(40)),
                lineLimits = TextFieldLineLimits.SingleLine,
            )
            if (text.text.toString() != savedText) Button(::onSave) { Text("Save") }
        }
        NoteText(
            "Ctrl, alt or meta, also with shift, and then a letter, a digit, f1 to f12 or space. Meta is ⌘ or the " +
                "Windows key. Leave it empty for none.",
        )
        error?.let { ErrorText(it) }
        // Otherwise it is about the one before.
        if (saved == status.wanted) Answer(saved, status.answer)
    }
}

/** What the system says to [wanted], unless it is as it should be. */
@Composable
private fun Answer(wanted: Hotkey?, answer: HotkeyAnswer) = when (answer) {
    HotkeyAnswer.DONE -> Unit
    HotkeyAnswer.WAITING -> PlainText(
        if (wanted != null) "$wanted doesn't work yet, as the system hasn't answered."
        else "The system hasn't answered yet. The hotkey from before does nothing here, but other programs may not " +
            "get it.",
    )
    HotkeyAnswer.REFUSED -> ErrorText(
        "${wanted ?: "The hotkey"} doesn't work. Another program may have it. Choose another, or restart the app " +
            "once it is free.",
    )
}

/**
 * A number that is saved with its button or Enter, and not while it is typed. [saved] is what is saved now. What [save]
 * doesn't take stays in the field, with the reason below it.
 */
@Composable
internal fun NumberSetting(
    label: String,
    unit: String,
    saved: Int,
    range: IntRange,
    guard: PinGuard,
    save: suspend (Int) -> Outcome<Unit, AppFileUnusable>,
) {
    val text = remember(saved) { TextFieldState(saved.toString()) }
    var error by remember(saved) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun onSave() {
        val outOfRange = "Enter a number from ${range.first} to ${range.last}."
        val number = text.text.toString().trim().toIntOrNull()
        if (number == null) {
            error = outOfRange
            return
        }
        scope.launch {
            val outcome = save(number)
            // The reason that comes with the outcome has the name that the setting has in the file.
            error = (outcome as? Outcome.Err)?.error?.let { if (number in range) it.message() else outOfRange }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PlainText(label)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                state = text,
                modifier = Modifier
                    .width(96.dp)
                    .semantics { contentDescription = "$label, in $unit" }
                    .onEnter(::onSave),
                isError = error != null,
                inputTransformation = guard.guard.then(InputTransformation.maxLengthReject(6)),
                lineLimits = TextFieldLineLimits.SingleLine,
            )
            NoteText(unit, Modifier.weight(1f, fill = false))
            if (text.text.toString() != saved.toString()) Button(::onSave) { Text("Save") }
        }
        error?.let { ErrorText(it) }
    }
}
