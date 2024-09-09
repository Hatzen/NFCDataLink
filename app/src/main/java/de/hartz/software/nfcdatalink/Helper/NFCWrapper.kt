package de.hartz.software.nfcdatalink.Helper

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.nfc.*
import android.nfc.tech.Ndef
import android.os.Bundle
import android.widget.Toast
import java.nio.charset.Charset

class NFCWrapper(private val context: Context, private val activity: Activity) {

    private var nfcAdapter: NfcAdapter? = null
    var isNfcEnabled: Boolean = false

    init {
        nfcAdapter = NfcAdapter.getDefaultAdapter(context)
        checkNfcStatus()
    }

    // NFC Status überprüfen
    private fun checkNfcStatus() {
        nfcAdapter?.let {
            isNfcEnabled = it.isEnabled
            if (!isNfcEnabled) {
                Toast.makeText(context, "NFC ist deaktiviert", Toast.LENGTH_SHORT).show()
            }
        } ?: run {
            Toast.makeText(context, "NFC nicht verfügbar", Toast.LENGTH_SHORT).show()
        }
    }

    // NFC ein- oder ausschalten
    fun toggleNfc(enable: Boolean) {
        if (nfcAdapter == null) {
            Toast.makeText(context, "NFC nicht unterstützt", Toast.LENGTH_SHORT).show()
            return
        }
        if (enable) {
            // Normalerweise kann man NFC nicht programmgesteuert aktivieren, Benutzer muss es manuell machen
            Toast.makeText(context, "Bitte NFC in den Einstellungen aktivieren", Toast.LENGTH_SHORT).show()
        } else {
            // NFC ausschalten (nicht direkt möglich, Hinweis an den Benutzer)
            Toast.makeText(context, "Bitte NFC in den Einstellungen deaktivieren", Toast.LENGTH_SHORT).show()
        }
    }

    // Sende einen String über NFC (mit Segmentierung)
    fun sendStringOverNfc(tag: Tag, message: String) {
        val chunkSize = 245 // NFC Message Payload max size in bytes
        var index = 0
        while (index < message.length) {
            val endIndex = (index + chunkSize).coerceAtMost(message.length)
            val messageChunk = message.substring(index, endIndex)
            sendChunk(tag, messageChunk)
            index = endIndex
        }
        Toast.makeText(context, "Senden abgeschlossen", Toast.LENGTH_SHORT).show()
    }

    // Sendet einen einzelnen Chunk
    private fun sendChunk(tag: Tag, chunk: String) {
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                val record = NdefRecord.createTextRecord("en", chunk)
                val ndefMessage = NdefMessage(arrayOf(record))
                ndef.writeNdefMessage(ndefMessage)
                Toast.makeText(context, "Chunk gesendet: $chunk", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "Fehler beim Senden des Chunks", Toast.LENGTH_SHORT).show()
            } finally {
                ndef.close()
            }
        }
    }

    // Empfängt eine Nachricht
    fun receiveNfcMessage(intent: Intent): String? {
        val rawMessages = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
        if (rawMessages != null) {
            val messages = rawMessages.map { it as NdefMessage }
            val fullMessage = StringBuilder()
            messages.forEach { message ->
                message.records.forEach { record ->
                    if (record.tnf == NdefRecord.TNF_WELL_KNOWN && record.type.contentEquals(NdefRecord.RTD_TEXT)) {
                        fullMessage.append(record.payload.toString(Charset.forName("UTF-8")))
                    }
                }
            }
            return fullMessage.toString()
        }
        return null
    }
}