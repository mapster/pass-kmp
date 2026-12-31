package no.rosbach.pass.test

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** A plain login form, as another app has it. */
class FormActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val password = EditText(this).apply {
            hint = "A password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
        }
        val padding = resources.displayMetrics.heightPixels / 6
        setContentView(LinearLayout(this).apply { setPadding(0, padding, 0, 0); addView(password, -1, -2) })
    }
}

/** Fails, with a message that must not be in the log. */
class FailingActivity : Activity() {
    enum class Kind { ON_THE_MAIN_THREAD, IN_A_COROUTINE }

    override fun onResume() {
        super.onResume()
        when (intent.getStringExtra(KIND)?.let(Kind::valueOf)) {
            Kind.ON_THE_MAIN_THREAD -> window.decorView.post { fail() }
            Kind.IN_A_COROUTINE -> {
                val _ = CoroutineScope(Dispatchers.Default).launch { fail() }
            }
            null -> {}
        }
    }

    private fun fail(): Nothing = throw IllegalStateException(MESSAGE)

    companion object {
        const val MESSAGE = "The password is hunter2"
        private const val KIND = "kind"

        fun intent(context: Context, kind: Kind): Intent =
            Intent(context, FailingActivity::class.java).putExtra(KIND, kind.name)
    }
}
