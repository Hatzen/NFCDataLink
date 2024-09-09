package de.hartz.software.nfcdatalink.helper

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

class MyCardEmulationService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray, p1: Bundle?): ByteArray {
        // Handle APDU commands and return responses
        val response = "Response from HCE".toByteArray()
        return response
    }

    override fun onDeactivated(reason: Int) {
        // Handle deactivation
    }
}