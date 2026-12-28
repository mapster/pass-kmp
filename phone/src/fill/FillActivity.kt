package no.rosbach.pass.phone.fill

import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.service.autofill.Dataset
import android.service.autofill.Field
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.fill.AwayInSettings
import no.rosbach.pass.app.fill.FillModel
import no.rosbach.pass.app.fill.FillState
import no.rosbach.pass.app.fill.FillWish
import no.rosbach.pass.app.fill.Filled
import no.rosbach.pass.app.fill.entryFor
import no.rosbach.pass.app.fill.isAskedBy
import no.rosbach.pass.app.text.message
import no.rosbach.pass.phone.PhoneApp
import no.rosbach.pass.phone.PhoneApplication
import no.rosbach.pass.phone.ProtectedActivity
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.fill.FillScreen
import kotlin.time.Duration.Companion.seconds

/**
 * Fills in one form, after the user has taken one of the [Suggestions]: a small window over the app that has it. It
 * asks for what is needed, and gives Android the values for exactly the fields of that form.
 *
 * **Who gets them** is whoever Android says started this, [getCallingPackage], as that is where the result goes. The
 * other app has the suggestion too, and can start this with any screen it likes. So a screen that is said to be of
 * another app than that ends it. The screen is read again here, and an offer only counts if it is for the same form and
 * site. Otherwise, also when the process has ended since, the user has to search for the entry.
 *
 * When this is left without an answer, the form stays as it was, and what was asked for is stopped, see
 * [FillModel.leave]. Turning the phone isn't leaving, nor is going to turn NFC on, see [AwayInSettings].
 *
 * After the answer, a sync that is due can still use a key in the USB port, see [PhoneApp.onFilled].
 */
class FillActivity : ProtectedActivity() {
    private val phone get() = (application as PhoneApplication).phone
    private val fill: OneFill by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_DIM_BEHIND)
        window.setDimAmount(DIMMED)
        setResult(RESULT_CANCELED)
        val [structure, app] = intent.screen() ?: return finish()
        if (!isAskedBy(callingPackage, app)) return finish()
        fill.start(application as PhoneApplication, structure, app, intent.getLongExtra(NUMBER, 0))

        val _ = lifecycleScope.launch { end(fill.stage.first { it is Stage.Over }) }
        setContent {
            val stage = fill.stage.collectAsState().value
            if (stage !is Stage.Shown || phone.isQuitting.collectAsState().value) return@setContent
            CompositionLocalProvider(LocalDevice provides PHONE) {
                AppTheme(isOverOthers = true) {
                    BelowNfcNotice(phone.app.card.wanted.collectAsState().value != null) {
                        FillScreen(stage.model, stage.appName, onCancel = ::finish)
                    }
                }
            }
        }
    }

    private fun end(stage: Stage) {
        val done = (stage as? Stage.Over)?.done ?: return finish()
        setResult(
            RESULT_OK,
            Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, dataset(done))
                // Or Android would keep the values, and fill them in again without asking.
                .putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT_EPHEMERAL_DATASET, true),
        )
        phone.onFilled(keys)
        finish()
        val [wish, appName] = done.wish to done.appName
        done.filled.message(wish.target, appName, hasUsernameField = wish.form.username != null)
            ?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
    }

    /**
     * The one place where a login and a password leave the app this way. **String exposure:** Android's value for a
     * field takes nothing else, so both are strings here, and in the processes of Android and of the other app.
     */
    private fun dataset(done: Done): Dataset {
        val dataset = Dataset.Builder()
        fun set(field: AutofillId?, value: String?) {
            if (field == null || value == null) return
            dataset.setField(field, Field.Builder().setValue(AutofillValue.forText(value)).build())
        }
        set(done.wish.form.username, done.filled.username)
        set(done.wish.form.password, done.filled.password?.concatToString())
        return dataset.build()
    }

    override fun onStart() {
        // Before the app hears that a window of it can be seen, which would be another one.
        if (isInSettings) phone.awayInSettings.onBack()
        super.onStart()
        phone.onFillStarted()
    }

    override fun onStop() {
        phone.onFillStopped()
        when {
            isChangingConfigurations -> {}
            // They are about to bring the key, once NFC is on.
            isInSettings -> phone.awayInSettings.begin(fill::leave)
            else -> fill.leave()
        }
        super.onStop()
    }

    /** As in the main window. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }

    internal companion object {
        /** Finds the offer. There is nothing else about it in the intent. */
        private const val NUMBER = "number"
        private const val DIMMED = 0.5f

        fun intent(context: Context, number: Long): Intent =
            Intent(context, FillActivity::class.java).putExtra(NUMBER, number)
    }
}

/** How far a [OneFill] is. */
internal sealed interface Stage {
    data object Reading : Stage
    class Shown(val model: FillModel, val appName: String) : Stage

    /** With what to fill in, if anything. */
    class Over(val done: Done?) : Stage
}

internal class Done(val wish: FillWish<AutofillId>, val appName: String, val filled: Filled)

/** Outlives the activity when Android makes that anew, and wipes what was decrypted when it is gone for good. */
internal class OneFill : ViewModel() {
    private val mutableStage = MutableStateFlow<Stage>(Stage.Reading)
    val stage: StateFlow<Stage> = mutableStage.asStateFlow()
    private var isStarted = false
    private var running: Job? = null
    private var model: FillModel? = null

    fun start(application: PhoneApplication, structure: AssistStructure, app: String, number: Long) {
        if (isStarted) return
        isStarted = true
        running = viewModelScope.launch { mutableStage.value = Stage.Over(run(application, structure, app, number)) }
    }

    private suspend fun run(
        application: PhoneApplication,
        structure: AssistStructure,
        app: String,
        number: Long,
    ): Done? {
        if (application.isOurs(structure.activityComponent)) return null
        val phone = application.phone
        val packages = application.packageManager
        val wish = packages.readWish(structure, app) ?: return null
        // Nothing can be asked before the store is open, which takes a moment when the process is new.
        val state = withTimeoutOrNull(OPENING_TIME) { phone.state.first { it != AppState.Starting } }
        if (state !is AppState.Ready) return null
        val filling = phone.filling.value ?: return null
        val start = phone.offers.entryFor(number, wish)
        val model = FillModel(filling, wish.target, wish.form.kind, start).also { model = it }
        val appName = packages.nameOf(app)
        mutableStage.value = Stage.Shown(model, appName)
        val end = model.state.first { it is FillState.Done || it is FillState.Cancelled }
        return (end as? FillState.Done)?.let { Done(wish, appName, it.filled) }
    }

    /** That the user has gone to something else, so that nothing asks for anything any more. */
    fun leave() {
        val shown = model
        if (shown != null) return shown.leave()
        running?.cancel()
        mutableStage.value = Stage.Over(null)
    }

    override fun onCleared() {
        model?.close()
    }

    private companion object {
        val OPENING_TIME = 10.seconds
    }
}
