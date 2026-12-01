package net.isaeff.android.asproxy

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Disposable-emulator probe used by the host-side network-transition test.
 *
 * It samples ConnectivityManager and the real parent-process supervisor
 * diagnostics while the host changes Wi-Fi, mobile data and airplane mode.
 * The host releases this test only after the final network recovery check.
 * No production API, permission, service or dependency is added.
 */
@RunWith(AndroidJUnit4::class)
class A1NetworkStateProbeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun a1_4_networkStateSnapshotsUntilReleased() = runBlocking<Unit> {
        val files = context.filesDir
        val ready = File(files, "a1-ci-network-monitor-ready")
        val release = File(files, "a1-ci-network-monitor-release")
        val history = File(files, "a1-ci-network-snapshots.jsonl")
        val current = File(files, "a1-ci-network-snapshot-current.json")
        val temporary = File(files, "a1-ci-network-snapshot-current.tmp")
        listOf(ready, release, history, current, temporary).forEach { it.delete() }

        val connectivity = requireNotNull(
            context.getSystemService(ConnectivityManager::class.java)
        )
        var sample = 0L

        fun snapshot(): JSONObject {
            val network = connectivity.activeNetwork
            val capabilities = network?.let(connectivity::getNetworkCapabilities)
            val link = network?.let(connectivity::getLinkProperties)
            val diagnostics = LiveTransportDiagnostics.snapshot()
            val generation = diagnostics.current
            val socks = generation?.socks
            val airplaneMode = Settings.Global.getInt(
                context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0
            ) != 0

            return JSONObject()
                .put("sample", ++sample)
                .put("elapsed_ms", SystemClock.elapsedRealtime())
                .put("wall_ms", System.currentTimeMillis())
                .put("airplane_mode", airplaneMode)
                .put("network_present", network != null)
                .put("network_handle", network?.networkHandle ?: JSONObject.NULL)
                .put("interface", link?.interfaceName ?: JSONObject.NULL)
                .put("internet", capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
                .put("validated", capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
                .put("transport_wifi", capabilities?.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI) == true)
                .put("transport_cellular", capabilities?.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR) == true)
                .put("transport_ethernet", capabilities?.hasTransport(
                    NetworkCapabilities.TRANSPORT_ETHERNET) == true)
                .put("transport_vpn", capabilities?.hasTransport(
                    NetworkCapabilities.TRANSPORT_VPN) == true)
                .put("supervisor_uptime_ms",
                    diagnostics.supervisorUptimeMs ?: JSONObject.NULL)
                .put("process_attempts", diagnostics.processAttempts)
                .put("generation_id", generation?.id ?: JSONObject.NULL)
                .put("phase", generation?.phase?.name ?: JSONObject.NULL)
                .put("stop_reason", generation?.reason?.name ?: JSONObject.NULL)
                .put("last_retirement_generation",
                    diagnostics.lastRetirement?.generation ?: JSONObject.NULL)
                .put("last_retirement_wall_ms",
                    diagnostics.lastRetirement?.atWallMs ?: JSONObject.NULL)
                .put("last_retirement_reason",
                    diagnostics.lastRetirement?.reason?.name ?: JSONObject.NULL)
                .put("retry_action", diagnostics.retry?.action?.name ?: JSONObject.NULL)
                .put("retry_delay_ms", diagnostics.retry?.delayMs ?: JSONObject.NULL)
                .put("socks_limit", socks?.limit ?: JSONObject.NULL)
                .put("socks_occupied", socks?.occupied ?: JSONObject.NULL)
                .put("socks_free", socks?.free ?: JSONObject.NULL)
                .put("socks_clients", socks?.clients ?: JSONObject.NULL)
                .put("socks_peers", socks?.peers ?: JSONObject.NULL)
                .put("socks_tasks", socks?.tasks ?: JSONObject.NULL)
                .put("forwarded_sockets", generation?.forwarded ?: JSONObject.NULL)
                .put("ssh_threads", generation?.sshThreads ?: JSONObject.NULL)
                .put("process_accepted", diagnostics.process.accepted)
                .put("process_completed", diagnostics.process.completed)
                .put("process_rejected", diagnostics.process.rejected)
        }

        fun writeSnapshot() {
            val encoded = snapshot().toString()
            history.appendText(encoded + "\n", Charsets.UTF_8)
            temporary.writeText(encoded, Charsets.UTF_8)
            if (current.exists()) check(current.delete()) {
                "Could not replace current network snapshot"
            }
            check(temporary.renameTo(current)) {
                "Could not publish current network snapshot"
            }
        }

        writeSnapshot()
        check(ready.createNewFile()) { "Could not publish network monitor readiness" }
        try {
            withTimeout(45 * 60 * 1000L) {
                while (!release.exists()) {
                    delay(1_000L)
                    if (!release.exists()) writeSnapshot()
                }
            }
        } finally {
            temporary.delete()
            ready.delete()
            release.delete()
        }
    }
}
