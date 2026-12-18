package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectConnectionState
import com.example.direct.DirectEngineStatus
import com.example.direct.activation.ShizukuStatusSnapshot
import com.example.direct.activation.WirelessAdbDiscoveryState
import com.example.model.AppSettings
import com.example.model.FloatingButtonConfig
import com.example.model.FloatingButtonTriggerMode
import com.example.model.GameProfile
import com.example.model.GestureStroke
import com.example.model.MacroData
import com.example.model.MacroSortOption
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.overlay.OverlayLayoutSafety
import com.example.permissions.DeviceCompatibilityReport
import com.example.permissions.PermissionStatus
import com.example.permissions.PermissionsManager
import com.example.playback.ActiveMacroPlayback
import com.example.playback.PlaybackState
import com.example.recording.RecordingSessionState
import com.example.repository.ProcessRecoveryNotice
import com.example.ui.screens.ActivationCenterScreen
import com.example.ui.screens.DiagnosticsScreen
import com.example.ui.screens.FloatingControlsScreen
import com.example.ui.screens.HelpScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.GameMacroTheme
import com.example.ui.viewmodel.DiagnosticsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h760dp-xxhdpi")
class UiResponsivenessComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val compactReport: DeviceCompatibilityReport =
        PermissionsManager.getCompatibilityReport()

    private fun sampleMacros(): List<MacroData> = listOf(
        MacroData(
            id = 1L,
            name = "Quick Combo",
            strokes = listOf(GestureStroke("s1", 0, 0L, 60L, listOf(TouchPoint(100f, 100f, 0L)))),
            defaultSpeed = 1.5f,
            repeatMode = RepeatMode.ONCE,
            updatedAt = 1_700_000_000_000L,
            lastPlayedAt = 1_700_001_000_000L
        ),
        MacroData(
            id = 2L,
            name = "Farm Loop Ultra",
            strokes = listOf(GestureStroke("s2", 0, 0L, 80L, listOf(TouchPoint(200f, 200f, 0L)))),
            defaultSpeed = 2.0f,
            repeatMode = RepeatMode.INFINITE,
            updatedAt = 1_700_002_000_000L
        )
    )

    private fun scrollLazyColumnToTag(tag: String) {
        composeRule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag))
    }

    private fun scrollLazyColumnToText(text: String) {
        composeRule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text, substring = true))
    }

    @Test
    fun activationCenter_360dp_standardBadgeDoesNotWrap() {
        composeRule.setContent {
            GameMacroTheme {
                Box(modifier = Modifier.width(360.dp).height(760.dp)) {
                    ActivationCenterScreen(
                        directStatus = DirectEngineStatus(),
                        shizukuStatus = ShizukuStatusSnapshot(),
                        wirelessState = WirelessAdbDiscoveryState(),
                        notificationsGranted = true,
                        settings = AppSettings(),
                        onBack = {},
                        onOpenHelp = {},
                        onActivateShizuku = {},
                        onRequestShizukuPermission = {},
                        onOpenShizukuApp = {},
                        onStartWirelessDiscovery = {},
                        onStopWirelessDiscovery = {},
                        onOpenDeveloperOptions = {},
                        onStartPairingNotification = {},
                        onPairWirelessCode = { _, _, _ -> },
                        onReconnectWireless = {},
                        onTestConnection = {},
                        onStopHelper = {},
                        onSetPreferDirectMode = {},
                        onSetAutoFallback = {},
                        onCopiedMessage = {}
                    )
                }
            }
        }

        val badgeNode = composeRule.onNodeWithText("STANDARD")
        badgeNode.assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        val getLayoutAction = badgeNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
        assertTrue(getLayoutAction.action?.invoke(layouts) == true)
        assertEquals("STANDARD pill must stay on 1 line (lineCount)", 1, layouts.first().lineCount)

        val bounds = badgeNode.getUnclippedBoundsInRoot()
        val height = bounds.bottom - bounds.top
        assertTrue("STANDARD pill height ($height) should remain compact single-line height", height <= 28.dp)
        composeRule.onNodeWithTag("activate_help_button").assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun homeScreen_360dp_rendersProfilesRecoveryNoticeAndTouchTargets() {
        var diagnosticsClicked = false
        composeRule.setContent {
            GameMacroTheme {
                Box(modifier = Modifier.width(360.dp).height(760.dp)) {
                    HomeScreen(
                        recentMacros = sampleMacros(),
                        totalMacrosCount = 2,
                        floatingButtonsCount = 1,
                        settings = AppSettings(),
                        permissionStatus = PermissionStatus(overlayGranted = false, accessibilityServiceConnected = false, accessibilityEnabledInSettings = false, notificationsGranted = false),
                        compatibilityReport = compactReport,
                        playbackState = PlaybackState.Idle,
                        activePlaybacks = mapOf(
                            1L to ActiveMacroPlayback(1L, "Quick Combo", 1L, 1, null, 1.5f, 0, 1)
                        ),
                        gameProfiles = listOf(
                            GameProfile(id = 11L, name = "FPS Rush", isActive = true),
                            GameProfile(id = 12L, name = "RPG Daily", isActive = false)
                        ),
                        processRecoveryNotice = ProcessRecoveryNotice("PLAYBACK", "Farm Loop Ultra", 1_700_000_000_000L),
                        recordingState = RecordingSessionState(),
                        isMacroOverlayActive = false,
                        isRecordingOverlayActive = false,
                        onLaunchUnifiedDock = {},
                        onStartRecordingClick = {},
                        onSetDefaultSpeed = {},
                        onSetTurboZeroGap = {},
                        onOpenAccessibilitySettings = {},
                        onOpenOverlaySettings = {},
                        onPlayOrStopMacro = {},
                        onStopAllPlayback = {},
                        onDismissPlaybackError = {},
                        onEditMacro = {},
                        onRenameMacro = { _, _ -> },
                        onDuplicateMacro = {},
                        onExportSingleJson = {},
                        onDeleteMacro = {},
                        onNavigateToLibrary = {},
                        onNavigateToFloating = {},
                        onNavigateToSettings = {},
                        onNavigateToDiagnostics = { diagnosticsClicked = true },
                        onCreateBlankMacro = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("topbar_help_button").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("process_recovery_banner").assertIsDisplayed()

        scrollLazyColumnToTag("launch_unified_dock_button")
        composeRule.onNodeWithTag("launch_unified_dock_button").assertIsDisplayed().assertHeightIsAtLeast(48.dp)

        scrollLazyColumnToTag("record_new_macro_button")
        composeRule.onNodeWithTag("record_new_macro_button").assertIsDisplayed().assertHeightIsAtLeast(48.dp)

        scrollLazyColumnToTag("home_profile_chip_11")
        composeRule.onNodeWithTag("home_profile_chip_11").assertIsDisplayed()

        scrollLazyColumnToTag("home_quick_diagnostics")
        composeRule.onNodeWithTag("home_quick_diagnostics").performClick()
        assertTrue(diagnosticsClicked)
    }

    @Test
    fun settingsScreen_usesOverlayPadLabel_balanced2x2RepeatGrid_echoWarning_and48dpTargets() {
        composeRule.setContent {
            GameMacroTheme {
                Box(modifier = Modifier.width(360.dp).height(760.dp)) {
                    SettingsScreen(
                        settings = AppSettings(liveTouchEchoEnabled = true),
                        permissionStatus = PermissionStatus(overlayGranted = true, accessibilityServiceConnected = false, accessibilityEnabledInSettings = false, notificationsGranted = true),
                        compatibilityReport = compactReport,
                        isForegroundServiceActive = false,
                        onSetDefaultSpeed = {},
                        onSetTurboZeroGap = {},
                        onSetDefaultRepeatMode = {},
                        onSetDefaultRepeatCount = {},
                        onSetPreferredRecordingMode = {},
                        onSetShowTouchTrails = {},
                        onSetLiveTouchEcho = {},
                        onSetVolumeDownStop = {},
                        onSetVolumeUpHoldToRepeat = {},
                        onSetDockAutoHideDelaySec = {},
                        onSetAutoCreateButtonOnQuickSave = {},
                        onSetDefaultButtonAppearance = { _, _, _ -> },
                        onSetPanelCollapsedByDefault = {},
                        onOpenAccessibilitySettings = {},
                        onOpenOverlaySettings = {},
                        onRequestNotificationPermission = {}
                    )
                }
            }
        }

        scrollLazyColumnToTag("settings_repeat_once")
        val onceBounds = composeRule.onNodeWithTag("settings_repeat_once").getUnclippedBoundsInRoot()
        val countBounds = composeRule.onNodeWithTag("settings_repeat_count").getUnclippedBoundsInRoot()
        val infBounds = composeRule.onNodeWithTag("settings_repeat_infinite").getUnclippedBoundsInRoot()
        val holdBounds = composeRule.onNodeWithTag("settings_repeat_hold_to_repeat").getUnclippedBoundsInRoot()
        assertTrue("Once and Count should sit on top row", kotlin.math.abs((onceBounds.top - countBounds.top).value) < 4f)
        assertTrue("Infinite and Hold should sit on bottom row", kotlin.math.abs((infBounds.top - holdBounds.top).value) < 4f)
        assertTrue("Bottom row sits cleanly below top row", infBounds.top > onceBounds.bottom)

        scrollLazyColumnToText("Overlay Pad")
        composeRule.onNodeWithText("Overlay Pad").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("Pad Only").fetchSemanticsNodes().size)

        scrollLazyColumnToTag("settings_live_echo_a11y_warning")
        composeRule.onNodeWithTag("settings_live_echo_a11y_warning").assertIsDisplayed()

        val firstAccentName = com.example.ui.theme.ButtonColorPresets.first().second
        scrollLazyColumnToTag("settings_accent_$firstAccentName")
        composeRule.onNodeWithTag("settings_accent_$firstAccentName").assertHeightIsAtLeast(48.dp)

        scrollLazyColumnToTag("settings_open_diagnostics_btn")
        composeRule.onNodeWithTag("settings_open_diagnostics_btn").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun floatingControls_showsOverlapWarning_triggerModes_profiles_and48dpTargets() {
        val sampleBtns = listOf(
            FloatingButtonConfig(
                id = 1L,
                macroId = 1L,
                label = "ATK",
                posX = 900,
                posY = 1000,
                sizeDp = 56,
                isEnabled = true,
                triggerMode = FloatingButtonTriggerMode.FOLLOW_MACRO
            ),
            FloatingButtonConfig(
                id = 2L,
                macroId = 2L,
                label = "DEF",
                posX = 910,
                posY = 1010,
                sizeDp = 56,
                isEnabled = true,
                triggerMode = FloatingButtonTriggerMode.HOLD_TO_REPEAT
            )
        )
        val overlap = OverlayLayoutSafety.detectLayoutOverlaps(sampleBtns, AppSettings())

        composeRule.setContent {
            GameMacroTheme {
                Box(modifier = Modifier.width(360.dp).height(760.dp)) {
                    FloatingControlsScreen(
                        buttons = sampleBtns,
                        macros = sampleMacros(),
                        settings = AppSettings(),
                        permissionStatus = PermissionStatus(overlayGranted = false, accessibilityServiceConnected = true, accessibilityEnabledInSettings = true, notificationsGranted = true),
                        isMacroOverlayActive = false,
                        gameProfiles = listOf(GameProfile(id = 1L, name = "MOBA Lane", isActive = true)),
                        overlapReport = overlap,
                        onToggleMacroOverlay = {},
                        onOpenOverlaySettings = {},
                        onStopAllPlayback = {},
                        onAddButton = {},
                        onUpdateButton = {},
                        onDeleteButton = {},
                        onResetPositions = {},
                        onUpdateCollapsedByDefault = {},
                        onUpdateDockAutoHideDelaySec = {},
                        onUpdateAutoCreateButtonOnQuickSave = {}
                    )
                }
            }
        }

        scrollLazyColumnToTag("floating_create_profile_btn")
        composeRule.onNodeWithTag("floating_create_profile_btn").assertIsDisplayed().assertHeightIsAtLeast(48.dp)

        scrollLazyColumnToTag("floating_overlap_warning_banner")
        composeRule.onNodeWithTag("floating_overlap_warning_banner").assertIsDisplayed()

        scrollLazyColumnToTag("floating_btn_delete_1")
        composeRule.onNodeWithTag("floating_btn_delete_1").assertHeightIsAtLeast(48.dp)

        scrollLazyColumnToTag("floating_btn_trigger_1_hold_to_repeat")
        composeRule.onNodeWithTag("floating_btn_trigger_1_hold_to_repeat").assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun libraryScreen_supportsBatchSelection_andSixSortOptions() {
        val macros = sampleMacros()
        composeRule.setContent {
            GameMacroTheme {
                Box(modifier = Modifier.width(360.dp).height(760.dp)) {
                    LibraryScreen(
                        macros = macros,
                        searchQuery = "",
                        sortOption = MacroSortOption.RECENT,
                        playbackState = PlaybackState.Idle,
                        onSearchQueryChange = {},
                        onSortOptionChange = {},
                        onPlayOrStopMacro = {},
                        onStopAllPlayback = {},
                        onDismissPlaybackError = {},
                        onEditMacro = {},
                        onRenameMacro = { _, _ -> },
                        onDuplicateMacro = {},
                        onDeleteMacro = {},
                        onImportJson = {},
                        onExportAllJson = {},
                        onExportSingleJson = {},
                        onCreateBlankMacro = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("library_toggle_select_button").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithTag("library_batch_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("library_batch_export_button").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("library_batch_delete_button").assertIsDisplayed().assertHeightIsAtLeast(48.dp)

        // Exit selection mode and verify Sort Menu has all 6 options
        composeRule.onNodeWithTag("library_toggle_select_button").performClick()
        scrollLazyColumnToTag("library_sort_menu_button")
        composeRule.onNodeWithTag("library_sort_menu_button").performClick()
        MacroSortOption.entries.forEach { option ->
            composeRule.onNodeWithText(option.label).assertIsDisplayed()
        }
    }

    @Test
    fun diagnosticsScreen_rendersScrubbedTelemetryCleanlyOn360dp() {
        val diag = DiagnosticsSnapshot(
            appVersionLabel = "v1.3.8 (code 12)",
            androidVersionLabel = "Android 15",
            apiLevel = 35,
            deviceModel = "Google Pixel 8",
            overlayGranted = true,
            accessibilityEnabledInSettings = true,
            accessibilityConnected = false,
            notificationsGranted = true,
            directStatus = DirectEngineStatus(
                state = DirectConnectionState.INACTIVE,
                channel = DirectActivationChannel.NONE
            ),
            activePlaybackEngineLabel = "Standard Accessibility Engine",
            activeMacroCount = 1,
            pausedMacroCount = 1,
            isMacroOverlayActive = false,
            isRecordingOverlayActive = false,
            recordingStatusLabel = "IDLE",
            lastPlaybackError = "Token token=top_secret_val failed in /data/user/0/app/x.apk",
            lastUpdateError = null,
            activeProfileName = "FPS Rush",
            maxSimultaneousStrokes = 10,
            maxGestureDurationMs = 60_000L
        )
        composeRule.setContent {
            GameMacroTheme {
                Box(modifier = Modifier.width(360.dp).height(760.dp)) {
                    DiagnosticsScreen(
                        diagnostics = diag,
                        settings = AppSettings(),
                        onBack = {},
                        onOpenOverlaySettings = {},
                        onOpenAccessibilitySettings = {},
                        onRequestNotificationPermission = {},
                        onOpenActivationCenter = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("diagnostics_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("diagnostics_back_button").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        scrollLazyColumnToTag("diagnostics_last_playback_error")
        composeRule.onNodeWithTag("diagnostics_last_playback_error").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("top_secret_val", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("/data/user/0", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun helpScreen_360dp_stacksTutorialButtonsWithoutOverlap() {
        composeRule.setContent {
            GameMacroTheme {
                Box(modifier = Modifier.width(360.dp).height(760.dp)) {
                    HelpScreen(
                        permissionStatus = PermissionStatus(overlayGranted = true, accessibilityServiceConnected = true, accessibilityEnabledInSettings = true, notificationsGranted = true),
                        compatibilityReport = compactReport,
                        onBack = {},
                        onLaunchUnifiedDock = {},
                        onNavigateToRecord = {},
                        onNavigateToFloating = {},
                        onNavigateToSettings = {},
                        onOpenActivationCenter = {},
                        onOpenAccessibilitySettings = {},
                        onOpenOverlaySettings = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("help_back_button").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        scrollLazyColumnToTag("help_open_direct_button")
        composeRule.onNodeWithTag("help_open_direct_button").assertIsDisplayed()

        scrollLazyColumnToTag("help_action_primary_quick_start")
        val primaryBounds = composeRule.onNodeWithTag("help_action_primary_quick_start").getUnclippedBoundsInRoot()
        composeRule.onNodeWithTag("help_action_primary_quick_start").assertIsDisplayed()

        scrollLazyColumnToTag("help_action_secondary_quick_start")
        val secondaryBounds = composeRule.onNodeWithTag("help_action_secondary_quick_start").getUnclippedBoundsInRoot()
        composeRule.onNodeWithTag("help_action_secondary_quick_start").assertIsDisplayed()
        assertTrue("Secondary tutorial button should stack cleanly below primary on 360dp", secondaryBounds.top >= primaryBounds.bottom)
    }
}
