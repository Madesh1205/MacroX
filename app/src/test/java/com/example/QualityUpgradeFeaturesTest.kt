package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.accessibility.GestureDispatchOutcome
import com.example.database.AppDatabase
import com.example.model.AppSettings
import com.example.model.FloatingButtonConfig
import com.example.model.FloatingButtonTriggerMode
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.overlay.FloatingButtonTapOutcome
import com.example.overlay.FloatingMacroButtonToggleController
import com.example.overlay.OverlayLayoutSafety
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.PlaybackEngine
import com.example.playback.PlaybackState
import com.example.repository.MacroRepository
import com.example.repository.SettingsRepository
import com.example.util.MacroFormatters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class QualityUpgradeFeaturesTest {

    private class FakeControlledDispatcher : GestureBatchDispatcher {
        val dispatchedBatches = CopyOnWriteArrayList<Pair<String, DispatchBatch>>()
        val cancelledMacroIds = CopyOnWriteArrayList<Long>()
        val dispatchCount = AtomicInteger(0)

        override fun isConnected(): Boolean = true
        override fun maxStrokeCount(): Int = 10
        override fun maxGestureDurationMs(): Long = 60_000L

        override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
            return dispatchBatch(batch, "")
        }

        override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
            dispatchedBatches.add(gestureId to batch)
            dispatchCount.incrementAndGet()
            return GestureDispatchOutcome.Completed
        }

        override fun onCancelMacro(macroId: Long, gestureIdPrefix: String) {
            cancelledMacroIds.add(macroId)
        }
    }

    private fun sampleMacro(
        id: Long,
        name: String,
        repeatMode: RepeatMode = RepeatMode.INFINITE
    ): MacroData = MacroData(
        id = id,
        name = name,
        strokes = listOf(
            GestureStroke(
                id = "stroke-$id",
                fingerId = 0,
                startTimeMs = 0L,
                durationMs = 45L,
                points = listOf(TouchPoint(200f, 300f, 0L)),
                gestureType = GestureType.TAP
            )
        ),
        repeatMode = repeatMode,
        repeatCount = 2
    )

    @Test
    fun macroFormatters_deduplicatesDeviceModel_formatsConsistently_andScrubsSecrets() {
        assertEquals("Samsung SM-S918B", MacroFormatters.formatDeviceModel("samsung", "SM-S918B"))
        assertEquals("Samsung Galaxy S24", MacroFormatters.formatDeviceModel("Samsung", "Samsung Galaxy S24"))
        assertEquals("Google Pixel 9", MacroFormatters.formatDeviceModel("Google", "Pixel 9"))

        assertEquals("0 macros", MacroFormatters.formatMacroCount(0))
        assertEquals("1 macro", MacroFormatters.formatMacroCount(1))
        assertEquals("3 macros", MacroFormatters.formatMacroCount(3))
        assertEquals("1 action", MacroFormatters.formatActionCount(1))
        assertEquals("4 actions", MacroFormatters.formatActionCount(4))
        assertEquals("1.0x", MacroFormatters.formatSpeed(1.0f))
        assertEquals("2.5x", MacroFormatters.formatSpeed(2.5f))
        assertEquals("1.5s", MacroFormatters.formatDuration(1500L))

        val leaked = "Failed token=abc123SECRET Authorization: Bearer topSecretJwt at 192.168.1.42:5555 in /data/user/0/com.example/files/a.apk"
        val scrubbed = MacroFormatters.scrubDiagnosticsText(leaked).orEmpty()
        assertFalse(scrubbed.contains("abc123SECRET"))
        assertFalse(scrubbed.contains("topSecretJwt"))
        assertFalse(scrubbed.contains("192.168.1.42"))
        assertFalse(scrubbed.contains("/data/user/0"))
        assertTrue(scrubbed.contains("[redacted]"))

        val extendedLeak = buildString {
            append("connect [fe80::1%wlan0]:5555 2001:0db8:85a3:0000:0000:8a2e:0370:7334 ")
            append("https://api.example.com/dl?token=tokVal99&key=kVal88&code=123456&secret=secVal77 ")
            append("{\"access_token\":\"jsonTok999\",\"pairing_code\":\"654321\"} ")
            append("AIzaSyD1234567890abcdefghij123456 sk-live1234567890abcd ghp_1234567890abcdefghij123456 ")
            append("WIFI:T:ADB;S:adb-1234;P:998877;; adb-pixel9._adb-tls-pairing._tcp.local ")
            append("C:\\Users\\Alice\\Desktop\\macro.json /storage/emulated/0/Download/macro.apk")
        }
        val extendedScrubbed = MacroFormatters.scrubDiagnosticsText(extendedLeak, maxLength = 600).orEmpty()
        listOf(
            "fe80::1", "wlan0", "2001:0db8",
            "tokVal99", "kVal88", "123456", "secVal77",
            "jsonTok999", "654321",
            "AIzaSyD", "sk-live12345", "ghp_12345",
            "WIFI:T:ADB", "998877", "adb-pixel9",
            "Alice", "/storage/emulated/0"
        ).forEach { secret ->
            assertFalse("Sensitive substring '$secret' must be redacted from: $extendedScrubbed", extendedScrubbed.contains(secret))
        }
    }

    @Test
    fun overlayLayoutSafety_detectsAndResolvesDockAndButtonOverlaps() {
        val settings = AppSettings() // dockPosY = UNINITIALIZED_DOCK_POS_Y (-1)
        val (dockX, dockY) = OverlayLayoutSafety.resolveSafeDockCoordinates(
            settings = settings,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 2.75f,
            dockWidthPx = 420,
            dockHeightPx = 140
        )
        assertTrue("Dock X must stay inside horizontal margin", dockX >= 20)
        assertTrue("Dock Y must resolve safely away from top status/headers", dockY >= 200)

        val dockBox = OverlayLayoutSafety.estimateDockBox(settings, 1080, 2400, 2.75f)
        val overlappingButtons = listOf(
            FloatingButtonConfig(
                id = 1L,
                macroId = 10L,
                label = "A",
                posX = dockBox.left + 8,
                posY = dockBox.top + 8,
                sizeDp = 56,
                isEnabled = true
            ),
            FloatingButtonConfig(
                id = 2L,
                macroId = 11L,
                label = "B",
                posX = dockBox.left + 14,
                posY = dockBox.top + 12,
                sizeDp = 56,
                isEnabled = true
            )
        )
        val beforeReport = OverlayLayoutSafety.detectLayoutOverlaps(overlappingButtons, settings, 1080, 2400, 2.75f)
        assertTrue(beforeReport.hasDockOverlap)
        assertTrue(beforeReport.hasAnyOverlap)

        val arranged = OverlayLayoutSafety.planSafePositionsForButtons(overlappingButtons, settings, 1080, 2400, 2.75f)
        val afterReport = OverlayLayoutSafety.detectLayoutOverlaps(arranged, settings, 1080, 2400, 2.75f)
        assertFalse("Auto-arranged buttons must not overlap the dock", afterReport.hasDockOverlap)
        assertFalse("Auto-arranged buttons must not overlap each other", afterReport.hasAnyOverlap)
    }

    @Test
    fun playbackEngine_supportsPauseResume_andIndependentPerMacroStop() = runBlocking {
        val dispatcher = FakeControlledDispatcher()
        val engine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)

        val macroA = sampleMacro(id = 101L, name = "Macro A")
        val macroB = sampleMacro(id = 202L, name = "Macro B")

        assertTrue(engine.startMacro(macroA, 1080, 2400, buttonId = 1L, allowConcurrentMacros = true))
        assertTrue(engine.startMacro(macroB, 1080, 2400, buttonId = 2L, allowConcurrentMacros = true))

        val bothRunningDeadline = System.currentTimeMillis() + 3000L
        while ((dispatcher.dispatchedBatches.count { it.first.contains("101") } < 1 ||
                dispatcher.dispatchedBatches.count { it.first.contains("202") } < 1) &&
            System.currentTimeMillis() < bothRunningDeadline
        ) {
            Thread.sleep(20)
        }
        assertTrue(engine.isPlayingMacro(101L))
        assertTrue(engine.isPlayingMacro(202L))

        // Pause ONLY Macro A
        assertTrue(engine.pauseMacro(101L))
        assertTrue(engine.isPausedMacro(101L))
        assertFalse(engine.isPausedMacro(202L))
        assertTrue("Pausing must invoke cancel for active strokes on paused macro", dispatcher.cancelledMacroIds.contains(101L))

        val countAWhenPaused = dispatcher.dispatchedBatches.count { it.first.contains("101") }
        Thread.sleep(160)
        assertEquals("Paused Macro A must not dispatch while paused", countAWhenPaused, dispatcher.dispatchedBatches.count { it.first.contains("101") })

        // Stop ONLY Macro B; Macro A must remain active/paused
        assertTrue(engine.stopMacro(202L))
        assertFalse(engine.isPlayingMacro(202L))
        assertTrue(engine.isPlayingMacro(101L))
        assertTrue(engine.isPausedMacro(101L))

        // Resume Macro A and confirm dispatches continue
        assertTrue(engine.resumeMacro(101L))
        assertFalse(engine.isPausedMacro(101L))
        val resumedDeadline = System.currentTimeMillis() + 2000L
        while (dispatcher.dispatchedBatches.count { it.first.contains("101") } <= countAWhenPaused &&
            System.currentTimeMillis() < resumedDeadline
        ) {
            Thread.sleep(20)
        }
        assertTrue(dispatcher.dispatchedBatches.count { it.first.contains("101") } > countAWhenPaused)

        engine.stopAll()
        assertFalse(engine.isPlayingAny())
    }

    @Test
    fun buttonTriggerModeOverride_changesHoldMacroToSingleOrToggleBehavior() {
        val dispatcher = FakeControlledDispatcher()
        val engine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)
        val controller = FloatingMacroButtonToggleController(engine)

        val holdMacro = sampleMacro(id = 303L, name = "Hold Macro", repeatMode = RepeatMode.HOLD_TO_REPEAT)
        val triggerMode = FloatingButtonTriggerMode.TOGGLE
        val toggleOverride = when (triggerMode) {
            FloatingButtonTriggerMode.FOLLOW_MACRO -> null
            FloatingButtonTriggerMode.TOGGLE -> RepeatMode.INFINITE
            FloatingButtonTriggerMode.HOLD_TO_REPEAT -> RepeatMode.HOLD_TO_REPEAT
        }
        assertEquals(RepeatMode.INFINITE, toggleOverride)

        controller.onButtonPressDown(buttonId = 7L, macroId = holdMacro.id)
        val startOutcome = controller.onButtonTapped(
            buttonId = 7L,
            macro = holdMacro,
            targetWidth = 1080,
            targetHeight = 2400,
            turboZeroGap = false,
            repeatModeOverride = toggleOverride
        )
        assertEquals(FloatingButtonTapOutcome.STARTED, startOutcome)
        assertTrue(engine.isPlayingMacro(303L))

        controller.onButtonPressDown(buttonId = 7L, macroId = holdMacro.id)
        val stopOutcome = controller.onButtonTapped(
            buttonId = 7L,
            macro = holdMacro,
            targetWidth = 1080,
            targetHeight = 2400,
            turboZeroGap = false,
            repeatModeOverride = toggleOverride
        )
        assertEquals(FloatingButtonTapOutcome.STOPPED, stopOutcome)
        assertFalse(engine.isPlayingMacro(303L))
    }

    @Test
    fun settingsRepository_processDeathRecoveryNotice_isConsumedOnceWithoutAutoReplay() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SettingsRepository(context)
        repo.clearRuntimeSessionActive()
        assertNull(repo.consumeInterruptedRuntimeRecovery())

        repo.markRuntimeSessionActive("PLAYBACK", "Farm Loop")
        val notice = repo.consumeInterruptedRuntimeRecovery()
        assertNotNull("Interrupted runtime marker must surface recovery notice", notice)
        assertEquals("PLAYBACK", notice!!.kind)
        assertEquals("Farm Loop", notice.label)

        assertNull("Consuming notice once must clear it to avoid duplicate banners", repo.consumeInterruptedRuntimeRecovery())
    }

    @Test
    fun repository_batchDeleteBatchExportAndGameProfiles_workTransactionally() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MacroRepository(
                macroDao = db.macroDao(),
                floatingButtonDao = db.floatingButtonDao(),
                database = db,
                gameProfileDao = db.gameProfileDao()
            )
            val m1 = repo.saveMacro(sampleMacro(0L, "Combo One"))
            val m2 = repo.saveMacro(sampleMacro(0L, "Combo Two"))
            val m3 = repo.saveMacro(sampleMacro(0L, "Combo Three"))

            val b1 = repo.saveFloatingButton(
                FloatingButtonConfig(
                    macroId = m1,
                    label = "C1",
                    posX = 100,
                    posY = 200,
                    triggerMode = FloatingButtonTriggerMode.TOGGLE
                )
            )

            // Save Profile P1 capturing b1 + speed 2.0x
            val settingsP1 = AppSettings(defaultPlaybackSpeed = 2.0f, turboZeroGapEnabled = true)
            val p1Id = repo.createGameProfileFromCurrentSetup("Shooter Setup", settingsP1)

            // Modify live setup (delete b1, add b2 on m2), save Profile P2
            repo.deleteFloatingButton(b1)
            repo.saveFloatingButton(
                FloatingButtonConfig(
                    macroId = m2,
                    label = "RPG",
                    posX = 240,
                    posY = 480,
                    triggerMode = FloatingButtonTriggerMode.HOLD_TO_REPEAT
                )
            )
            val settingsP2 = AppSettings(defaultPlaybackSpeed = 1.0f, turboZeroGapEnabled = false)
            val p2Id = repo.createGameProfileFromCurrentSetup("RPG Setup", settingsP2)

            // Switch back to Profile P1 -> button layout & settings must restore P1
            val activatedP1 = repo.activateGameProfile(p1Id)
            assertNotNull(activatedP1)
            assertEquals(2.0f, activatedP1!!.defaultSpeed, 0.001f)
            assertTrue(activatedP1.turboZeroGapEnabled)
            val restoredButtons = repo.getAllFloatingButtonsOnce()
            assertEquals(1, restoredButtons.size)
            assertEquals("C1", restoredButtons.single().label)
            assertEquals(FloatingButtonTriggerMode.TOGGLE, restoredButtons.single().triggerMode)

            // Switch to P2 -> active flag flips cleanly
            val activatedP2 = repo.activateGameProfile(p2Id)
            assertNotNull(activatedP2)
            assertEquals(1, repo.getAllFloatingButtonsOnce().size)
            assertEquals("RPG", repo.getAllFloatingButtonsOnce().single().label)
            assertEquals(1, repo.getAllGameProfilesOnce().count { it.isActive })

            // Authoritative profile rename via repository
            assertTrue(repo.renameGameProfile(p1Id, "Arena Shooter"))
            assertEquals("Arena Shooter", repo.getAllGameProfilesOnce().first { it.id == p1Id }.name)

            // Selective export exports ONLY m1 + m3
            val selectedJson = repo.exportMacrosJson(listOf(m1, m3))
            assertTrue(selectedJson.contains("Combo One"))
            assertTrue(selectedJson.contains("Combo Three"))
            assertFalse(selectedJson.contains("Combo Two"))

            // Batch delete deletes m1 + m2 while preserving m3
            val deletedCount = repo.deleteMacros(listOf(m1, m2))
            assertEquals(2, deletedCount)
            assertNull(repo.getMacroById(m1))
            assertNull(repo.getMacroById(m2))
            assertNotNull(repo.getMacroById(m3))
        } finally {
            db.close()
        }
    }
}
