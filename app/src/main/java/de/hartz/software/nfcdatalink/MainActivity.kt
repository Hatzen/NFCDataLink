package de.hartz.software.nfcdatalink

import NFCChatWrapper
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.nfc.NfcAdapter
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import de.hartz.software.nfcdatalink.ui.theme.NFCDataLinkTheme

class MainActivity : ComponentActivity() {

    private lateinit var nfcChatWrapper: NFCChatWrapper

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        nfcChatWrapper = NFCChatWrapper(this)

        setContent {
            NFCDataLinkTheme {
                ChatApp(nfcChatWrapper)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Log.e(javaClass.simpleName, "new intent found")

        nfcChatWrapper.handleNfcIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val intent = Intent(this, javaClass).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val filters = arrayOf(IntentFilter(NfcAdapter.ACTION_NDEF_DISCOVERED).apply {
            addDataType(nfcChatWrapper.mimeType)
        })
        NfcAdapter.getDefaultAdapter(this)?.enableForegroundDispatch(this, pendingIntent, filters, null)
    }

    override fun onPause() {
        super.onPause()
        NfcAdapter.getDefaultAdapter(this)?.disableForegroundDispatch(this)
    }
}

@Composable
fun ChatApp(nfcChatWrapper: NFCChatWrapper) {
    var messageInput by remember { mutableStateOf(TextFieldValue("")) }
    val messageQueue = nfcChatWrapper.getMessageQueue()

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Chat messages
        LazyColumn(
            modifier = Modifier.weight(0.9f),
            contentPadding = PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(messageQueue.size) { index ->
                val message = messageQueue[index]
                ChatBubble(message.text, message.isSent)
            }
        }

        // Message input and send button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = messageInput,
                onValueChange = { messageInput = it },
                modifier = Modifier.weight(1f)
                    .border(Dp(1f), MaterialTheme.colorScheme.background)
                    .height(
                    Dp(50F)
                )

            )
            Button(
                onClick = {
                    nfcChatWrapper.openNfcSettings()
                }
            ) {
                Text("Settings")
            }
            Button(
                onClick = {
                    nfcChatWrapper.addMessageToQueue(messageInput.text, true)
                    messageInput = TextFieldValue("") // Clear input after sending
                }
            ) {
                Text("Send")
            }
        }
    }
}

@Composable
fun ChatBubble(text: String, isSent: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(4.dp),
        contentAlignment = if (isSent) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = if (isSent) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondary,
            modifier = Modifier
                .padding(8.dp)
                .background(if (isSent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary)
                .padding(12.dp)
        )
    }
}

@Preview(showBackground = true)
@Composable
fun ChatAppPreview() {
    ChatApp(nfcChatWrapper = NFCChatWrapper(context = LocalContext.current))
}