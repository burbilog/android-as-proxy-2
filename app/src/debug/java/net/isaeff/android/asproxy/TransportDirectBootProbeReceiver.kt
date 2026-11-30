package net.isaeff.android.asproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug-only cold-boot proof that the :transport process can use the existing
 * Android Keystore identity before the first user unlock. Never creates keys.
 */
class TransportDirectBootProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        val pending = goAsync()
        Thread({
            try {
                val identity = AndroidKeystoreIdentity.getExisting(context)
                val signature = identity.getSignature(
                    "aap2-transport-direct-boot".toByteArray(Charsets.US_ASCII)
                )
                check(signature.isNotEmpty())
                Log.i("AAP2-TRANSPORT-P0", "DIRECT_BOOT_KEYSTORE_OK")
            } catch (e: Exception) {
                Log.e(
                    "AAP2-TRANSPORT-P0",
                    "DIRECT_BOOT_KEYSTORE_FAILED: " + e.javaClass.simpleName
                )
            } finally {
                pending.finish()
            }
        }, "AAP2-transport-direct-boot-probe").apply {
            isDaemon = true
            start()
        }
    }
}
