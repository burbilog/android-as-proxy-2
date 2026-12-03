package net.isaeff.android.asproxy

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.jcraft.jsch.JSch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** All calls to capture/copyReport belong on Dispatchers.IO. No network probes. */
internal object DiagnosticReport {
    const val HISTORY_BYTES = 24 * 1024
    const val REPORT_BYTES = 48 * 1024

    data class View(val transport: LiveTransportDiagnostics.Snapshot,
                    val text: String)

    private fun timestamp(ms: Long, zone: TimeZone = TimeZone.getTimeZone("UTC")) =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
            .apply { timeZone = zone }.format(Date(ms))

    private fun duration(ms: Long?): String = ms?.let {
        val seconds = it.coerceAtLeast(0) / 1000
        "${seconds / 86400}d ${seconds / 3600 % 24}h ${seconds / 60 % 60}m ${seconds % 60}s"
    } ?: "Unavailable"

    private fun yes(value: Boolean?) = when (value) {
        true -> "yes"
        false -> "no"
        null -> "unknown"
    }

    fun capture(context: Context): View {
        val live = LiveTransportDiagnostics.snapshot()
        val user = live.userDns ?: BoundedDnsResolver.user.snapshot()
        val ssh = live.sshDns ?: BoundedDnsResolver.ssh.snapshot()
        val writer = DiagnosticEvents.counters()
        val zone = TimeZone.getDefault()
        val wall = System.currentTimeMillis()
        val pkg = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        @Suppress("DEPRECATION")
        val versionCode = if (Build.VERSION.SDK_INT >= 28) pkg?.longVersionCode
            else pkg?.versionCode?.toLong()
        val power = context.getSystemService(PowerManager::class.java)
        val network = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching "unknown"
            val active = cm.activeNetwork ?: return@runCatching "none"
            val caps = cm.getNetworkCapabilities(active) ?: return@runCatching "unknown"
            val types = listOf(
                NetworkCapabilities.TRANSPORT_WIFI to "Wi-Fi",
                NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
                NetworkCapabilities.TRANSPORT_ETHERNET to "Ethernet",
                NetworkCapabilities.TRANSPORT_VPN to "VPN",
                NetworkCapabilities.TRANSPORT_BLUETOOTH to "Bluetooth"
            ).filter { caps.hasTransport(it.first) }.map { it.second }
            types.joinToString(", ").ifEmpty { "other" }
        }.getOrDefault("unknown")
        val plugged = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it != 0 }
        }.getOrNull()
        val text = buildString {
            appendLine("AAP2 transport diagnostics")
            appendLine("App: ${pkg?.versionName ?: "unknown"} (#${versionCode ?: "unknown"})")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("JSch: ${JSch.VERSION}")
            appendLine("UTC: ${timestamp(wall)}")
            appendLine("Local: ${timestamp(wall, zone)} (${zone.id})")
            appendLine("Process uptime: ${duration(DiagnosticEvents.processUptimeMs())}")
            appendLine("Service uptime: ${duration(live.serviceUptimeMs)}")
            appendLine("Supervisor uptime: ${duration(live.supervisorUptimeMs)}")
            appendLine("UI state: ${ConnectionStateHolder.connectionState.value}")
            appendLine("End-to-end availability: not measured")
            appendLine()
            val g = live.current
            if (g == null) {
                appendLine("Current generation: none")
                appendLine("No active generation; slot capacity is not available.")
            } else {
                val s = g.socks
                appendLine("Generation: ${g.id} (${g.phase})")
                appendLine("Age: ${duration(g.ageMs)}")
                appendLine("SSH connected duration: ${duration(g.sshUptimeMs)}")
                appendLine("Forward ready: ${yes(g.phase == TransportGeneration.Phase.READY)}")
                appendLine("SOCKS accept loop: ${if (s.listenerRunning) "running" else "not running"}")
                appendLine("Slots: ${s.occupied}/${s.limit} occupied, ${s.free} free in registry")
                appendLine("Handshake: ${s.handshake}; DNS: ${s.dns}; connect: ${s.connect}; reply: ${s.reply}")
                appendLine("Relay: ${s.relay}; half-closed: ${s.halfClosed}; closing: ${s.closing}")
                appendLine("Tracked client sockets: ${s.clients}; destination sockets: ${s.peers}")
                appendLine("Owned tasks: ${s.tasks}; JSch live threads: ${g.sshThreads}")
                appendLine("Forwarded sockets: ${g.forwarded}; creating: ${g.creating}")
                appendLine("Oldest connection: ${duration(s.oldestMs)}")
                appendLine("Oldest pending write: ${duration(s.writeAgeMs)}")
                appendLine("Registry invariant: ${if (s.invariantHolds()) "OK" else "FAILED"}")
                appendLine("Generation admitted/completed/rejected: ${s.accepted}/${s.completed}/${s.rejected}")
                g.reason?.let { appendLine("Retirement reason: $it (from ${g.stoppedFrom})") }
            }
            appendLine()
            if (live.supervisorUptimeMs == null) appendLine("Supervisor inactive; supervisor totals below refer to its last lifetime.")
            appendLine("Supervisor attempts: ${live.serviceAttempts}; process attempts: ${live.processAttempts}")
            appendLine("Supervisor reconnect attempts: ${(live.serviceAttempts - 1).coerceAtLeast(0)}")
            live.lastRetirement?.let {
                appendLine("Last retirement: gen=${it.generation} ${it.reason} from ${it.phase} at ${timestamp(it.atWallMs)}")
            }
            live.retry?.let {
                val remaining = (it.delayMs - (SystemClock.elapsedRealtime() - it.atElapsedMs)).coerceAtLeast(0)
                appendLine("Retry: ${it.action ?: "network"}; scheduled ${duration(it.delayMs)}, remaining ~${duration(remaining)}")
            }
            fun totals(name: String, t: LiveTransportDiagnostics.Totals) {
                appendLine("$name admitted/completed/rejected: ${t.accepted}/${t.completed}/${t.rejected}")
                appendLine("$name payload bytes received/sent: ${t.rx}/${t.tx}")
                appendLine("$name terminal counts: " + Socks5ProxyServer.CloseReason.values()
                    .joinToString(" ") { "${it.name}=${t.terminations[it] ?: 0}" })
            }
            totals("Supervisor", live.service)
            totals("Process", live.process)
            appendLine()
            fun dns(name: String, s: BoundedDnsResolver.Snapshot) {
                appendLine("$name DNS outstanding=${s.outstanding} detached=${s.detached} oldest=${duration(s.oldestAgeMs)}")
                appendLine("$name DNS failures=${s.failures} timeouts=${s.timeouts} rejected=${s.rejected}")
            }
            dns("User", user)
            dns("SSH", ssh)
            appendLine("History queue=${writer?.queued ?: "unknown"} dropped=${writer?.dropped ?: "unknown"} failures=${writer?.failures ?: "unknown"}")
            appendLine("Network: $network; power connected: ${yes(plugged)}")
            appendLine("Screen interactive: ${yes(power?.isInteractive)}; device idle: ${yes(power?.isDeviceIdleMode)}")
            appendLine("Battery optimization exempt: ${yes(power?.isIgnoringBatteryOptimizations(context.packageName))}")
            appendLine("Socket counts describe tracked ownership, not OS file descriptors.")
            appendLine("JSch internal channel count: unavailable.")
        }
        return View(live, text)
    }

    fun copyReport(context: Context): String {
        val header = capture(context).text
        val history = DiagnosticEvents.readTail(HISTORY_BYTES)
        return boundedReport(header, history)
    }

    /** Never export the legacy free-form log, profile or clipboard contents. */
    internal fun boundedReport(header: String, history: String): String {
        val prefix = header + "\nRecent structured history (bounded tail):\n"
        val result = prefix + history
        if (result.toByteArray(Charsets.UTF_8).size <= REPORT_BYTES) return result
        // Keep the summary and newest complete lines. Avoid splitting UTF-8.
        val safePrefix = prefix.take(REPORT_BYTES / 4)
        val remaining = REPORT_BYTES - safePrefix.toByteArray(Charsets.UTF_8).size
        val tail = ArrayDeque<String>()
        var size = 0
        for (line in history.lineSequence()) {
            val entry = "$line\n"
            val bytes = entry.toByteArray(Charsets.UTF_8).size
            if (bytes > remaining) continue
            while (size + bytes > remaining && tail.isNotEmpty())
                size -= tail.removeFirst().toByteArray(Charsets.UTF_8).size
            tail.addLast(entry)
            size += bytes
        }
        return safePrefix + tail.joinToString("")
    }
}
