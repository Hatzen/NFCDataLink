import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList

class NFCChatWrapper(private val context: Context) {

    private var nfcAdapter: NfcAdapter? = null
    private var messageQueue = mutableStateListOf<Message>()
    val mimeType = "application/vnd.de.hartz.software.nfcdatalink"

    init {
        nfcAdapter = NfcAdapter.getDefaultAdapter(context)
    }

    fun addMessageToQueue(message: String, isSent: Boolean) {
        messageQueue.add(Message(message, isSent))
    }

    fun getMessageQueue(): SnapshotStateList<Message> {
        return messageQueue
    }

    fun handleNfcIntent(intent: Intent) {
        val tag = intent.getParcelableExtra<Tag>(NfcAdapter.EXTRA_TAG)
        tag?.let {
            Log.e(javaClass.simpleName, "tag found")
            sendMessages(it)
        }

        // Receive
        val rawMessages = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
        if (rawMessages != null) {
            Log.e(javaClass.simpleName, "rawMessages found")
            val ndefMessages = rawMessages.map { it as NdefMessage }
            for (ndefMessage in ndefMessages) {
                for (record in ndefMessage.records) {
                    if (String(record.type) == mimeType) {
                        val payload = String(record.payload, Charsets.UTF_8)
                        // Process the data (e.g., display it in the chat)
                        addMessageToQueue(payload, false)
                    }
                }
            }
        }
    }
    private fun createNdefMessage(data: String): NdefMessage {
        val mimeBytes = mimeType.toByteArray(Charsets.US_ASCII)
        val payload = data.toByteArray(Charsets.UTF_8)
        val record = NdefRecord(NdefRecord.TNF_MIME_MEDIA, mimeBytes, ByteArray(0), payload)
        return NdefMessage(arrayOf(record))
    }

    fun sendMessages(tag: Tag) {
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                for (message in messageQueue) {
                    val ndefMessage = createNdefMessage(message.text)
                    Log.e(javaClass.simpleName, "write $message")
                    ndef.writeNdefMessage(ndefMessage)
                }
            } catch (e: Exception) {
                // Handle errors during sending
            } finally {
                ndef.close()
            }
        }
    }

    fun openNfcSettings() {
        context.startActivity(Intent(android.provider.Settings.ACTION_NFC_SETTINGS))
    }
}

data class Message(val text: String, val isSent: Boolean)