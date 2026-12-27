package no.rosbach.pass.test

import android.app.Activity
import android.app.Application.ActivityLifecycleCallbacks
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import no.rosbach.pass.phone.ProtectedActivity

/**
 * Lets a person who tries the app by hand hold the [key] to the phone, and take it away, in a strip above every screen
 * of ours. It also says that this is the test app. While a self-test runs, [isWanted] says no.
 */
class KeyStrips(private val key: SimulatedKey, private val isWanted: () -> Boolean) : ActivityLifecycleCallbacks {
    private val scopes = mutableMapOf<Activity, CoroutineScope>()

    override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (activity !is ProtectedActivity || !isWanted()) return
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val scope = MainScope().also { scopes[activity] = it }
        (content.parent as LinearLayout).addView(strip(activity, scope), 0)
        content.leaveOutTop()
    }

    override fun onActivityDestroyed(activity: Activity) {
        scopes.remove(activity)?.cancel()
    }

    private fun strip(activity: Activity, scope: CoroutineScope): View = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.rgb(255, 193, 7))
        val space = (8 * resources.displayMetrics.density).toInt()
        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            setPadding(bars.left + space, bars.top, bars.right + space, 0)
            insets
        }
        val label = TextView(activity).apply {
            setTextColor(Color.BLACK)
            text = if (key.exists) "TEST APP with a simulated key" else "TEST APP. Its key.asc is missing."
        }
        addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (!key.exists) return@apply
        fun button(move: () -> SimulatedKey.Move) = Button(activity).apply {
            isAllCaps = false
            setOnClickListener { val _ = scope.launch(Dispatchers.IO) { key.make(move()) } }
        }
        val short = button { SimulatedKey.Move.HOLD_TOO_SHORTLY }.apply { text = "Too short" }
        val hold = button { if (key.isHeld.value) SimulatedKey.Move.TAKE_AWAY else SimulatedKey.Move.HOLD }
        for (button in listOf(short, hold)) {
            addView(button, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val _ = scope.launch {
            key.isHeld.collect { isHeld ->
                hold.text = if (isHeld) "Take key away" else "Hold key"
                short.isEnabled = !isHeld
            }
        }
    }

    /** The strip has the room for the status bar already. */
    private fun View.leaveOutTop() {
        fun WindowInsets.withoutTop() =
            inset(0, getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).top, 0, 0)
        setOnApplyWindowInsetsListener { _, insets -> insets.withoutTop() }
        setWindowInsetsAnimationCallback(
            object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onProgress(insets: WindowInsets, running: List<WindowInsetsAnimation>) =
                    insets.withoutTop()
            },
        )
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
}
