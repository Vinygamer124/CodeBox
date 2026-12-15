package dev.codebox.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.Alignment
import dev.codebox.data.FileOps
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun BusyOverlay(text: String, progress: Float? = null, onCancel: (() -> Unit)? = null) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.4f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        contentAlignment = Alignment.Center
    ) {
        Card(Modifier.padding(32.dp).widthIn(min = 260.dp, max = 360.dp)) {
            Column(Modifier.padding(20.dp)) {
                Text(text, style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(14.dp))
                if (progress != null) {
                    val shown by animateFloatAsState(progress, label = "busyProgress")
                    LinearProgressIndicator(progress = { shown }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Text("${(progress * 100).toInt()}%", style = MaterialTheme.typography.labelMedium)
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (onCancel != null) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.End)) { Text("Cancel") }
                }
            }
        }
    }
}

/** Compact, non-blocking card for a running download: phase, bytes, speed, remaining time and Cancel. */
@Composable
fun DownloadCard(d: DownloadState, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    Card(modifier) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.label, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    Text(d.phase, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
            if (d.total > 0 && d.done > 0) {
                val f = (d.done.toFloat() / d.total).coerceIn(0f, 1f)
                val shown by animateFloatAsState(f, label = "dl")
                LinearProgressIndicator(progress = { shown }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
                val eta = if (d.speed > 0) " · ${etaText((d.total - d.done) / d.speed)} left" else ""
                val speed = if (d.speed > 0) " · ${FileOps.humanSize(d.speed)}/s" else ""
                Text(
                    "${(f * 100).toInt()}% · ${FileOps.humanSize(d.done)} of ${FileOps.humanSize(d.total)}$speed$eta",
                    style = MaterialTheme.typography.labelMedium
                )
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (d.done > 0) {
                    Spacer(Modifier.height(4.dp))
                    Text(FileOps.humanSize(d.done), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

fun etaText(sec: Long): String = when {
    sec < 60 -> "${sec}s"
    sec < 3600 -> "${sec / 60}m ${sec % 60}s"
    else -> "${sec / 3600}h ${sec % 3600 / 60}m"
}

/** "Save as" picker whose MIME type follows the file name (octet-stream made some providers append ".bin"). */
class CreateTypedDocument : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(input.second).putExtra(Intent.EXTRA_TITLE, input.first)
    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = if (resultCode == Activity.RESULT_OK) intent?.data else null
}

fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "apk" -> "application/vnd.android.package-archive"
    "zip" -> "application/zip"
    "aab" -> "application/octet-stream"
    "json" -> "application/json"
    "txt", "log", "md" -> "text/plain"
    "pdf" -> "application/pdf"
    else -> "application/octet-stream"
}

@Composable
fun TextPrompt(
    title: String, label: String, initial: String = "", confirm: String = "OK",
    onDismiss: () -> Unit, onOk: (String) -> Unit
) {
    var t by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = t, onValueChange = { t = it }, label = { Text(label) }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onOk(t.trim()) }, enabled = t.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String = "Delete", onDismiss: () -> Unit, onOk: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onOk) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun OutputDialog(title: String, text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Box(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                Text(text, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}


/**
 * Scrollable, selectable log. Compose's SelectionContainer crashes when it wraps a LazyColumn and the user drags the
 * selection handle while the list scrolls (the selected item leaves the composition). So every chunk of lines gets its
 * OWN SelectionContainer inside the lazy item: selection never has to span items that can be disposed.
 * Use the Copy / Download buttons for the whole log.
 */
@Composable
fun LogView(lines: List<String>, modifier: Modifier = Modifier, isError: (String) -> Boolean = { false }) {
    val normal = MaterialTheme.colorScheme.onSurface
    val error = MaterialTheme.colorScheme.error
    // building the styled text of a big log (tens of thousands of lines) used to freeze the UI: do it on a worker thread
    val chunks by produceState(emptyList<AnnotatedString>(), lines, normal, error) {
        value = withContext(Dispatchers.Default) {
            lines.chunked(40).map { part ->
                buildAnnotatedString {
                    part.forEachIndexed { i, l ->
                        withStyle(SpanStyle(color = if (isError(l)) error else normal)) { append(l) }
                        if (i != part.lastIndex) append('\n')
                    }
                }
            }
        }
    }
    LazyColumn(
        modifier.background(MaterialTheme.colorScheme.surfaceContainer),
        contentPadding = PaddingValues(10.dp)
    ) {
        items(chunks.size) { i ->
            SelectionContainer {
                Text(chunks[i], fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
            }
        }
    }
}
