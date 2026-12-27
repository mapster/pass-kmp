package no.rosbach.pass.ui.main

import no.rosbach.pass.ui.Phone

/** On phones that lie on their side. */
internal class TurnedMainTest : ReachableMain() {
    override val phones = listOf(Phone(Phone.TURNED), Phone(Phone.SMALL_TURNED))
}
