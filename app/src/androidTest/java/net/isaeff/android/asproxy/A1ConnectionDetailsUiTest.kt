package net.isaeff.android.asproxy

import androidx.core.content.FileProvider
import java.io.File
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.semantics.SemanticsProperties
import java.security.KeyStore
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Run after disposable E2E enrollment and before clearing its profile.
 * Deliberately uses the REAL MainActivity and the REAL approved Keystore key:
 * no fake account, fingerprint, or persisted credential is installed.
 * Does not connect to the server, alter the profile, or reset the phone.
 */
@RunWith(AndroidJUnit4::class)
class A1ConnectionDetailsUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

    /**
     * Destructive test runs ONLY after disposable CI S2 has revoked the first
     * approved identity. Nothing is reset by the preceding diagnostics test.
     * A subsequent S2 invitation must generate a fresh Android Keystore key.
     */
    @Test fun resetRequiresTypedConfirmationAndErasesLocalIdentity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = requireNotNull(DirectBootTunnelProfile.load(context))
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertTrue(store.containsAlias(AndroidKeystoreIdentity.ALIAS))

        // The destructive control is fixed in a distinct bottom footer and
        // visually separated from the everyday Update action.
        composeRule.onNodeWithTag("a1-reset-footer").assertIsDisplayed()
        val footerTop = composeRule.onNodeWithTag("a1-reset-footer")
            .fetchSemanticsNode().boundsInRoot.top
        val updateBottom = composeRule.onNodeWithTag("a1-update")
            .fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("Reset footer must be below the Update row",
            footerTop > updateBottom)

        composeRule.onNodeWithTag("a1-reset-open").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("a1-reset-screen").assertIsDisplayed()
        composeRule.onNodeWithTag("a1-reset-confirm").assertIsDisplayed().assertIsNotEnabled()
        // Neither code entry nor the destructive action can be hidden by an
        // Android keyboard: the screen contains no TextField or IME input.
        composeRule.onNodeWithTag("a1-reset-code").assertIsDisplayed()
        composeRule.onNodeWithTag("a1-reset-input").assertIsDisplayed()
        composeRule.onNodeWithTag("a1-reset-digit-0").assertIsDisplayed()
        val confirmBottom = composeRule.onNodeWithTag("a1-reset-confirm")
            .fetchSemanticsNode().boundsInRoot.bottom
        val screenBottom = composeRule.onNodeWithTag("a1-reset-screen")
            .fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("Destructive button must be within the visible screen",
            confirmBottom <= screenBottom)
        val firstCode = composeRule.onNodeWithTag("a1-reset-code")
            .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        assertTrue("Reset challenge must be exactly four ASCII digits",
            firstCode.matches(Regex("[0-9]{4}")))
        // Three digits cannot enable a destructive reset.
        for (digit in "123") {
            composeRule.onNodeWithTag("a1-reset-digit-$digit").performClick()
        }
        composeRule.onNodeWithTag("a1-reset-confirm").assertIsNotEnabled()
        composeRule.onNodeWithTag("a1-reset-cancel").performClick()
        composeRule.onNodeWithTag("a1-reset-screen").assertDoesNotExist()
        assertEquals(original.username, requireNotNull(
            DirectBootTunnelProfile.load(context)).username)
        assertTrue(store.containsAlias(AndroidKeystoreIdentity.ALIAS))

        // Hardware/software Back must return to the normal screen, not
        // erase data. There is no IME dismissal to consume Back first.
        composeRule.onNodeWithTag("a1-reset-open").assertIsDisplayed().performClick()
        androidx.test.espresso.Espresso.pressBack()
        composeRule.onNodeWithTag("a1-reset-screen").assertDoesNotExist()
        assertEquals(original.username, requireNotNull(
            DirectBootTunnelProfile.load(context)).username)

        // Wrong four digits never unlock; use the onscreen Delete button,
        // then enter exactly the random four digits to authorize deletion.
        composeRule.onNodeWithTag("a1-reset-open").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("a1-reset-confirm").assertIsDisplayed().assertIsNotEnabled()
        val code = composeRule.onNodeWithTag("a1-reset-code")
            .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        assertTrue(code.matches(Regex("[0-9]{4}")))
        val wrong = if (code == "0000") "0001" else "0000"
        for (digit in wrong) {
            composeRule.onNodeWithTag("a1-reset-digit-$digit").performClick()
        }
        composeRule.onNodeWithTag("a1-reset-confirm").assertIsNotEnabled()
        repeat(4) {
            composeRule.onNodeWithTag("a1-reset-backspace").performClick()
        }
        composeRule.onNodeWithTag("a1-reset-confirm").assertIsNotEnabled()
        for (digit in code) {
            composeRule.onNodeWithTag("a1-reset-digit-$digit").performClick()
        }
        composeRule.onNodeWithTag("a1-reset-confirm").assertIsEnabled().performClick()

        composeRule.waitUntil(20_000) {
            !DirectBootTunnelProfile.hasProfile(context) &&
                ConnectionStateHolder.connectionState.value == ConnectionState.DISCONNECTED
        }
        composeRule.onNodeWithTag("a1-reset-screen").assertDoesNotExist()
        composeRule.onNodeWithTag("a1-reset-open").assertDoesNotExist()
        composeRule.onNodeWithTag("a1-main-status").assertTextEquals("Disconnected")
        composeRule.onNodeWithTag("a1-connect").assertDoesNotExist()

        store.load(null)
        assertFalse("Reset retained the former AAP2 private key",
            store.containsAlias(AndroidKeystoreIdentity.ALIAS))
        assertFalse(DirectBootTunnelProfile.wantsConnection(context))
        assertTrue(EnrollmentPending.load(context) == null)
        assertTrue("Old Keystore identity unexpectedly usable",
            runCatching { AndroidKeystoreIdentity.getExisting(context) }.isFailure)

        // Simulated package update MUST NOT resurrect the cleared profile.
        BootCompletedReceiver().onReceive(context, android.content.Intent(
            android.content.Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFalse(DirectBootTunnelProfile.wantsConnection(context))
        assertFalse(DirectBootTunnelProfile.hasProfile(context))
    }

    @Test fun approvedIdentityVisibleAndFullDiagnosticsFitOnePhoneScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val profile = requireNotNull(DirectBootTunnelProfile.load(context)) {
            "Real disposable E2E enrollment must precede details UI test"
        }
        val id = ConnectionIdentity.id(profile.username)
        val hostFingerprint = VerifiedSshHostKey.sha256Fingerprint(profile.verifiedHostKey)
        val phoneFingerprint = VerifiedSshHostKey.sha256Fingerprint(
            AndroidKeystoreIdentity.getExisting(context).getPublicKeyBlob()
        )

        // The package manager must recognize an installed APK as the SAME
        // AAP2 package and reject it as a non-upgrade. No HTTP or install UI.
        val alreadyInstalled = File(context.applicationInfo.sourceDir)
        val sameVersion = runCatching {
            ApkUpdater.validatePackage(context.packageManager, context.packageName,
                alreadyInstalled)
        }
        assertTrue("Updater did not reject same-version installed APK",
            sameVersion.exceptionOrNull()?.message?.contains("Already up to date") == true)

        // Regression: Android 11 may provide a valid archive's package
        // metadata but null signingInfo. That is NOT a signer mismatch.
        // The real system installer verifies the APK signature at install time.
        val installedMetadata = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val newerMetadata = android.content.pm.PackageInfo().apply {
            packageName = context.packageName
            versionCode = installedMetadata.longVersionCode.toInt() + 1
            versionName = "next-release"
        }
        assertTrue("Test candidate must not have signer metadata",
            newerMetadata.signingInfo == null)
        assertEquals("next-release", ApkUpdater.validatePackageMetadata(
            installedMetadata, newerMetadata, context.packageName
        ))
        newerMetadata.packageName = "wrong.package"
        assertTrue("Updater must reject an unrelated package",
            runCatching {
                ApkUpdater.validatePackageMetadata(
                    installedMetadata, newerMetadata, context.packageName
                )
            }.isFailure)

        // Only a scoped cached APK is readable through the FileProvider. The
        // system installer receives this content URI with a one-time read grant.
        val tempDir = File(context.cacheDir, "updates")
        assertTrue(tempDir.isDirectory || tempDir.mkdirs())
        val cacheApk = File(tempDir, "aap2.apk")
        try {
            cacheApk.writeText("file-provider-test")
            val uri = FileProvider.getUriForFile(context,
                "${context.packageName}.updates", cacheApk)
            assertEquals("content", uri.scheme)
            assertEquals("${context.packageName}.updates", uri.authority)
            assertEquals("file-provider-test",
                context.contentResolver.openInputStream(uri)!!.bufferedReader().use {
                    it.readText()
                })
        } finally {
            cacheApk.delete()
        }

        composeRule.onNodeWithTag("a1-connection-id")
            .assertTextEquals("Connection ID: $id")
        // Never click Update in CI: the latest release may not be published,
        // and the test must not trigger Android's real package installer.
        composeRule.onNodeWithTag("a1-update").assertIsDisplayed()
        composeRule.onNodeWithTag("a1-open-details").assertIsDisplayed()
            .performClick()

        composeRule.onNodeWithTag("a1-details-id").assertTextEquals("ID: $id")
        composeRule.onNodeWithTag("a1-details-account").assertTextEquals(profile.username)
        composeRule.onNodeWithTag("a1-details-server")
            .assertTextEquals("${profile.host}:${profile.sshPort}")
        composeRule.onNodeWithTag("a1-details-socks")
            .assertTextEquals("127.0.0.1:${profile.remotePort}")
        composeRule.onNodeWithTag("a1-details-local")
            .assertTextEquals("127.0.0.1:11080")
        composeRule.onNodeWithTag("a1-details-host-fingerprint")
            .assertTextEquals(hostFingerprint).assertIsDisplayed()
        composeRule.onNodeWithTag("a1-details-device-fingerprint")
            .assertTextEquals(phoneFingerprint).assertIsDisplayed()
        composeRule.onNodeWithTag("a1-details-phone").assertIsDisplayed()
        composeRule.onNodeWithTag("a1-details-version").assertIsDisplayed()
        composeRule.onNodeWithTag("a1-details-status").assertIsDisplayed()
        composeRule.onNodeWithTag("a1-details-footer").assertIsDisplayed()

        // One portrait screenshot, not a scrolling support wizard.
        val parent = composeRule.onNodeWithTag("a1-details-screen").fetchSemanticsNode().boundsInRoot
        val bottom = composeRule.onNodeWithTag("a1-details-footer").fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("Diagnostics footer must be inside the visible screen", bottom <= parent.bottom)
        assertTrue("Public SSH fingerprint must be full SHA256", hostFingerprint.length > 40)
        assertEquals("Public identity must match persisted SSH account", "aap2p$id", profile.username)

        // Keep the original one-screen identity view; extended diagnostics
        // are separately scrollable and export only structured history.
        val privateCanary = "rc3-legacy-log-must-not-be-exported"
        AAPLog.append(privateCanary)
        composeRule.onNodeWithTag("rc3-open-diagnostics").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("rc3-transport-diagnostics").assertIsDisplayed()
        composeRule.waitUntil(10_000) {
            runCatching {
                composeRule.onNodeWithTag("rc3-live-diagnostics")
                    .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
                    .contains("End-to-end availability: not measured")
            }.getOrDefault(false)
        }
        composeRule.onNodeWithTag("rc3-copy-diagnostics").assertIsDisplayed().performClick()
        val clipboard = requireNotNull(context.getSystemService(android.content.ClipboardManager::class.java))
        var copied = ""
        composeRule.waitUntil(10_000) {
            composeRule.runOnUiThread {
                copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            }
            copied.startsWith("AAP2 transport diagnostics")
        }
        assertTrue(copied.contains("End-to-end availability: not measured"))
        assertTrue(copied.contains("User DNS outstanding="))
        assertTrue(copied.contains("Recent structured history"))
        assertTrue(copied.toByteArray(Charsets.UTF_8).size <= DiagnosticReport.REPORT_BYTES)
        assertFalse(copied.contains(privateCanary))
        assertFalse(copied.contains(profile.username))
        assertFalse(copied.contains(hostFingerprint))
        assertFalse(copied.contains(phoneFingerprint))
        composeRule.runOnUiThread { clipboard.clearPrimaryClip() }
        composeRule.onNodeWithTag("rc3-transport-close").performClick()
        composeRule.onNodeWithTag("a1-details-id").assertTextEquals("ID: $id")

        // Simulate a retry state in the shared UI flow WITHOUT touching the
        // actual foreground service or interrupting the real E2E SSH tunnel.
        val previousState = ConnectionStateHolder.connectionState.value
        try {
            composeRule.runOnUiThread {
                ConnectionStateHolder.setState(ConnectionState.RETRYING)
            }
            composeRule.onNodeWithTag("a1-details-status")
                .assertTextEquals("Reconnecting")
            composeRule.onNodeWithTag("a1-details-close").performClick()
            composeRule.onNodeWithTag("a1-connection-id")
                .assertTextEquals("Connection ID: $id")
            composeRule.onNodeWithTag("a1-main-status")
                .assertTextEquals("Reconnecting…")
            composeRule.onNodeWithTag("a1-disconnect").assertIsDisplayed()
            composeRule.onNodeWithTag("a1-connect").assertDoesNotExist()
            // Only check button visibility; do NOT click Disconnect here.
        } finally {
            composeRule.runOnUiThread {
                ConnectionStateHolder.setState(previousState)
            }
        }
    }
}
