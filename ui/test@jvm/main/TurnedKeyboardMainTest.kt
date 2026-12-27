package no.rosbach.pass.ui.main

import no.rosbach.pass.ui.Phone

/** On such phones with the keyboard, which leaves less than half of the height. */
internal class TurnedKeyboardMainTest : ReachableMain() {
    override val phones = listOf(
        Phone(Phone.TURNED, keyboard = Phone.TURNED_KEYBOARD),
        Phone(Phone.SMALL_TURNED, keyboard = Phone.TURNED_KEYBOARD),
    )
}
