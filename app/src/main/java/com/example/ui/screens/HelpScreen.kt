package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.direct.DirectEngineStatus
import com.example.permissions.DeviceCompatibilityReport
import com.example.permissions.PermissionStatus
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.MacroXIcons
import com.example.ui.components.PermissionStatusRow
import com.example.ui.components.PrimaryPurpleButton
import com.example.ui.components.SecondaryButton
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

enum class HelpTopic(val label: String) {
    ALL("All"),
    QUICK_START("Quick Start"),
    RECORDING("Recording"),
    HOLD_TURBO("Hold & Turbo"),
    DIRECT_MODE("Direct Mode"),
    TROUBLESHOOTING("FAQ")
}

private data class TutorialStep(
    val title: String,
    val detail: String
)

private data class TutorialSection(
    val id: String,
    val topic: HelpTopic,
    val title: String,
    val subtitle: String,
    val badge: String,
    val badgeColor: Color,
    val icon: ImageVector,
    val steps: List<TutorialStep>,
    val tip: String? = null,
    val primaryActionLabel: String? = null,
    val secondaryActionLabel: String? = null
)

private data class HelpFaqItem(
    val id: String,
    val question: String,
    val answer: String,
    val relatedTopic: HelpTopic
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HelpScreen(
    initialTopicName: String = HelpTopic.ALL.name,
    permissionStatus: PermissionStatus,
    compatibilityReport: DeviceCompatibilityReport,
    directStatus: DirectEngineStatus = DirectEngineStatus(),
    onBack: () -> Unit,
    onLaunchUnifiedDock: () -> Unit,
    onNavigateToRecord: () -> Unit,
    onNavigateToFloating: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onOpenActivationCenter: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit
) {
    BackHandler(onBack = onBack)
    val parsedInitialTopic = remember(initialTopicName) {
        HelpTopic.entries.firstOrNull { it.name.equals(initialTopicName, ignoreCase = true) }
            ?: HelpTopic.ALL
    }
    var selectedTopic by rememberSaveable(parsedInitialTopic) {
        mutableStateOf(
            if (!BuildConfig.DIRECT_MODE_ENABLED && parsedInitialTopic == HelpTopic.DIRECT_MODE) {
                HelpTopic.ALL
            } else {
                parsedInitialTopic
            }
        )
    }

    val expandedFaqs = remember(parsedInitialTopic) {
        mutableStateMapOf<String, Boolean>().apply {
            put("wireless_failed", parsedInitialTopic == HelpTopic.DIRECT_MODE || parsedInitialTopic == HelpTopic.ALL)
            put("shizuku_stuck", parsedInitialTopic == HelpTopic.DIRECT_MODE)
        }
    }

    val availableTopics = remember {
        HelpTopic.entries.filter { topic ->
            BuildConfig.DIRECT_MODE_ENABLED || topic != HelpTopic.DIRECT_MODE
        }
    }

    val sections = remember(compatibilityReport.supportsAccessibilityMotionCapture) {
        buildList {
            add(
                TutorialSection(
                    id = "quick_start",
                    topic = HelpTopic.QUICK_START,
                    title = "Quick Start: Record & Replay in 4 Steps",
                    subtitle = "Works immediately in Standard Mode — no PC or root required.",
                    badge = "START HERE",
                    badgeColor = StatusSuccess,
                    icon = Icons.Default.PlayArrow,
                    steps = listOf(
                        TutorialStep(
                            title = "Enable Accessibility & Overlay Permissions",
                            detail = "Grant both permissions in the checklist above so MacroX can show the floating dock over your game and replay recorded touches."
                        ),
                        TutorialStep(
                            title = "Launch the Unified Floating Dock",
                            detail = "Tap Launch Floating Dock on Home (or toggle it in the Floating tab), then switch to your game."
                        ),
                        TutorialStep(
                            title = "Record & Quick-Save Your Macro",
                            detail = "Tap the red Record circle on the dock, perform your taps or swipes, and tap the green Checkmark to quick-save."
                        ),
                        TutorialStep(
                            title = "Play, Assign, or Hide to Edge",
                            detail = "Tap Play on the dock, tap the auto-created floating circle button, or tap the left chevron to tuck the dock to the screen edge."
                        )
                    ),
                    tip = "Every time you quick-save, MacroX can automatically drop a ready-to-use floating trigger button on screen (toggleable in Floating Controls).",
                    primaryActionLabel = "Launch Floating Dock",
                    secondaryActionLabel = "Open Record Tab"
                )
            )

            add(
                TutorialSection(
                    id = "recording_guide",
                    topic = HelpTopic.RECORDING,
                    title = "Recording, REC vs GAME Mode & Live Echo",
                    subtitle = if (compatibilityReport.supportsAccessibilityMotionCapture) {
                        "Your device runs API ${compatibilityReport.apiLevel} and supports both Overlay Pad and Android 14+ Motion Capture."
                    } else {
                        "Your device runs API ${compatibilityReport.apiLevel}: Standard Mode uses the Overlay Touch Pad."
                    },
                    badge = "CAPTURE",
                    badgeColor = BrightPurple,
                    icon = MacroXIcons.FiberManualRecordFilled,
                    steps = listOf(
                        TutorialStep(
                            title = "Switch Between REC and GAME Anytime",
                            detail = "While the recording bar is open, tap the GAME pill to pass touches directly to your game without recording (e.g., to open a shop or navigate menus). Tap REC to resume capturing."
                        ),
                        TutorialStep(
                            title = "Live Touch Echo (Standard Mode)",
                            detail = "With Live Touch Echo enabled in Settings, each tap or swipe you perform on the pad is echoed to the game right away (~30–80ms) so menus react as you record."
                        ),
                        TutorialStep(
                            title = "Pause, Cancel, or Edit Timeline",
                            detail = "Use the Pause button mid-combo to reposition without losing recorded strokes. After saving, open any macro in Library to adjust tap coordinates or delays in the Editor."
                        )
                    ),
                    primaryActionLabel = "Go to Record Tab",
                    secondaryActionLabel = "Capture Settings"
                )
            )

            add(
                TutorialSection(
                    id = "hold_and_turbo",
                    topic = HelpTopic.HOLD_TURBO,
                    title = "Floating Buttons, Hold-to-Repeat & 20x Turbo",
                    subtitle = "Dial in rapid firing, finger-hold loops, and instant hardware stops.",
                    badge = "PLAYBACK",
                    badgeColor = ElectricPurple,
                    icon = MacroXIcons.LayersFilled,
                    steps = listOf(
                        TutorialStep(
                            title = "Open the Dock Quick Drawer",
                            detail = "Tap the macro pill on the floating dock (e.g., 'Macro 1 · 1x') to switch macros, pick 1x–20x speed, toggle ⚡ TURBO, or change Loop Mode (Once, Count, Infinite, Hold)."
                        ),
                        TutorialStep(
                            title = "Use Hold-to-Repeat",
                            detail = "Set Loop Mode to Hold (in the Dock Drawer, Button Config, or Settings). Press and hold the Play button or any floating circle button to repeat continuously until you release."
                        ),
                        TutorialStep(
                            title = "Volume Up Hold-to-Repeat (Game Safe)",
                            detail = "If a game cancels screen taps while your finger stays held on an overlay button, enable 'Volume Up Hold-to-Repeat' in Settings and hold hardware Volume Up instead."
                        ),
                        TutorialStep(
                            title = "Volume Down Emergency Stop",
                            detail = "Press hardware Volume Down—or tap Stop All in the persistent notification—to immediately halt looping macros."
                        )
                    ),
                    tip = "⚡ Turbo Zero-Gap combines rapid sequential taps into a single batch and removes the 120ms gap between loops. Actual click rate still depends on your game's frame rate.",
                    primaryActionLabel = "Configure Floating Buttons",
                    secondaryActionLabel = "Playback Settings"
                )
            )

            if (BuildConfig.DIRECT_MODE_ENABLED) {
                add(
                    TutorialSection(
                        id = "direct_wireless",
                        topic = HelpTopic.DIRECT_MODE,
                        title = "Direct Mode: Wireless Debugging (6-Digit Code)",
                        subtitle = "No PC and no Shizuku app required on Android 11+ (requires Wi-Fi).",
                        badge = "RECOMMENDED",
                        badgeColor = StatusSuccess,
                        icon = MacroXIcons.Memory,
                        steps = listOf(
                            TutorialStep(
                                title = "Open Direct Mode -> Wireless ADB",
                                detail = "Go to Activation Center from Home or tap STD on the floating dock, then choose the Wireless ADB tab."
                            ),
                            TutorialStep(
                                title = "Start Pairing Notification & Open Developer Options",
                                detail = "Tap 'Show Pairing Notification & Open Settings', turn ON Wireless debugging, then tap 'Pair device with pairing code' so the 6-digit code appears."
                            ),
                            TutorialStep(
                                title = "Enter the 6 Digits Without Leaving the Popup",
                                detail = "Keep the 6-digit popup open on screen! Pull down your notification shade, expand the MacroX Wireless Pairing notification, type the 6 digits, and press Send (or use Split Screen)."
                            ),
                            TutorialStep(
                                title = "Automatic Connect & Activation",
                                detail = "Once pairing succeeds, MacroX automatically pairs, connects, and launches Direct Helper right away (STD switches to DIRECT)."
                            )
                        ),
                        tip = "Android generates a brand-new 6-digit code and port the moment you close or switch away from the popup—that's why using the notification reply or Split Screen is essential.",
                        primaryActionLabel = "Open Activation Center"
                    )
                )

                add(
                    TutorialSection(
                        id = "direct_shizuku_usb",
                        topic = HelpTopic.DIRECT_MODE,
                        title = "Direct Mode: Shizuku & USB ADB Alternatives",
                        subtitle = "Two more ways to unlock passive raw capture & zero-delay direct injection.",
                        badge = "DIRECT ALT",
                        badgeColor = BrightPurple,
                        icon = MacroXIcons.Memory,
                        steps = listOf(
                            TutorialStep(
                                title = "Method A — Shizuku",
                                detail = "1) Open Shizuku and start its service first. 2) On Realme / OPPO (ColorOS), turn ON 'Disable permission monitoring' in Developer Options; on Xiaomi (MIUI/HyperOS), turn ON 'USB debugging (Security settings)'. 3) Return to Activation Center -> Shizuku tab, tap Grant Shizuku Permission -> Allow all the time, then tap Activate via Shizuku."
                            ),
                            TutorialStep(
                                title = "Method B — USB ADB (PC)",
                                detail = "1) Enable USB Debugging on your phone and plug into a PC. 2) Open Activation Center -> USB ADB tab and copy the 1-line adb shell command. 3) Run it in your PC terminal to launch Direct Helper."
                            )
                        ),
                        primaryActionLabel = "Open Activation Center"
                    )
                )
            }
        }
    }

    val faqs = remember {
        buildList {
            if (BuildConfig.DIRECT_MODE_ENABLED) {
                add(
                    HelpFaqItem(
                        id = "wireless_failed",
                        question = "Why does my 6-digit Wireless Debugging code say Failed?",
                        answer = "On Android, closing the 'Pair with device' dialog or switching back to MacroX immediately invalidates the 6-digit pairing code and changes the port. Always keep the 6-digit dialog open on screen, pull down the notification shade, and type the code into the MacroX Pairing Notification (or run MacroX and Settings in Split Screen). Make sure Wi-Fi stays connected and no extra spaces are typed.",
                        relatedTopic = HelpTopic.DIRECT_MODE
                    )
                )
                add(
                    HelpFaqItem(
                        id = "shizuku_stuck",
                        question = "Why is Shizuku not activating or stuck connecting?",
                        answer = "Open the Shizuku app and verify it says 'Shizuku is running' at the top. Then check: 1) On Realme / OPPO (ColorOS), enable 'Disable permission monitoring' at the bottom of Developer Options; on MIUI/HyperOS enable 'USB debugging (Security settings)'. 2) Set both Shizuku and MacroX battery optimization to Unrestricted. 3) If you previously tapped Deny, open Shizuku -> Authorized applications and enable MacroX manually.",
                        relatedTopic = HelpTopic.DIRECT_MODE
                    )
                )
                add(
                    HelpFaqItem(
                        id = "direct_reboot",
                        question = "Why did Direct Mode turn off after restarting my phone?",
                        answer = "Android clears all ADB / shell background helpers on reboot for security. MacroX safely switches back to Standard Mode automatically so your macros keep working, and you can tap Reconnect Saved Direct Mode in Activation Center without re-pairing (after turning Wireless Debugging back on).",
                        relatedTopic = HelpTopic.DIRECT_MODE
                    )
                )
            }
            add(
                HelpFaqItem(
                    id = "hold_cancelled_in_game",
                    question = "Why does my game stop Hold-to-Repeat while I hold a floating button?",
                    answer = "Some games ignore or cancel Accessibility gesture injections whenever your finger is physically touching an overlay on screen. Turn on 'Volume Up Hold-to-Repeat' in Settings and hold hardware Volume Up instead, or activate Direct Mode.",
                    relatedTopic = HelpTopic.HOLD_TURBO
                )
            )
            add(
                HelpFaqItem(
                    id = "overlay_pad_api29_33",
                    question = "Why does Android 10–13 show an Overlay Touch Pad while recording?",
                    answer = "Android only introduced background Accessibility motion capture in Android 14 (API 34). In Standard Mode on Android 10–13, MacroX records through a transparent Overlay Touch Pad (enable Live Touch Echo in Settings to pass taps through as you record), or activate Direct Mode for passive hardware capture.",
                    relatedTopic = HelpTopic.RECORDING
                )
            )
            add(
                HelpFaqItem(
                    id = "dock_auto_hide",
                    question = "How do I bring back the dock after it hides to the screen edge?",
                    answer = "Look for the small purple translucent tab along the left or right edge of your screen and tap it once to expand the full dock. You can drag the edge tab up or down anytime, or change the auto-hide timer in Floating Controls.",
                    relatedTopic = HelpTopic.QUICK_START
                )
            )
        }
    }

    val visibleSections = remember(sections, selectedTopic) {
        if (selectedTopic == HelpTopic.ALL) {
            sections
        } else {
            sections.filter { it.topic == selectedTopic }
        }
    }

    val visibleFaqs = remember(faqs, selectedTopic) {
        when (selectedTopic) {
            HelpTopic.ALL, HelpTopic.TROUBLESHOOTING -> faqs
            else -> faqs.filter { it.relatedTopic == selectedTopic }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Top Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("help_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                tint = TextPrimary
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Tutorial & Help",
                                style = MaterialTheme.typography.titleLarge,
                                color = TextPrimary
                            )
                            Text(
                                text = "Step-by-step guide to recording, playback & Direct Mode",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Spacer(Modifier.width(8.dp))

                    Surface(
                        shape = RoundedCornerShape(50),
                        color = PurpleSubtle,
                        border = BorderStroke(1.dp, ElectricPurple.copy(alpha = 0.5f))
                    ) {
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.labelMedium,
                            color = BrightPurple,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            // Live Setup Readiness Checklist Card
            item {
                val isCoreReady = permissionStatus.isPlaybackReady && permissionStatus.overlayGranted
                MacroStatusCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("help_readiness_card"),
                    containerColor = SurfacePrimary,
                    borderColor = if (isCoreReady) {
                        StatusSuccess.copy(alpha = 0.5f)
                    } else {
                        ElectricPurple.copy(alpha = 0.5f)
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Setup Checklist",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = if (isCoreReady) {
                                    "All core permissions ready — launch the Floating Dock to start."
                                } else {
                                    "Complete the required steps below before opening your game."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    PermissionStatusRow(
                        title = "1. Accessibility Service",
                        subtitle = if (permissionStatus.isPlaybackReady) {
                            "Enabled · Tap playback & Volume-Down stop ready"
                        } else {
                            "Required to replay macros over games"
                        },
                        isGranted = permissionStatus.isPlaybackReady,
                        actionLabel = if (permissionStatus.isPlaybackReady) null else "Enable",
                        onActionClick = onOpenAccessibilitySettings,
                        testTag = "help_enable_accessibility_button"
                    )

                    Spacer(Modifier.height(10.dp))

                    PermissionStatusRow(
                        title = "2. Display Over Other Apps",
                        subtitle = if (permissionStatus.overlayGranted) {
                            "Granted · Floating dock & buttons ready"
                        } else {
                            "Required to show the dock above games"
                        },
                        isGranted = permissionStatus.overlayGranted,
                        actionLabel = if (permissionStatus.overlayGranted) null else "Enable",
                        onActionClick = onOpenOverlaySettings,
                        testTag = "help_enable_overlay_button"
                    )

                    if (BuildConfig.DIRECT_MODE_ENABLED) {
                        Spacer(Modifier.height(10.dp))
                        PermissionStatusRow(
                            title = "3. Direct Mode (Optional)",
                            subtitle = if (directStatus.isActive) {
                                "Active via ${directStatus.channel.label}"
                            } else {
                                "Passive capture & zero-delay direct injection"
                            },
                            isGranted = directStatus.isActive,
                            statusLabel = if (directStatus.isActive) "Active" else "Optional",
                            actionLabel = if (directStatus.isActive) "Settings" else "Enable",
                            onActionClick = onOpenActivationCenter,
                            testTag = "help_open_direct_button"
                        )
                    }

                    if (isCoreReady) {
                        Spacer(Modifier.height(14.dp))
                        PrimaryPurpleButton(
                            text = "Launch Floating Dock",
                            icon = MacroXIcons.LayersFilled,
                            onClick = onLaunchUnifiedDock,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("help_launch_dock_button")
                        )
                    }
                }
            }

            // Topic Filter Chips
            item {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    availableTopics.forEach { topic ->
                        val selected = selectedTopic == topic
                        FilterChip(
                            selected = selected,
                            onClick = { selectedTopic = topic },
                            label = { Text(topic.label, maxLines = 1, softWrap = false) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = PurpleSubtle,
                                selectedLabelColor = BrightPurple,
                                containerColor = SurfacePrimary,
                                labelColor = TextSecondary
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("help_filter_${topic.name.lowercase()}")
                        )
                    }
                }
            }

            // Step-by-Step Tutorial Sections
            itemsIndexed(visibleSections, key = { _, section -> section.id }) { _, section ->
                TutorialSectionCard(
                    section = section,
                    onPrimaryAction = when (section.id) {
                        "quick_start" -> onLaunchUnifiedDock
                        "recording_guide" -> onNavigateToRecord
                        "hold_and_turbo" -> onNavigateToFloating
                        "direct_wireless", "direct_shizuku_usb" -> onOpenActivationCenter
                        else -> null
                    },
                    onSecondaryAction = when (section.id) {
                        "quick_start" -> onNavigateToRecord
                        "recording_guide", "hold_and_turbo" -> onNavigateToSettings
                        else -> null
                    }
                )
            }

            // Troubleshooting / FAQ Section
            if (visibleFaqs.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "TROUBLESHOOTING & FAQ",
                            style = MaterialTheme.typography.labelMedium,
                            color = TextMuted
                        )
                        Text(
                            text = "Tap any question below to expand the solution.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }

                itemsIndexed(visibleFaqs, key = { _, faq -> faq.id }) { _, faq ->
                    val expanded = expandedFaqs[faq.id] == true
                    FaqAccordionCard(
                        faq = faq,
                        expanded = expanded,
                        onToggle = { expandedFaqs[faq.id] = !expanded }
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun TutorialSectionCard(
    section: TutorialSection,
    onPrimaryAction: (() -> Unit)?,
    onSecondaryAction: (() -> Unit)?
) {
    MacroStatusCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("help_section_${section.id}"),
        containerColor = SurfacePrimary,
        borderColor = SurfaceDivider
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(PurpleSubtle),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = section.icon,
                    contentDescription = null,
                    tint = BrightPurple,
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = section.badgeColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, section.badgeColor.copy(alpha = 0.35f))
                ) {
                    Text(
                        text = section.badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = section.badgeColor,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = section.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                Text(
                    text = section.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            color = SurfaceDivider
        )

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            section.steps.forEachIndexed { index, step ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(ElectricPurple.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${index + 1}",
                            style = MaterialTheme.typography.labelMedium,
                            color = BrightPurple,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = step.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = TextPrimary
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = step.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }
            }
        }

        if (section.tip != null) {
            Spacer(Modifier.height(12.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = SurfaceSecondary,
                border = BorderStroke(1.dp, ElectricPurple.copy(alpha = 0.3f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Tip: ${section.tip}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        if (section.primaryActionLabel != null && onPrimaryAction != null) {
            Spacer(Modifier.height(14.dp))
            val hasSecondary = section.secondaryActionLabel != null && onSecondaryAction != null
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val stackActions = hasSecondary && maxWidth < 340.dp
                if (stackActions) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        PrimaryPurpleButton(
                            text = section.primaryActionLabel,
                            onClick = onPrimaryAction,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("help_action_primary_${section.id}")
                        )
                        SecondaryButton(
                            text = section.secondaryActionLabel!!,
                            icon = Icons.Default.Settings,
                            onClick = onSecondaryAction!!,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("help_action_secondary_${section.id}")
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        PrimaryPurpleButton(
                            text = section.primaryActionLabel,
                            onClick = onPrimaryAction,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("help_action_primary_${section.id}")
                        )
                        if (hasSecondary) {
                            SecondaryButton(
                                text = section.secondaryActionLabel!!,
                                icon = Icons.Default.Settings,
                                onClick = onSecondaryAction!!,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("help_action_secondary_${section.id}")
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FaqAccordionCard(
    faq: HelpFaqItem,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    MacroStatusCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("help_faq_${faq.id}"),
        containerColor = if (expanded) PurpleSubtle.copy(alpha = 0.28f) else SurfacePrimary,
        borderColor = if (expanded) ElectricPurple.copy(alpha = 0.55f) else SurfaceDivider,
        onClick = onToggle
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = faq.question,
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = if (expanded) MacroXIcons.ExpandLess else MacroXIcons.ExpandMore,
                contentDescription = if (expanded) "Collapse answer" else "Expand answer",
                tint = BrightPurple,
                modifier = Modifier.size(22.dp)
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            Column {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = SurfaceDivider
                )
                Text(
                    text = faq.answer,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }
    }
}
