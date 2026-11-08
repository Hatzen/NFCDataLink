package de.hartz.software.nfcdatalink.core

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import de.hartz.software.nfcdatalink.core.protocol.ApduConstants

/**
 * Reusable Android [HostApduService] that routes incoming ISO-DEP APDU commands to the
 * active [NfcDataLink] instance.
 *
 * Host applications can either register `de.hartz.software.nfcdatalink.core.NfcDataLinkApduService`
 * directly in their `AndroidManifest.xml` or subclass it to customize initialization.
 */
open class NfcDataLinkApduService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null) {
            return ApduConstants.buildResponse(sw = ApduConstants.SW_WRONG_PARAMETERS)
        }
        val link = NfcDataLink.activeInstance
            ?: return ApduConstants.buildResponse(sw = ApduConstants.SW_SESSION_NOT_FOUND)
        return link.receiverProcessor.processCommandApdu(commandApdu)
    }

    override fun onDeactivated(reason: Int) {
        NfcDataLink.activeInstance?.receiverProcessor?.onLinkDeactivated()
    }
}

