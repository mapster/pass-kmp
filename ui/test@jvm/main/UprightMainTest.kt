package no.rosbach.pass.ui.main

import no.rosbach.pass.ui.Phone

/** On a small phone, a large one, and the small one with large letters. */
internal class UprightMainTest : ReachableMain() {
    override val phones = listOf(Phone(Phone.SMALL), Phone(Phone.LARGE), Phone(Phone.SMALL, fontScale = 1.5f))
}
