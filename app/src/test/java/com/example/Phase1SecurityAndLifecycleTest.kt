package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectBinderProvider
import com.example.direct.DirectCapabilities
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngineClient
import com.example.direct.DirectPointerPoint
import com.example.direct.DirectSessionRegistry
import com.example.direct.activation.WirelessAdbActivationManager
import com.example.direct.activation.WirelessAdbDiscoveryManager
import com.example.direct.activation.WirelessPairingActionReceiver
import com.example.direct.activation.WirelessPairingNotificationManager
import com.example.direct.activation.WirelessPairingPhase
import com.example.direct.activation.WirelessPairingService
import com.example.direct.adb.AdbKeyStore
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectMotionEventSink
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.helper.RawTouchStreamSource
import com.example.direct.protocol.DirectIpcProtocol
import com.example.overlay.FloatingOverlayService
import com.example.overlay.OverlayServiceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase1SecurityAndLifecycleTest {

    @After
    fun tearDown() {
        WirelessPairingService.pairingTimeoutOverrideMs = null
        WirelessPairingService.pairingActionOverride = null
        ShadowBinder.reset()
        DirectSessionRegistry.clear()
        OverlayServiceState.setMacroOverlayActive(false)
        OverlayServiceState.setRecordingOverlayActive(false)
    }

    // -------------------------------------------------------------------------
    // HIGH-01: Backup Exclusions & noBackupFilesDir ADB Key Migration
    // -------------------------------------------------------------------------

    @Test
    fun backupRules_andDataExtractionRules_excludeAdbDirectory() {
        val backupXml = findResFile("xml/backup_rules.xml").readText(Charsets.UTF_8)
        val extractionXml = findResFile("xml/data_extraction_rules.xml").readText(Charsets.UTF_8)

        assertTrue(backupXml.contains("""<exclude domain="file" path="adb" />"""))
        assertTrue(extractionXml.contains("""disableIfNoEncryptionCapabilities="true""""))
        assertTrue(extractionXml.contains("<cloud-backup"))
        assertTrue(extractionXml.contains("<device-transfer>"))
        val excludeCount = Regex("""<exclude\s+domain="file"\s+path="adb"\s*/>""").findAll(extractionXml).count()
        assertEquals("adb directory must be excluded from both cloud-backup and device-transfer", 2, excludeCount)
    }

    @Test
    fun adbKeyStore_migratesLegacyFilesDirKeysToNoBackupDirAndDeletesLegacyCopy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacyDir = File(context.filesDir, "adb_test_legacy_${System.nanoTime()}")
        val newDir = File(context.noBackupFilesDir, "adb_test_nobackup_${System.nanoTime()}")
        try {
            val legacyStore = AdbKeyStore(legacyDir)
            val originalIdentity = legacyStore.getOrCreateIdentity()
            legacyStore.markPairedSuccessfully()
            assertTrue(File(legacyDir, AdbKeyStore.PRIVATE_KEY_FILENAME).exists())

            val migratedStore = AdbKeyStore(newDir)
            val didMigrate = migratedStore.migrateFromLegacyDirIfNeeded(legacyDir)

            assertTrue("Migration should report true when moving legacy identity", didMigrate)
            assertTrue("Paired status must be preserved after migration", migratedStore.hasPairedSuccessfully())
            val migratedIdentity = migratedStore.getOrCreateIdentity()
            assertEquals(
                originalIdentity.keyPair.public.encoded.toList(),
                migratedIdentity.keyPair.public.encoded.toList()
            )
            assertEquals(
                originalIdentity.certificate.encoded.toList(),
                migratedIdentity.certificate.encoded.toList()
            )
            assertFalse(
                "Legacy private key must be deleted after migration",
                File(legacyDir, AdbKeyStore.PRIVATE_KEY_FILENAME).exists()
            )
            assertFalse(
                "Legacy adb directory should be removed after migration",
                legacyDir.exists()
            )
        } finally {
            legacyDir.deleteRecursively()
            newDir.deleteRecursively()
        }
    }

    @Test
    fun wirelessAdbActivationManager_usesNoBackupFilesDirForKeys() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacyDir = File(context.filesDir, "adb")
        val noBackupDir = File(context.noBackupFilesDir, "adb")
        legacyDir.deleteRecursively()
        noBackupDir.deleteRecursively()
        val client = DirectEngineClient(ioDispatcher = Dispatchers.IO, heartbeatIntervalMs = 0L)
        try {
            // Seed a legacy key in filesDir/adb to verify constructor auto-migration
            val legacyStore = AdbKeyStore(legacyDir)
            legacyStore.getOrCreateIdentity()
            legacyStore.markPairedSuccessfully()

            val discovery = WirelessAdbDiscoveryManager(context)
            val notifManager = WirelessPairingNotificationManager(context)
            WirelessAdbActivationManager(
                context = context,
                discovery = discovery,
                directEngine = client,
                notificationManager = notifManager
            )
            assertTrue("Migrated paired key must be recognized as ready", discovery.state.value.isPairedKeyReady)
            assertTrue(
                "Migrated key must live under noBackupFilesDir/adb",
                File(noBackupDir, AdbKeyStore.PRIVATE_KEY_FILENAME).exists()
            )
            assertFalse(
                "Legacy filesDir/adb key must be removed",
                File(legacyDir, AdbKeyStore.PRIVATE_KEY_FILENAME).exists()
            )
        } finally {
            client.close()
            legacyDir.deleteRecursively()
            noBackupDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // HIGH-03: WirelessPairingActionReceiver -> WirelessPairingService (no goAsync)
    // -------------------------------------------------------------------------

    @Test
    fun wirelessPairingActionReceiver_delegatesToServiceImmediatelyWithoutGoAsync() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.clearStartedServices()

        val replyIntent = Intent(WirelessPairingActionReceiver.ACTION_SUBMIT_PAIRING_CODE)
        val remoteInput = RemoteInput.Builder(WirelessPairingNotificationManager.KEY_PAIRING_CODE).build()
        val bundle = Bundle().apply {
            putCharSequence(WirelessPairingNotificationManager.KEY_PAIRING_CODE, " 482910 ")
        }
        RemoteInput.addResultsToIntent(arrayOf(remoteInput), replyIntent, bundle)

        val receiver = WirelessPairingActionReceiver()
        receiver.onReceive(app, replyIntent)

        val startedIntent = shadowApp.nextStartedService
        assertNotNull("Receiver must delegate pairing to WirelessPairingService", startedIntent)
        assertEquals(WirelessPairingService::class.java.name, startedIntent.component?.className)
        assertEquals(WirelessPairingService.ACTION_PAIR_AND_ACTIVATE, startedIntent.action)
        assertEquals("482910", startedIntent.getStringExtra(WirelessPairingService.EXTRA_PAIRING_CODE))
    }

    @Test
    fun wirelessPairingService_handlesStartNotStickyCancelAndTimeoutCleanly() {
        val controller = Robolectric.buildService(WirelessPairingService::class.java).create()
        val service = controller.get()

        val cancelIntent = Intent(ApplicationProvider.getApplicationContext(), WirelessPairingService::class.java).apply {
            action = WirelessPairingService.ACTION_CANCEL_PAIRING
        }
        val startMode = service.onStartCommand(cancelIntent, 0, 1)
        assertEquals(android.app.Service.START_NOT_STICKY, startMode)

        // Verify API 34+ shortService timeout callback executes cleanly without throwing
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        controller.destroy()
    }

    @Test
    fun wirelessPairingService_handlesTimeoutCancellationBeforeGenericCancelAndResetsBusyState(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<GameMacroApplication>()
        assertTrue(app.isContainerInitialized)
        val discovery = app.container.directCoordinator.wirelessDiscovery
        val notificationManager = WirelessPairingNotificationManager(app)

        WirelessPairingService.pairingActionOverride = {
            discovery.updatePhaseState(WirelessPairingPhase.PAIRING, "Pairing in progress...")
            delay(10_000L)
        }

        WirelessPairingService.executeBoundedPairing(
            app = app,
            pairingCode = "123456",
            timeoutMs = 120L,
            notificationManager = notificationManager
        )

        val state = discovery.state.value
        assertEquals(
            "TimeoutCancellationException must transition pairing state to FAILED instead of staying stuck",
            WirelessPairingPhase.FAILED,
            state.phase
        )
        assertFalse("Pairing must no longer be busy after timeout", state.isBusy)
        assertTrue(
            "Timeout error must be recorded in state",
            state.lastError?.contains("timed out", ignoreCase = true) == true
        )
    }

    @Test
    fun wirelessPairingService_cooperativeCancellationCleansUpBusyStateAndRethrows(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<GameMacroApplication>()
        assertTrue(app.isContainerInitialized)
        val discovery = app.container.directCoordinator.wirelessDiscovery
        val notificationManager = WirelessPairingNotificationManager(app)
        val enteredLatch = CountDownLatch(1)

        WirelessPairingService.pairingActionOverride = {
            discovery.updatePhaseState(WirelessPairingPhase.CONNECTING_ADB, "Connecting ADB...")
            enteredLatch.countDown()
            delay(10_000L)
        }

        var rethrownCancellation = false
        val job = launch(Dispatchers.IO) {
            try {
                WirelessPairingService.executeBoundedPairing(
                    app = app,
                    pairingCode = "654321",
                    timeoutMs = 10_000L,
                    notificationManager = notificationManager
                )
            } catch (ce: CancellationException) {
                rethrownCancellation = true
                throw ce
            }
        }

        assertTrue("Pairing override should start executing", enteredLatch.await(3, TimeUnit.SECONDS))
        assertTrue("Discovery should be in busy phase before cancel", discovery.state.value.isBusy)
        job.cancel()
        job.join()

        assertTrue("Coroutine CancellationException must not be swallowed", rethrownCancellation)
        assertFalse("Stale busy pairing state must be cleared on cancellation", discovery.state.value.isBusy)
        assertEquals(WirelessPairingPhase.IDLE, discovery.state.value.phase)
    }

    @Test
    fun wirelessPairingService_onStartCommandTimeoutStopsServiceAndClearsBusyState(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<GameMacroApplication>()
        assertTrue(app.isContainerInitialized)
        val discovery = app.container.directCoordinator.wirelessDiscovery

        WirelessPairingService.pairingTimeoutOverrideMs = 100L
        WirelessPairingService.pairingActionOverride = {
            discovery.updatePhaseState(WirelessPairingPhase.PAIRING, "Pairing...")
            delay(10_000L)
        }

        val controller = Robolectric.buildService(WirelessPairingService::class.java).create()
        val service = controller.get()
        val startIntent = Intent(app, WirelessPairingService::class.java).apply {
            action = WirelessPairingService.ACTION_PAIR_AND_ACTIVATE
            putExtra(WirelessPairingService.EXTRA_PAIRING_CODE, "112233")
        }
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(startIntent, 0, 7))

        val shadowService = Shadows.shadowOf(service)
        withTimeout(4_000L) {
            while (!shadowService.isStoppedBySelf) {
                delay(20L)
            }
        }

        assertEquals(WirelessPairingPhase.FAILED, discovery.state.value.phase)
        assertFalse(discovery.state.value.isBusy)
        controller.destroy()
        return@runBlocking
    }

    // -------------------------------------------------------------------------
    // HIGH-07: DirectBinderProvider Permission, Caller Verification & Validation
    // -------------------------------------------------------------------------

    @Test
    fun manifest_protectsDirectBinderProviderAndMarksPairingServiceNonExported() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager
        val pkgInfo = pm.getPackageInfo(
            context.packageName,
            PackageManager.GET_PROVIDERS or PackageManager.GET_SERVICES
        )

        val directProvider = pkgInfo.providers?.firstOrNull {
            it.name == DirectBinderProvider::class.java.name
        }
        assertNotNull("DirectBinderProvider must be declared in manifest", directProvider)
        assertTrue(directProvider!!.exported)
        assertEquals(
            "android.permission.INTERACT_ACROSS_USERS_FULL",
            directProvider.readPermission ?: directProvider.writePermission
        )

        val pairingService = pkgInfo.services?.firstOrNull {
            it.name == WirelessPairingService::class.java.name
        }
        assertNotNull("WirelessPairingService must be declared in manifest", pairingService)
        assertFalse("WirelessPairingService must not be exported", pairingService!!.exported)
    }

    @Test
    fun directBinderProvider_blocksUnauthorizedUidOnAllEntrypoints() {
        val provider = DirectBinderProvider()
        val uri = Uri.parse("content://com.aistudio.gamemacro.kqvnpx.direct.provider/session")
        // Simulate arbitrary third-party app UID (not own UID, not 0, not 2000)
        ShadowBinder.setCallingUid(10999)
        ShadowBinder.setCallingPid(9999)

        assertThrowsSecurityException { provider.call(DirectBinderProvider.METHOD_REGISTER_SESSION, null, Bundle()) }
        assertThrowsSecurityException { provider.query(uri, null, null, null, null) }
        assertThrowsSecurityException { provider.getType(uri) }
        assertThrowsSecurityException { provider.insert(uri, null) }
        assertThrowsSecurityException { provider.delete(uri, null, null) }
        assertThrowsSecurityException { provider.update(uri, null, null, null) }
    }

    @Test
    fun directBinderProvider_validatesBundleInputsAndAcceptsAuthorizedShellHelper() {
        val provider = DirectBinderProvider()
        val token = DirectIpcProtocol.generateSessionToken()
        val shellPid = 4321
        ShadowBinder.setCallingUid(2000) // com.android.shell (ADB / Shizuku)
        ShadowBinder.setCallingPid(shellPid)

        // Spoofed PID rejected
        val spoofedPidRes = provider.call(
            DirectBinderProvider.METHOD_REGISTER_SESSION,
            null,
            Bundle().apply {
                putInt("port", 47821)
                putString("token", token)
                putString("channel", DirectActivationChannel.WIRELESS_ADB.name)
                putInt("pid", 8888)
            }
        )
        assertFalse(spoofedPidRes?.getBoolean("accepted", true) ?: true)

        // NONE channel rejected
        val noneChannelRes = provider.call(
            DirectBinderProvider.METHOD_REGISTER_SESSION,
            null,
            Bundle().apply {
                putInt("port", 47821)
                putString("token", token)
                putString("channel", DirectActivationChannel.NONE.name)
                putInt("pid", shellPid)
            }
        )
        assertFalse(noneChannelRes?.getBoolean("accepted", true) ?: true)

        // Invalid bootId rejected
        val badBootIdRes = provider.call(
            DirectBinderProvider.METHOD_REGISTER_SESSION,
            null,
            Bundle().apply {
                putInt("port", 47821)
                putString("token", token)
                putString("channel", DirectActivationChannel.WIRELESS_ADB.name)
                putInt("pid", shellPid)
                putString("bootId", "bad\nboot;id")
            }
        )
        assertFalse(badBootIdRes?.getBoolean("accepted", true) ?: true)

        // Valid registration accepted
        val okRes = provider.call(
            DirectBinderProvider.METHOD_REGISTER_SESSION,
            null,
            Bundle().apply {
                putInt("port", 47821)
                putString("token", token)
                putString("channel", DirectActivationChannel.WIRELESS_ADB.name)
                putInt("pid", shellPid)
                putString("bootId", "boot-1234-abcd")
            }
        )
        assertTrue(okRes?.getBoolean("accepted", false) == true)
        val session = DirectSessionRegistry.latestSession.value
        assertNotNull(session)
        assertEquals(47821, session?.port)
        assertEquals(token, session?.token)
        assertEquals(2000, session?.uid)
        assertEquals(shellPid, session?.pid)

        // Own app UID also remains authorized
        ShadowBinder.setCallingUid(Process.myUid())
        ShadowBinder.setCallingPid(Binder.getCallingPid())
        assertNull(provider.query(Uri.parse("content://com.aistudio.gamemacro.kqvnpx.direct.provider"), null, null, null, null))
    }

    // -------------------------------------------------------------------------
    // HIGH-08: FloatingOverlayService Shutdown Ordering & Restart Resilience
    // -------------------------------------------------------------------------

    @Test
    fun floatingOverlayService_destroysCleanlyAndSurvivesRestartCycle() {
        val controller1 = Robolectric.buildService(FloatingOverlayService::class.java).create()
        val service1 = controller1.get()
        service1.onStartCommand(
            Intent(ApplicationProvider.getApplicationContext(), FloatingOverlayService::class.java).apply {
                action = FloatingOverlayService.ACTION_STOP_MACRO_OVERLAY
            },
            0,
            1
        )
        controller1.destroy()
        assertFalse(OverlayServiceState.isMacroOverlayActive.value)
        assertFalse(OverlayServiceState.isRecordingOverlayActive.value)

        // Restart cleanly after destruction (simulates process/service restart recovery)
        val controller2 = Robolectric.buildService(FloatingOverlayService::class.java).create()
        controller2.get().onStartCommand(
            Intent(ApplicationProvider.getApplicationContext(), FloatingOverlayService::class.java).apply {
                action = FloatingOverlayService.ACTION_STOP_RECORDING_OVERLAY
            },
            0,
            2
        )
        controller2.destroy()
        assertFalse(OverlayServiceState.isMacroOverlayActive.value)
        assertFalse(OverlayServiceState.isRecordingOverlayActive.value)
    }

    @Test
    fun floatingOverlayService_onDestroyDispatchesStopCaptureBeforeCancellingServiceScope() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<GameMacroApplication>()
        assertTrue(app.isContainerInitialized)

        val token = DirectIpcProtocol.generateSessionToken()
        val stopLatch = CountDownLatch(1)
        val fakeTouchSource = object : RawTouchStreamSource {
            override val calibration = TouchAxisCalibration(
                devicePath = "/dev/input/event9",
                minX = 0,
                maxX = 1079,
                minY = 0,
                maxY = 2399
            )
            override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean = true
            override fun stopReading() {
                stopLatch.countDown()
            }
        }
        val noopSink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "NoopSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean = true
        }
        val injector = DirectTouchInjector(
            sink = noopSink,
            clockMs = { System.nanoTime() / 1_000_000L },
            sleepMs = { }
        )
        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = {
                DirectCapabilities(
                    canCaptureRawTouch = true,
                    canInjectDirectTouch = true,
                    touchDevicePath = "/dev/input/event9",
                    helperUid = 2000,
                    helperPid = 4242,
                    bootId = ""
                )
            },
            touchInjector = injector,
            rawTouchSource = fakeTouchSource
        )
        val port = server.start()
        val engine = app.container.directCoordinator.directEngine
        try {
            val conn = engine.connect(port, token, DirectActivationChannel.WIRELESS_ADB)
            assertTrue("Should connect to loopback DirectHelperServer", conn is DirectConnectResult.Connected)
            val capStart = engine.startCapture(1080, 2400, 0, onFrame = {}, onDisconnected = {})
            assertTrue("Should start passive capture", capStart.isSuccess)
            assertTrue(engine.status.value.isCapturing)

            val controller = Robolectric.buildService(FloatingOverlayService::class.java).create()
            val service = controller.get()
            val field = FloatingOverlayService::class.java.getDeclaredField("isDirectCaptureStreaming")
            field.isAccessible = true
            field.setBoolean(service, true)

            // Trigger Service.onDestroy() which tears down views and cancels serviceScope
            controller.destroy()

            assertFalse("Streaming flag must be cleared on destroy", field.getBoolean(service))
            assertTrue(
                "DirectHelperServer must receive STOP_CAPTURE and invoke stopReading() even after serviceScope.cancel()",
                stopLatch.await(3, TimeUnit.SECONDS)
            )
        } finally {
            engine.disconnect(shutdownHelper = false)
            server.stop()
        }
    }

    private fun assertThrowsSecurityException(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue("Expected SecurityException for unauthorized caller", threw)
    }

    private fun findResFile(relativePath: String): File {
        val candidates = listOf(
            File("src/main/res/$relativePath"),
            File("app/src/main/res/$relativePath")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate resource file $relativePath from ${File(".").absolutePath}")
    }
}
