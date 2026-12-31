package no.rosbach.pass.test

import android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Region
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File

/**
 * What is on the screen of the phone, in all windows, and what a user can do there. Things are found by their text,
 * which can also be their description or the hint of a field. It must be the whole text, but for upper and lower case.
 *
 * What is waited for must come within 15 seconds. If not, the exception says which texts were on the screen.
 */
class Screen(private val automation: UiAutomation, private val screenshots: File?) {
    init {
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
    }

    /** Waits until [text] is on the screen. */
    fun waitFor(text: String) {
        val _ = find(text)
    }

    /** Waits for [text], and taps in its middle, once it can be used and stays where it is. */
    fun tap(text: String) = tapAt(steadyPlaceOf(text))

    /** The same for what is offered to fill in, which the keyboard shows, or a menu at the field. */
    fun tapSuggestion(text: String) = tapAt(steadyPlaceOf(text, isWithKeyboard = true))

    /**
     * Whether that comes within 10 seconds. The keyboard now and then doesn't show what Android gives it. When it has
     * only just started, Android shows a menu in place of that, some seconds late, and never again once it was closed.
     */
    fun isSuggested(text: String): Boolean = suggestedPlaceOf(text) != null

    /** Taps that, if it comes within that time. It can go again before. */
    fun tapIfSuggested(text: String): Boolean {
        tapAt(suggestedPlaceOf(text) ?: return false)
        return true
    }

    private fun suggestedPlaceOf(text: String): Rect? =
        lookFor(SUGGESTION_MILLIS) { steadyPlaceNow(text, isWithKeyboard = true) }

    private fun tapAt(place: Rect) {
        val start = SystemClock.uptimeMillis()
        touch(start, MotionEvent.ACTION_DOWN, place.exactCenterX(), place.exactCenterY())
        touch(start, MotionEvent.ACTION_UP, place.exactCenterX(), place.exactCenterY())
    }

    /** Where [text] is, in pixels, once it can be tapped and stays where it is. */
    fun placeOf(text: String): Rect = steadyPlaceOf(text)

    /** Waits for [text] as [tap] does, and swipes it away to the right. */
    fun swipe(text: String) {
        val place = steadyPlaceOf(text)
        val width = place.width().coerceAtLeast(MIN_SWIPE)
        val start = SystemClock.uptimeMillis()
        touch(start, MotionEvent.ACTION_DOWN, place.exactCenterX(), place.exactCenterY())
        for (step in 1..SWIPE_STEPS) {
            Thread.sleep(SWIPE_STEP_MILLIS)
            val x = place.exactCenterX() + width * step / SWIPE_STEPS
            touch(start, MotionEvent.ACTION_MOVE, x, place.exactCenterY())
        }
        touch(start, MotionEvent.ACTION_UP, place.exactCenterX() + width, place.exactCenterY())
    }

    private fun steadyPlaceOf(text: String, isWithKeyboard: Boolean = false): Rect =
        waitFor("'$text' to tap") { steadyPlaceNow(text, isWithKeyboard) }

    /** Null also when it moves. */
    private fun steadyPlaceNow(text: String, isWithKeyboard: Boolean): Rect? {
        val first = placeNow(text, isWithKeyboard) ?: return null
        Thread.sleep(PAUSE_MILLIS)
        return first.takeIf { it == placeNow(text, isWithKeyboard) }
    }

    /** In a touch that began at [start]. */
    private fun touch(start: Long, action: Int, x: Float, y: Float) {
        // The file picker of Android only takes what says that it is a finger.
        val finger = PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
        val place = PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
        val event = MotionEvent.obtain(
            start, SystemClock.uptimeMillis(), action, 1, arrayOf(finger), arrayOf(place), 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        check(automation.injectInputEvent(event, true)) { "A touch was refused" }
        event.recycle()
    }

    /** Types [text] with a keyboard, into the field that has the focus. Waits until one has it. */
    fun type(text: String) {
        val _ = focusedField()
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
        for (event in checkNotNull(events) { "A keyboard can't type that" }) press(event)
    }

    /**
     * Types as [type] does, and doesn't return before the field has all of it. Android drops keys while no window has
     * the focus, as when the keyboard comes or goes. When something is missing, all of the field is typed again. A
     * field that shows dots only tells how many there are.
     */
    fun typeAll(text: String) {
        val before = focusedText()
        type(text)
        repeat(TYPING_TRIES) {
            val end = SystemClock.uptimeMillis() + TYPING_MILLIS
            while (SystemClock.uptimeMillis() < end) {
                if (focusedText().isAsTyped(before, text)) return
                Thread.sleep(PAUSE_MILLIS)
            }
            val _ = focusedField().performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") },
            )
            waitFor("an empty field") { if (focusedText().isEmpty()) Unit else null }
            type(before + text)
        }
        error("The field doesn't take what is typed. It has ${focusedText().length} letters")
    }

    private fun focusedField() =
        waitFor("a field with the focus") { nodes().firstOrNull { it.isEditable && it.isFocused } }

    private fun focusedText(): String = focusedField().run { if (isShowingHintText) "" else text?.toString().orEmpty() }

    /** Where in [before] it was typed depends on where the field was tapped. */
    private fun String.isAsTyped(before: String, typed: String) =
        length == before.length + typed.length && (typed in this || all { it == DOT })

    /** Puts [text] in the field with [label] at once, as an accessibility service does. */
    fun fill(label: String, text: String) {
        // The label is in the field, not on it.
        fun find() = nodes().firstOrNull { field -> field.isEditable && field.withChildren().any { it.says(label) } }
        val done = waitFor("the field '$label'", ::find)
            .performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
            )
        check(done) { "The field '$label' takes no text" }
    }

    /** Taps a field that hasn't [label], if there is one in sight. */
    fun tapOtherField(label: String): Boolean {
        val other = nodes().firstOrNull { field ->
            field.isEditable && field.isVisibleToUser && field.withChildren().none { it.says(label) }
        } ?: return false
        tapAt(Rect().also(other::getBoundsInScreen))
        return true
    }

    fun enter() = press(KeyEvent.KEYCODE_ENTER)

    fun back() = press(KeyEvent.KEYCODE_BACK)

    private fun hasKeyboard() = automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    fun waitForKeyboard() = waitFor("the keyboard") { if (hasKeyboard()) Unit else null }

    /**
     * Waits for the keyboard on the screen, which covers a part of the app, and closes it. It comes a while after the
     * field that it is for, on a phone that has just started more than 3 seconds, and would take a [back] from then.
     */
    fun hideKeyboard() {
        waitForKeyboard()
        closeKeyboard()
    }

    /**
     * Closes the keyboard if there is one within 3 seconds. Only for where there may be none, as after a form was
     * filled in, and not before [back], which one that comes later would take.
     */
    fun hideKeyboardIfAny() {
        if (lookFor(KEYBOARD_MILLIS) { if (hasKeyboard()) Unit else null } != null) closeKeyboard()
    }

    private fun closeKeyboard() {
        Thread.sleep(SETTLING_MILLIS)
        var pressed = 0L
        waitFor("the keyboard to go away") {
            if (!hasKeyboard()) return@waitFor Unit
            // It may come back, as when another window goes that was over the field. Until then, this is only for the
            // keyboard, so not again too soon: it could be on its way, and the next one would leave the screen.
            val now = SystemClock.uptimeMillis()
            if (now - pressed > KEYBOARD_MILLIS) {
                back()
                pressed = now
            }
            null
        }
    }

    /**
     * Goes to the home screen, and waits until nothing of this app has been on the screen for a while. Android opens it
     * a moment after the key, so it would come over what is opened right after that.
     *
     * After a tap at the lower edge, which could become a swipe up, the launcher moves itself behind the app for a
     * moment, and then puts the app in front again. Android does nothing for a key in between, so that is pressed again
     * when the app is still there. Not before the first one must have worked: the next would come too late, as above.
     */
    fun home() {
        press(KeyEvent.KEYCODE_HOME)
        var pressed = SystemClock.uptimeMillis()
        var wasThere = pressed
        waitFor("the home screen") {
            val isThere = windows().any { [window, root] ->
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION && root.packageName == APP
            }
            if (isThere && SystemClock.uptimeMillis() - pressed > HOME_MILLIS) {
                press(KeyEvent.KEYCODE_HOME)
                pressed = SystemClock.uptimeMillis()
            }
            val now = SystemClock.uptimeMillis()
            if (isThere) wasThere = now
            if (now - wasThere > GONE_MILLIS) Unit else null
        }
    }

    /** Turns the phone to [rotation], as in `android.view.Surface`. */
    fun turn(rotation: Int) {
        check(automation.setRotation(rotation)) { "The phone can't be turned" }
    }

    /** Waits until [text] isn't on the screen. While windows change, there may be nothing at all, but that isn't it. */
    fun isGone(text: String) = waitFor("'$text' to go away") {
        val windows = windows()
        val hasApp = windows.any { [window, _] -> window.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        if (hasApp && windows.none { [_, root] -> root.withChildren().any { it.says(text) } }) Unit else null
    }

    /** Scrolls down until [text] can be tapped, in whatever can be scrolled. */
    fun scrollTo(text: String) = waitFor("'$text' after scrolling") {
        if (placeNow(text) != null) return@waitFor Unit
        for (node in nodes().filter { it.isScrollable }.toList()) {
            // It says whether there was any more of it.
            val _ = node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
        null
    }

    /** The texts on the screen now, from the top window down. */
    fun texts(): List<String> = nodes().flatMap { it.texts() }.distinct().toList()

    /** For whoever develops the screens: takes one when this run is for that, see scripts/android-selftest.sh. */
    fun screenshot(name: String) {
        val directory = screenshots ?: return
        Thread.sleep(SETTLING_MILLIS)
        val picture = checkNotNull(automation.takeScreenshot()) { "There is no screenshot" }
        File(directory, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun press(key: Int) {
        press(KeyEvent(KeyEvent.ACTION_DOWN, key))
        press(KeyEvent(KeyEvent.ACTION_UP, key))
    }

    private fun press(event: KeyEvent) {
        val now = KeyEvent.changeTimeRepeat(event, SystemClock.uptimeMillis(), 0)
        check(automation.injectInputEvent(now, true)) { "A key was refused" }
    }

    private fun find(text: String): AccessibilityNodeInfo =
        waitFor("'$text'") { nodes().firstOrNull { it.says(text) } }

    /**
     * Where [text] can be tapped now, or null. A disabled button can't be, nor what is out of sight, or under another
     * window, such as the keyboard, or what Android shows for a while after something was copied. What the keyboard has
     * itself is only looked at when [isWithKeyboard].
     */
    private fun placeNow(text: String, isWithKeyboard: Boolean = false): Rect? {
        val above = Region()
        for ([window, root] in windows()) {
            // The keyboard has a button for its own settings.
            val node = if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && !isWithKeyboard) null
            else root.withChildren().firstOrNull { it.says(text) && it.isVisibleToUser && it.isEnabled }
            if (node != null) {
                val place = Rect().also(node::getBoundsInScreen)
                return place.takeUnless { it.isEmpty || above.contains(it.centerX(), it.centerY()) }
            }
            val _ = above.op(Region().also(window::getRegionInScreen), Region.Op.UNION)
        }
        return null
    }

    private fun <T : Any> waitFor(what: String, look: () -> T?): T =
        lookFor(WAITING_MILLIS, look) ?: error("Waited in vain for $what. On the screen: ${texts()}")

    /** What [look] finds within [millis], or null. */
    private fun <T : Any> lookFor(millis: Long, look: () -> T?): T? {
        val end = SystemClock.uptimeMillis() + millis
        while (true) {
            look()?.let { return it }
            if (SystemClock.uptimeMillis() > end) return null
            Thread.sleep(PAUSE_MILLIS)
        }
    }

    private fun nodes(): Sequence<AccessibilityNodeInfo> =
        windows().asSequence().flatMap { [_, root] -> root.withChildren() }

    /**
     * Those that have something in them, from the top one down. Anew each time: what Android remembers of them may be
     * older than the screen.
     */
    private fun windows(): List<Pair<AccessibilityWindowInfo, AccessibilityNodeInfo>> {
        val _ = automation.clearCache()
        return automation.windows.mapNotNull { window -> window.root?.let { window to it } }
    }

    /** Those that change or go while this looks are left out. */
    private fun AccessibilityNodeInfo.withChildren(): Sequence<AccessibilityNodeInfo> = sequence {
        yield(this@withChildren)
        for (i in 0..<childCount) getChild(i)?.let { yieldAll(it.withChildren()) }
    }

    private fun AccessibilityNodeInfo.texts(): List<String> =
        listOfNotNull(text, contentDescription, hintText).map { it.toString() }.filter { it.isNotBlank() }

    private fun AccessibilityNodeInfo.says(wanted: String): Boolean =
        texts().any { it.equals(wanted, ignoreCase = true) }

    private companion object {
        const val APP = "no.rosbach.pass.test"

        /** In pixels. A short text is swiped as far. */
        const val MIN_SWIPE = 600
        const val SWIPE_STEPS = 10
        const val SWIPE_STEP_MILLIS = 15L

        /** For what moves or fades in. */
        const val SETTLING_MILLIS = 700L
        const val KEYBOARD_MILLIS = 3000L

        /** The home screen takes up to 2 seconds, or 6 when Android keeps the key until a window has the focus. */
        const val HOME_MILLIS = 6500L

        /** Longer than the launcher is in front before it puts the app there again. */
        const val GONE_MILLIS = 1000L
        const val SUGGESTION_MILLIS = 10_000L
        const val TYPING_MILLIS = 2000L
        const val TYPING_TRIES = 4

        /** What Android shows for each letter of a password. */
        const val DOT = '\u2022'
    }
}
