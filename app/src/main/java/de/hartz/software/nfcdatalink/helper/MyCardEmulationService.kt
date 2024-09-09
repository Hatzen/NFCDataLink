package de.hartz.software.nfcdatalink.helper

import android.nfc.TagLostException
import android.nfc.cardemulation.HostApduService
import android.os.Bundle

class MyCardEmulationService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray, p1: Bundle?): ByteArray {
        return try {
            // Process APDU command
            // ...
            "9000".toByteArray() // Success response
        } catch (e: TagLostException) {
            e.printStackTrace()
            "6A82".toByteArray() // Command not allowed response
        }
    }

    override fun onDeactivated(reason: Int) {
        // Handle deactivation
    }
}