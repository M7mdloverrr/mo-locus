package dev.locus.feature.settings.ondevice

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.locus.core.ondevice.DiagLog

private val LOG_HEIGHT = 260.dp
private const val LOG_FONT = 11
private const val LOG_LINE = 15

/**
 * Zoor AI: the engine's diagnostics log (steps, backend, native crash records, Android exit reasons),
 * with refresh, share (plain text) and clear. No chat text or keys are in it.
 */
@Composable
internal fun DiagnosticsCard() {
    val context = LocalContext.current
    var text by remember { mutableStateOf(DiagLog.read()) }
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { open = !open; text = DiagLog.read() }) { Text(if (open) "Hide diagnostics log" else "Diagnostics log") }
            if (open) {
                TextButton(onClick = { text = DiagLog.read() }) { Text("Refresh") }
                TextButton(
                    onClick = {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, DiagLog.read())
                        context.startActivity(Intent.createChooser(send, "Share log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    },
                ) { Text("Share log") }
                TextButton(onClick = { DiagLog.clear(); text = DiagLog.read() }) { Text("Clear") }
            }
        }
        if (open) {
            Text(
                text,
                Modifier.fillMaxWidth().heightIn(max = LOG_HEIGHT).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = LOG_FONT.sp, lineHeight = LOG_LINE.sp),
            )
        }
    }
}
