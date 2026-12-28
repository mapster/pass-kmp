package no.rosbach.pass.phone.fill

import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.autofill.Dataset
import android.service.autofill.Field
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.Toast
import androidx.activity.viewModels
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
import no.rosbach.pass.app.fill.FillModel
import no.rosbach.pass.app.fill.FillState
import no.rosbach.pass.app.fill.FillWish
import no.rosbach.pass.app.fill.Filled
import no.rosbach.pass.app.fill.FilledValue
import no.rosbach.pass.app.fill.Filling
import no.rosbach.pass.app.fill.FormKind
import no.rosbach.pass.app.fill.NewLogin
import no.rosbach.pass.app.fill.entryFor
import no.rosbach.pass.app.fill.isAskedBy
import no.rosbach.pass.app.fill.isNewFor
import no.rosbach.pass.app.fill.placesFor
import no.rosbach.pass.app.text.message
import no.rosbach.pass.app.text.savedMessage
import no.rosbach.pass.phone.PhoneApp
import no.rosbach.pass.phone.PhoneApplication
import no.rosbach.pass.ui.fill.FillScreen
import no.rosbach.pass.ui.fill.NewLoginScreen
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
 * For a new password, it shows a [NewLogin], and that is only filled in once it is saved.
 *
 * When this is left without an answer, the form stays as it was, and what was asked for is stopped, see
 * [FillModel.leave].
 *
 * After the answer, a sync that is due can still use a key in the USB port, see [PhoneApp.onFilled].
 */
class FillActivity : SheetActivity() {
    private val fill: OneFill by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val [structure, app] = intent.screen() ?: return finish()
        if (!isAskedBy(callingPackage, app)) return finish()
        fill.start(application as PhoneApplication, structure, app, intent.getLongExtra(NUMBER, 0))

        val _ = lifecycleScope.launch { end(fill.stage.first { it is Stage.Over }) }
        showContent {
            when (val stage = fill.stage.collectAsState().value) {
                is Stage.Shown -> FillScreen(stage.model, stage.appName, onCancel = ::finish)
                is Stage.New -> NewLoginScreen(
                    stage.login, stage.appName, isFilling = true, stage.hasUsernameField,
                    stage.hasOldPasswordField, onDiscard = stage.login::close,
                )
                Stage.Reading, is Stage.Over -> {}
            }
        }
    }

    override fun leave() = fill.leave()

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
        val [wish, filled] = done.wish to done.filled
        val message = if (filled.isNew) filled.savedMessage()
        else filled.message(wish.target, done.appName, hasUsernameField = wish.form.username != null)
        message?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
    }

    /**
     * The one place where a login and a password leave the app this way. **String exposure:** Android's value for a
     * field takes nothing else, so both are strings here, and in the processes of Android and of the other app.
     */
    private fun dataset(done: Done): Dataset {
        val dataset = Dataset.Builder()
        for ([field, value] in done.wish.form.placesFor(done.filled)) {
            val text = when (value) {
                FilledValue.USERNAME -> done.filled.username
                FilledValue.PASSWORD -> done.filled.password?.concatToString()
                FilledValue.OLD_PASSWORD -> done.filled.oldPassword?.concatToString()
            }
            dataset.setField(field, Field.Builder().setValue(AutofillValue.forText(text)).build())
        }
        return dataset.build()
    }

    internal companion object {
        /** Finds the offer. There is nothing else about it in the intent. */
        private const val NUMBER = "number"

        fun intent(context: Context, number: Long): Intent =
            Intent(context, FillActivity::class.java).putExtra(NUMBER, number)
    }
}

/** How far a [OneFill] is. */
internal sealed interface Stage {
    data object Reading : Stage
    class Shown(val model: FillModel, val appName: String) : Stage
    class New(
        val login: NewLogin,
        val appName: String,
        val hasUsernameField: Boolean,
        val hasOldPasswordField: Boolean,
    ) : Stage

    /** With what to fill in, if anything. */
    class Over(val done: Done?) : Stage
}

internal class Done(val wish: FillWish<AutofillId>, val appName: String, val filled: Filled)

/**
 * Outlives the activity when Android makes that anew, and wipes what was decrypted when it is gone for good. The draft
 * of a [NewLogin] can outlive this. Whoever saves it then, nothing is filled in here any more.
 */
internal class OneFill : ViewModel() {
    private val mutableStage = MutableStateFlow<Stage>(Stage.Reading)
    val stage: StateFlow<Stage> = mutableStage.asStateFlow()
    private var isStarted = false
    private var running: Job? = null
    private var model: FillModel? = null
    private var login: NewLogin? = null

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
        val appName = packages.nameOf(app)
        if (phone.offers.isNewFor(number, wish)) return make(phone, filling, wish, appName)
        val start = phone.offers.entryFor(number, wish)
        val model = FillModel(filling, wish.target, wish.form.kind, start).also { model = it }
        mutableStage.value = Stage.Shown(model, appName)
        val end = model.state.first { it is FillState.Done || it is FillState.Cancelled }
        return (end as? FillState.Done)?.let { Done(wish, appName, it.filled) }
    }

    /** Has the user save a new password, and gives that only once it is saved. */
    private suspend fun make(
        phone: PhoneApp,
        filling: Filling,
        wish: FillWish<AutofillId>,
        appName: String,
    ): Done? {
        val isChange = wish.form.kind == FormKind.CHANGE_PASSWORD
        val login = NewLogin.begin(filling, wish.target, appName, isChange, typed = null)
        this.login = login
        login.showIn(this)
        phone.newLogins.add(login)
        // Beside fields for a new password, the other one is for the old.
        mutableStage.value = Stage.New(
            login, appName, hasUsernameField = wish.form.username != null,
            hasOldPasswordField = wish.form.password != null,
        )
        return login.savedIn(this)?.let { Done(wish, appName, it) }
    }

    /** See [SheetActivity.leave]. */
    fun leave() {
        val made = login
        if (made != null) {
            if (made.window.value === this) made.leave()
            return
        }
        val shown = model
        if (shown != null) return shown.leave()
        running?.cancel()
        mutableStage.value = Stage.Over(null)
    }

    override fun onCleared() {
        model?.close()
        login?.leaveForGood(this)
    }

    private companion object {
        val OPENING_TIME = 10.seconds
    }
}
