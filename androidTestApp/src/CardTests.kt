package no.rosbach.pass.test

import org.slf4j.LoggerFactory
import org.slf4j.helpers.NOPLoggerFactory

/** yubikit logs whole commands, with the PIN. For `androidApp`, scripts/check-manifests.py looks into the release. */
fun TestPhone.`what libraries log goes nowhere`() {
    val factory = LoggerFactory.getILoggerFactory()
    check(factory is NOPLoggerFactory) { "slf4j logs with ${factory::class.java.name}" }
    val connections = listOf("nfc.NfcSmartCardConnection", "usb.connection.UsbSmartCardConnection")
    for (name in connections) {
        val logger = LoggerFactory.getLogger("com.yubico.yubikit.android.transport.$name")
        check(!logger.isTraceEnabled && !logger.isErrorEnabled) { "$name logs" }
    }
}
