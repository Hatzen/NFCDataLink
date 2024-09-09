import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.Ndef
import android.nfc.tech.NfcA
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import java.util.LinkedList
import java.util.Queue

class NFCWrapper(private val activity: ComponentActivity) {

    fun openNfcSettings() {
        activity.startActivity(Intent(android.provider.Settings.ACTION_NFC_SETTINGS))
    }

    fun addMessageToQueue(message: String, isSent: Boolean) {
        messageList.add(Message(message, isSent))
    }

    fun getMessageQueue(): SnapshotStateList<Message> {
        return messageList
    }


        private val nfcAdapter: NfcAdapter? = NfcAdapter.getDefaultAdapter(activity)
        private val messageList = mutableStateListOf<Message>()
        private var currentTag: Tag? = null

        fun enableForegroundDispatch() {
            val intent = Intent(activity, activity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pendingIntent = PendingIntent.getActivity(activity, 0, intent, PendingIntent.FLAG_MUTABLE) // FLAG_UPDATE_CURRENT
            val techList = arrayOf(arrayOf(NfcA::class.java.name))
            nfcAdapter?.enableForegroundDispatch(activity, pendingIntent, null, techList)
        }

        fun disableForegroundDispatch() {
            nfcAdapter?.disableForegroundDispatch(activity)
        }

        fun handleIntent(intent: Intent) {
            if (NfcAdapter.ACTION_TECH_DISCOVERED == intent.action) {
                val tag = intent.getParcelableExtra<Tag>(NfcAdapter.EXTRA_TAG)
                tag?.let {
                    val isoDep = IsoDep.get(tag)
                    isoDep?.let {
                        it.connect()
                        val command ="9000".toByteArray()
                        val response = it.transceive(command)
                        Log.e(javaClass.simpleName, "ISO Response: " + response)
                        // Handle the response from the tag
                        isoDep.close()
                    }

                    handleTag(it)
                }
            }
        }

        private fun handleTag(tag: Tag) {
            currentTag = tag
            val nfcA = NfcA.get(tag)
            try {
                nfcA.connect()
                processMessages(nfcA)
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(activity, "Error communicating with NFC tag: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                try {
                    nfcA.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        private fun processMessages(nfcA: NfcA) {
            while (messageList.isNotEmpty()) {
                val message = messageList.get(0)
                val chunks = chunkMessage(message.text)
                for (chunk in chunks) {
                    val response = nfcA.transceive(chunk)
                    // Process response if needed
                    Log.e(javaClass.simpleName, "Response: " + response)
                }
                messageList.remove(message)
            }
        }

        private fun chunkMessage(message: String): List<ByteArray> {
            val maxChunkSize = 256 // Maximum size for NFC-A. Maybe NfcF can provide more?
            val chunks = mutableListOf<ByteArray>()
            val bytes = message.toByteArray()
            for (i in bytes.indices step maxChunkSize) {
                val end = (i + maxChunkSize).coerceAtMost(bytes.size)
                chunks.add(bytes.copyOfRange(i, end))
            }
            return chunks
        }

        fun sendMessage(content: String) {
            messageList.add(Message(content, isSent = true))
            currentTag?.let { tag ->
                handleTag(tag) // Process messages with the tag
            }
        }

        fun receiveMessage(content: String) {
            messageList.add(Message(content, isSent = false))
            currentTag?.let { tag ->
                handleTag(tag) // Process messages with the tag
            }
        }
}

data class Message(val text: String, val isSent: Boolean)