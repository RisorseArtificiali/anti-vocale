package com.antivocale.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * TASK-1124 spike: the bubble's expanded-view activity, carrying the layout
 * the maintainer picked for TASK-1123 (transcript fills the sheet and scrolls,
 * actions pinned to the bottom edge; no dead space). The text is a hardcoded
 * sample: the real sheet binds the actual result, the SubtitleFormatter pair
 * and CappedTranscriptText when TASK-1123 lands. Copia and Condividi are
 * wired for real so a trial behaves honestly; Riascolta toasts that playback
 * arrives with the real implementation.
 *
 * The manifest entry carries the two flags Bubbles require
 * (resizeableActivity + allowEmbedded); if either were missing the system
 * would silently post a plain notification instead.
 */
class BubbleSpikeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                SpikeSheet()
            }
        }
    }
}

private val SAMPLE_TEXT = """
Ciao! Ti riassumo la chiamata di stamattina con quelli della logistica.

Il camion parte giovedì alle 6 dal magazzino di Bologna, quindi il materiale
arriva in sede tra le 10 e le 11, sempre che il traffico sulla A14 sia
regolare. Ho chiesto due volte conferma sull'orario perché l'ultima volta ci
hanno consegnato alle 16 senza avvisare nessuno.

Per il ritiro vecchio, quello dei bancali rotti, mi hanno detto che passa un
furgone venerdì mattina, però vogliono sapere se possiamo metterli nel
cortile interno invece che davanti al cancello, perché il venerdì la strada
è zona scolastica e non possono fermarsi più di dieci minuti.

Ah, un'ultima cosa: la fattura di marzo risulta ancora non pagata nel loro
sistema, ma la nostra banca dice l'anticipo è partito il 2 aprile. Gli mando
la ricevuta stamatt stessa così chiudiamo la pratica.

Se ti viene in mente altro da chiedergli dimmelo entro domani, che poi il
referente va in ferie due settimane e si riparte a giugno.
""".trimIndent()

@Composable
private fun SpikeSheet() {
    val context = LocalContext.current
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
            Column(modifier = Modifier.padding(top = 20.dp, bottom = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Marco",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "  ·  14:52",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "Messaggio vocale · trascritto sul telefono",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text(
                text = SAMPLE_TEXT,
                fontSize = 16.sp,
                lineHeight = 24.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 14.dp),
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp, top = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                TextButton(onClick = { copyText(context) }) { Text("Copia") }
                TextButton(onClick = { shareText(context) }) { Text("Condividi") }
                TextButton(onClick = { playbackStub(context) }) { Text("Riascolta") }
            }
        }
    }
}

private fun copyText(context: Context) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("trascrizione", SAMPLE_TEXT))
    // Android 13+ overlays its own copy confirmation: a second toast stacks.
    if (android.os.Build.VERSION.SDK_INT < 33) {
        Toast.makeText(context, "Trascrizione copiata", Toast.LENGTH_SHORT).show()
    }
}

private fun shareText(context: Context) {
    val intent = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, SAMPLE_TEXT)
    context.startActivity(Intent.createChooser(intent, "Condividi trascrizione"))
}

private fun playbackStub(context: Context) {
    Toast.makeText(context, "Spike: il riascolto arriva con il foglio reale", Toast.LENGTH_SHORT).show()
}
