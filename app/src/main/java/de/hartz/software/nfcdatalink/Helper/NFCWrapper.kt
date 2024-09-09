import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Bundle
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList

class NFCChatWrapper(private val context: Context) {

    private var nfcAdapter: NfcAdapter? = null
    private var messageQueue = mutableStateListOf<Message>()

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
            sendMessages(it)
        }
    }

    private fun sendMessages(tag: Tag) {
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                for (message in messageQueue) {
                    val record = NdefRecord.createTextRecord("en", message.text)
                    val ndefMessage = NdefMessage(arrayOf(record))
                    ndef.writeNdefMessage(ndefMessage)
                }
                ndef.close()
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