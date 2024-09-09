package de.hartz.software.nfcdatalink

import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import de.hartz.software.nfcdatalink.Helper.NFCWrapper
import de.hartz.software.nfcdatalink.ui.theme.NFCDataLinkTheme

class ChatActivity : AppCompatActivity() {

    private lateinit var nfcWrapper: NFCWrapper
    private lateinit var nfcAdapter: NfcAdapter
    private lateinit var nfcStatusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        nfcStatusText = findViewById(R.id.nfcStatusText)
        val toggleNfcButton: Button = findViewById(R.id.toggleNfcButton)
        val sendMessageButton: Button = findViewById(R.id.sendMessageButton)

        nfcWrapper = NFCWrapper(this, this)

        toggleNfcButton.setOnClickListener {
            nfcWrapper.toggleNfc(!nfcWrapper.isNfcEnabled)
        }

        sendMessageButton.setOnClickListener {
            // Nach Tag suchen und Nachricht senden
        }

        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val tag = intent.getParcelableExtra<Tag>(NfcAdapter.EXTRA_TAG)
        tag?.let {
            nfcWrapper.sendStringOverNfc(it, "Beispielnachricht")
        }
    }

    override fun onResume() {
        super.onResume()
        val intent = Intent(this, javaClass).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val intentFilter = arrayOf(IntentFilter(NfcAdapter.ACTION_NDEF_DISCOVERED))
        nfcAdapter.enableForegroundDispatch(this, pendingIntent, intentFilter, null)
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter.disableForegroundDispatch(this)
    }
}