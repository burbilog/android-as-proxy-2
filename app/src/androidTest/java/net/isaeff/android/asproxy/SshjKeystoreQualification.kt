package net.isaeff.android.asproxy

import android.content.Context
import android.util.Log
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.junit.Assert.*
import java.security.KeyPair
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.util.concurrent.atomic.AtomicInteger

/**
 * Disposable A1 fixture only. Run after JSch enrollment/permitlisten checks
 * but before the production foreground service starts. No new identity,
 * no private key encoding, no production SSH client changes.
 */
internal object SshjKeystoreQualification {
    fun verify(context: Context, profile: DirectBootTunnelProfile.Config) {
        val identity = AndroidKeystoreIdentity.getExisting(context)
        val original = identity.getPublicKeyBlob()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = store.getKey(AndroidKeystoreIdentity.ALIAS, null) as PrivateKey
        val publicKey = store.getCertificate(AndroidKeystoreIdentity.ALIAS).publicKey
        assertNull("Fixture key must be non-exportable", privateKey.encoded)
        assertArrayEquals(original, Buffer.PlainBuffer().putPublicKey(publicKey).compactData)
        assertEquals(SshEcWire.ALGORITHM, SshEcWire.hostKeyAlgorithm(profile.verifiedHostKey))

        // Do not force BC as the JCA signing provider for a Keystore handle.
        // Scoped to this disposable instrumentation process, not app code.
        // Use a modern P-256 / AES-CTR / SHA-256 suite for this controlled
        // fixture, not a claim about the final production algorithm policy.
        SecurityUtils.setRegisterBouncyCastle(false)
        fun client(expected: ByteArray, calls: AtomicInteger): SSHClient {
            val config = DefaultConfig()
            config.setKeyExchangeFactories(config.keyExchangeFactories.filter { it.name == "ecdh-sha2-nistp256" })
            config.setKeyAlgorithms(config.keyAlgorithms.filter { it.name == SshEcWire.ALGORITHM })
            config.setCipherFactories(config.cipherFactories.filter { it.name == "aes128-ctr" })
            config.setMACFactories(config.macFactories.filter { it.name == "hmac-sha2-256" })
            check(config.keyExchangeFactories.isNotEmpty() && config.keyAlgorithms.isNotEmpty() &&
                config.cipherFactories.isNotEmpty() && config.macFactories.isNotEmpty())
            return SSHClient(config).apply {
                connectTimeout = 5000
                timeout = 5000
                addHostKeyVerifier(object : HostKeyVerifier {
                    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                        calls.incrementAndGet()
                        return hostname == profile.host && port == profile.sshPort &&
                            expected.contentEquals(Buffer.PlainBuffer().putPublicKey(key).compactData)
                    }

                    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
                        listOf(SshEcWire.ALGORITHM)
                })
            }
        }

        val wrong = profile.verifiedHostKey.copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
        }
        val rejectedCalls = AtomicInteger()
        client(wrong, rejectedCalls).use { ssh ->
            val failed = runCatching { ssh.connect(profile.host, profile.sshPort) }
            assertTrue("Changed pin must reject the SSH handshake", failed.isFailure)
            assertTrue("Negative check must reach host-key verification", rejectedCalls.get() > 0)
            assertFalse(ssh.isAuthenticated)
        }
        val verifiedCalls = AtomicInteger()
        client(profile.verifiedHostKey.copyOf(), verifiedCalls).use { ssh ->
            ssh.connect(profile.host, profile.sshPort)
            assertTrue("Positive check must reach pinned host verification", verifiedCalls.get() > 0)
            ssh.authPublickey(profile.username, ssh.loadKeys(KeyPair(publicKey, privateKey)))
            assertTrue("OpenSSH must accept the original Android Keystore key", ssh.isAuthenticated)
            SshjDirectSocksQualification.verify(ssh, profile)
        }
        assertArrayEquals(original, AndroidKeystoreIdentity.getExisting(context).getPublicKeyBlob())
        val after = requireNotNull(DirectBootTunnelProfile.load(context))
        assertEquals(profile.username, after.username)
        assertEquals(profile.remotePort, after.remotePort)
        assertArrayEquals(profile.verifiedHostKey, after.verifiedHostKey)
        Log.i("AAP2-A1", "SSHJ_STAGE2_PIN_AND_EXISTING_KEYSTORE_PASS")
    }
}
