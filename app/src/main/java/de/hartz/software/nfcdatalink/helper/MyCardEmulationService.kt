package de.hartz.software.nfcdatalink.helper

import de.hartz.software.nfcdatalink.core.NfcDataLinkApduService

/**
 * Host Card Emulation (HCE) APDU service registered in `AndroidManifest.xml`.
 *
 * Delegates all ISO 7816-4 APDU processing, handshake filtering, FEC recovery,
 * decryption, and link deactivation checkpointing to [NfcDataLinkApduService].
 */
class MyCardEmulationService : NfcDataLinkApduService()
