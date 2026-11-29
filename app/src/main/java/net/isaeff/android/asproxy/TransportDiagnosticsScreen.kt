package net.isaeff.android.asproxy

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Copy only on explicit user action, with a fresh bounded snapshot off main. */
@Composable
internal fun CopyDiagnosticsButton(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var copying by remember { mutableStateOf(false) }
    TextButton(
        enabled = !copying,
        modifier = modifier.testTag("rc3-copy-diagnostics"),
        onClick = {
            copying = true
            scope.launch {
                try {
                    val report = withContext(Dispatchers.IO) { DiagnosticReport.copyReport(context) }
                    // The composition coroutine context may use a test
                    // dispatcher. Android clipboard and Toast operations
                    // explicitly require the platform main thread.
                    withContext(Dispatchers.Main.immediate) {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                            ?: error("Clipboard unavailable")
                        val clip = ClipData.newPlainText("AAP2 diagnostics", report)
                        // Suppress clipboard previews on newer Android versions.
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            clip.description.extras = android.os.PersistableBundle().apply {
                                putBoolean("android.content.extra.IS_SENSITIVE", true)
                            }
                        }
                        clipboard.setPrimaryClip(clip)
                        Toast.makeText(context, "Diagnostics copied", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    withContext(Dispatchers.Main.immediate) {
                        Toast.makeText(context, "Could not copy diagnostics", Toast.LENGTH_SHORT).show()
                    }
                } finally { copying = false }
            }
        }
    ) { Text(if (copying) "Copying…" else "Copy diagnostics") }
}

@Composable
internal fun TransportDiagnosticsScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("Reading diagnostics…") }
    LaunchedEffect(context) {
        while (true) {
            text = withContext(Dispatchers.IO) {
                try { DiagnosticReport.capture(context).text }
                catch (_: Exception) { "Diagnostics temporarily unavailable" }
            }
            delay(2000L)
        }
    }
    Column(Modifier.fillMaxSize().padding(12.dp).testTag("rc3-transport-diagnostics"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Transport diagnostics", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = onClose, modifier = Modifier.testTag("rc3-transport-close")) {
                Text("Back")
            }
        }
        Text(text, modifier = Modifier.weight(1f).fillMaxWidth()
            .verticalScroll(rememberScrollState()).testTag("rc3-live-diagnostics"),
            style = MaterialTheme.typography.bodySmall)
        CopyDiagnosticsButton(Modifier.align(Alignment.End))
    }
}
