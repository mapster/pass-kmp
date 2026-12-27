package no.rosbach.pass

import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.phone.PhoneApplication

/** Uses the YubiKeys that are held to the phone, or plugged into it. */
class RealApplication : PhoneApplication() {
    override fun createConnector(): CardConnector = slot
}
