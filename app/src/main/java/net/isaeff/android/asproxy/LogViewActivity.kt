package net.isaeff.android.asproxy

import android.os.Bundle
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class LogViewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { LogViewScreen() }
    }
}

/** The complete retained history is available in bounded display pages.
 * Disk reads and page assembly happen off the main thread, on demand only.
 */
internal fun historyPages(history: String, maxChars: Int = 24 * 1024): List<String> {
    require(maxChars >= DiagnosticHistory.MAX_RECORD_BYTES)
    val pages = mutableListOf<String>()
    val page = StringBuilder()
    for (line in history.lineSequence()) {
        if (line.isEmpty()) continue
        if (page.length + line.length + 1 > maxChars && page.isNotEmpty()) {
            pages.add(page.toString())
            page.setLength(0)
        }
        page.append(line.take(maxChars - 1)).append('\n')
    }
    if (page.isNotEmpty()) pages.add(page.toString())
    return pages
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogViewScreen() {
    val context = LocalContext.current
    var logText by remember { mutableStateOf("") }
    var revision by remember { mutableStateOf(0L) }
    var historyMode by remember { mutableStateOf(false) }
    var historyRevision by remember { mutableStateOf(0L) }
    var pages by remember { mutableStateOf(emptyList<String>()) }
    var page by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(false) }

    val listener = remember { { revision++ ; Unit } }
    DisposableEffect(Unit) {
        AAPLog.addListener(listener)
        onDispose { AAPLog.removeListener(listener) }
    }
    LaunchedEffect(revision, historyMode) {
        if (!historyMode) logText = withContext(Dispatchers.IO) {
            AAPLog.getLog().takeLast(64 * 1024)
        }
    }
    LaunchedEffect(historyMode, historyRevision) {
        if (historyMode) {
            loading = true
            pages = withContext(Dispatchers.IO) {
                historyPages(DiagnosticEvents.readTail(1024 * 1024))
            }
            page = (pages.size - 1).coerceAtLeast(0)
            loading = false
        }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("Show log") }) }) { innerPadding ->
        Column(Modifier.padding(innerPadding).fillMaxSize().padding(horizontal = 8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { historyMode = false }, enabled = historyMode) { Text("Live") }
                TextButton(onClick = { historyMode = true }, enabled = !historyMode,
                    modifier = Modifier.testTag("rc3-show-history")) { Text("History") }
                if (historyMode) TextButton(onClick = { historyRevision++ }, enabled = !loading) {
                    Text("Refresh")
                }
            }
            if (historyMode) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { page-- }, enabled = !loading && page > 0) { Text("Older") }
                    Text(if (pages.isEmpty()) "0 / 0" else "${page + 1} / ${pages.size}",
                        style = MaterialTheme.typography.labelSmall)
                    TextButton(onClick = { page++ }, enabled = !loading && page + 1 < pages.size) { Text("Newer") }
                }
            }
            val displayed = when {
                !historyMode -> logText.ifEmpty { "No recent events" }
                loading -> "Reading retained history…"
                else -> pages.getOrNull(page) ?: "No retained events"
            }
            key(historyMode, page) {
                Text(displayed, Modifier.fillMaxWidth().weight(1f)
                    .verticalScroll(rememberScrollState()).testTag("rc3-log-text"),
                    style = MaterialTheme.typography.bodySmall)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { (context as? LogViewActivity)?.finish() }) { Text("Close") }
                CopyDiagnosticsButton()
            }
        }
    }
}
