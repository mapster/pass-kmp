package no.rosbach.pass

import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.phone.PhoneApplication

class RealApplication : PhoneApplication() {
    /** It can't use a YubiKey yet. */
    override fun createConnector() = CardConnector { CardUnavailable(CardUnavailableReason.NO_READER).err() }
}
