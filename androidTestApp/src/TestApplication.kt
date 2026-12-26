package no.rosbach.pass.test

import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.phone.PhoneApplication
import java.io.File

/** Has a simulated card with the key of the test server, when scripts/android-selftest.sh has put that on the phone. */
class TestApplication : PhoneApplication() {
    /** Off for a run that takes screenshots, which are black otherwise. */
    @Volatile
    override var isScreenSecret: Boolean = true

    override fun createConnector(): CardConnector {
        val key = serverFile("key.asc")
        if (!key.exists()) return CardConnector { CardUnavailable(CardUnavailableReason.NO_CARD).err() }
        return SimCardConnector(SoftwareOpenPgpCard(TestKey.loadSecret(key.readBytes())))
    }

    /** One of the files that `PhoneServer` writes. */
    fun serverFile(name: String) = File(getExternalFilesDir(null), name)
}
