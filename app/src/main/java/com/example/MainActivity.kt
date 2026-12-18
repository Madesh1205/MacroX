package com.example

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.permissions.AccessibilityDisclosurePolicy
import com.example.permissions.AccessibilitySettingsLaunchDecision
import com.example.permissions.PermissionsManager
import com.example.playback.PlaybackState
import com.example.ui.components.AccessibilityDisclosureDialog
import com.example.ui.components.AppUpdateDialog
import com.example.ui.components.GameMacroBottomNavigation
import com.example.ui.components.GameMacroNavigationRail
import com.example.ui.components.InstallPermissionRequiredDialog
import com.example.ui.components.MacroXIcons
import com.example.ui.components.NavDestinationItem
import com.example.ui.components.SaveRecordedMacroDialog
import com.example.ui.screens.ActivationCenterScreen
import com.example.ui.screens.DiagnosticsScreen
import com.example.ui.screens.EditorScreen
import com.example.ui.screens.FloatingControlsScreen
import com.example.ui.screens.HelpScreen
import com.example.ui.screens.HelpTopic
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.RecordingScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.GameMacroTheme
import com.example.ui.theme.ObsidianBg
import com.example.ui.viewmodel.GameMacroViewModel

private const val ROUTE_HOME = "home"
private const val ROUTE_LIBRARY = "library"
private const val ROUTE_RECORD = "record"
private const val ROUTE_FLOATING = "floating"
private const val ROUTE_SETTINGS = "settings"
private const val ROUTE_ACTIVATE = "activate"
private const val ROUTE_DIAGNOSTICS = "diagnostics"
private const val ROUTE_HELP_PATTERN = "help?topic={topic}"
private fun helpRoute(topic: HelpTopic = HelpTopic.ALL) = "help?topic=${topic.name}"
private const val ROUTE_EDITOR_PATTERN = "editor/{macroId}"
private fun editorRoute(macroId: Long) = "editor/$macroId"

private val TopNavDestinations = listOf(
    NavDestinationItem(ROUTE_HOME, "Home", Icons.Filled.Home, Icons.Outlined.Home),
    NavDestinationItem(ROUTE_LIBRARY, "Library", MacroXIcons.FolderOpenFilled, MacroXIcons.FolderOpenOutlined),
    NavDestinationItem(ROUTE_RECORD, "Record", MacroXIcons.FiberManualRecordFilled, MacroXIcons.FiberManualRecordOutlined),
    NavDestinationItem(ROUTE_FLOATING, "Floating", MacroXIcons.LayersFilled, MacroXIcons.LayersOutlined),
    NavDestinationItem(ROUTE_SETTINGS, "Settings", Icons.Filled.Settings, Icons.Outlined.Settings)
)

class MainActivity : ComponentActivity() {

    private var openActivationCenterTrigger = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_OPEN_ACTIVATION_CENTER, false) == true) {
            openActivationCenterTrigger.value += 1
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            GameMacroTheme {
                GameMacroApp(openActivationCenterEvent = openActivationCenterTrigger.value)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_ACTIVATION_CENTER, false)) {
            openActivationCenterTrigger.value += 1
        }
    }

    companion object {
        const val EXTRA_OPEN_SAVE_DIALOG = "extra_open_save_dialog"
        const val EXTRA_OPEN_ACTIVATION_CENTER = "extra_open_activation_center"
    }
}

@Composable
fun GameMacroApp(
    openActivationCenterEvent: Int = 0,
    viewModel: GameMacroViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }

    val allMacros by viewModel.allMacros.collectAsStateWithLifecycle()
    val recentMacros by viewModel.recentMacros.collectAsStateWithLifecycle()
    val filteredMacros by viewModel.filteredMacros.collectAsStateWithLifecycle()
    val floatingButtons by viewModel.floatingButtons.collectAsStateWithLifecycle()
    val gameProfiles by viewModel.gameProfiles.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val permissionStatus by viewModel.permissionStatus.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val activePlaybacks by viewModel.activePlaybacks.collectAsStateWithLifecycle()
    val processRecoveryNotice by viewModel.processRecoveryNotice.collectAsStateWithLifecycle()
    val overlapReport by viewModel.overlapReport.collectAsStateWithLifecycle()
    val diagnosticsSnapshot by viewModel.diagnosticsSnapshot.collectAsStateWithLifecycle()
    val recordingState by viewModel.recordingState.collectAsStateWithLifecycle()
    val isMacroOverlayActive by viewModel.isMacroOverlayActive.collectAsStateWithLifecycle()
    val isRecordingOverlayActive by viewModel.isRecordingOverlayActive.collectAsStateWithLifecycle()
    val directStatus by viewModel.directStatus.collectAsStateWithLifecycle()
    val shizukuStatus by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val wirelessDiscoveryState by viewModel.wirelessDiscoveryState.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val sortOption by viewModel.sortOption.collectAsStateWithLifecycle()
    val updateUiState by viewModel.updateUiState.collectAsStateWithLifecycle()

    val (previewScreenWidthPx, previewScreenHeightPx) = remember { viewModel.currentPreviewScreenSize() }
    var pendingExportMacroId by remember { mutableStateOf<Long?>(null) }
    var pendingExportSelectedIds by remember { mutableStateOf<Set<Long>?>(null) }

    // Refresh permissions every time user returns from Android Settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(openActivationCenterEvent) {
        if (openActivationCenterEvent > 0 && BuildConfig.DIRECT_MODE_ENABLED) {
            navController.navigate(ROUTE_ACTIVATE) {
                launchSingleTop = true
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    var openSettingsAfterNotificationGrant by remember { mutableStateOf(false) }
    var showAccessibilityDisclosure by remember { mutableStateOf(false) }

    val requestOpenAccessibilitySettings: () -> Unit = {
        when (
            AccessibilityDisclosurePolicy.evaluateLaunchRequest(
                consentedVersion = settings.accessibilityDisclosureVersion
            )
        ) {
            AccessibilitySettingsLaunchDecision.SHOW_DISCLOSURE -> {
                showAccessibilityDisclosure = true
            }
            AccessibilitySettingsLaunchDecision.OPEN_SYSTEM_SETTINGS -> {
                PermissionsManager.openAccessibilitySettings(context)
            }
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshPermissions()
        if (openSettingsAfterNotificationGrant) {
            openSettingsAfterNotificationGrant = false
            viewModel.launchWirelessPairingNotificationAndSettings()
        }
    }

    val importJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importMacrosFromUri(uri)
        }
    }

    val exportJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            viewModel.exportMacrosToUri(uri, pendingExportMacroId, pendingExportSelectedIds)
        }
        pendingExportMacroId = null
        pendingExportSelectedIds = null
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val isTopLevelRoute = TopNavDestinations.any { it.route == currentRoute }

    fun navigateTopLevel(route: String) {
        if (currentRoute != route) {
            navController.navigate(route) {
                popUpTo(ROUTE_HOME) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
    ) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            containerColor = ObsidianBg,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (isTopLevelRoute && !useNavigationRail) {
                    GameMacroBottomNavigation(
                        items = TopNavDestinations,
                        currentRoute = currentRoute,
                        onSelect = { navigateTopLevel(it.route) }
                    )
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isTopLevelRoute && useNavigationRail) {
                    GameMacroNavigationRail(
                        items = TopNavDestinations,
                        currentRoute = currentRoute,
                        onSelect = { navigateTopLevel(it.route) },
                        modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)
                    )
                }

                Box(modifier = Modifier.weight(1f)) {
                    NavHost(
                        navController = navController,
                        startDestination = ROUTE_HOME,
                        enterTransition = { fadeIn(animationSpec = tween(180)) },
                        exitTransition = { fadeOut(animationSpec = tween(150)) }
                    ) {
                        composable(ROUTE_HOME) {
                            HomeScreen(
                                recentMacros = recentMacros,
                                totalMacrosCount = allMacros.size,
                                floatingButtonsCount = floatingButtons.size,
                                settings = settings,
                                permissionStatus = permissionStatus,
                                compatibilityReport = viewModel.compatibilityReport,
                                playbackState = playbackState,
                                activePlaybacks = activePlaybacks,
                                gameProfiles = gameProfiles,
                                processRecoveryNotice = processRecoveryNotice,
                                recordingState = recordingState,
                                directStatus = directStatus,
                                isMacroOverlayActive = isMacroOverlayActive,
                                isRecordingOverlayActive = isRecordingOverlayActive,
                                onLaunchUnifiedDock = viewModel::launchUnifiedDock,
                                onStartRecordingClick = { navigateTopLevel(ROUTE_RECORD) },
                                onOpenActivationCenter = {
                                    navController.navigate(ROUTE_ACTIVATE) { launchSingleTop = true }
                                },
                                onActivateProfile = viewModel::activateGameProfile,
                                onSetDefaultSpeed = viewModel::setDefaultSpeed,
                                onSetTurboZeroGap = viewModel::setTurboZeroGapEnabled,
                                onOpenAccessibilitySettings = requestOpenAccessibilitySettings,
                                onOpenOverlaySettings = { PermissionsManager.openOverlaySettings(context) },
                                onPlayOrStopMacro = { macro ->
                                    if (activePlaybacks.containsKey(macro.id)) {
                                        viewModel.stopMacro(macro.id)
                                    } else {
                                        viewModel.playMacro(macro)
                                    }
                                },
                                onPauseMacro = viewModel::pauseMacro,
                                onResumeMacro = viewModel::resumeMacro,
                                onStopMacro = viewModel::stopMacro,
                                onStopAllPlayback = viewModel::stopAllPlayback,
                                onDismissPlaybackError = viewModel::dismissPlaybackError,
                                onDismissProcessRecoveryNotice = viewModel::dismissProcessRecoveryNotice,
                                onEditMacro = { id -> navController.navigate(editorRoute(id)) },
                                onRenameMacro = viewModel::renameMacro,
                                onDuplicateMacro = viewModel::duplicateMacro,
                                onExportSingleJson = { macro ->
                                    pendingExportMacroId = macro.id
                                    pendingExportSelectedIds = null
                                    val safeFile = macro.name.replace(Regex("[^A-Za-z0-9_-]"), "_").lowercase()
                                    exportJsonLauncher.launch("${safeFile.ifBlank { "macro" }}.json")
                                },
                                onDeleteMacro = viewModel::deleteMacro,
                                onNavigateToLibrary = { navigateTopLevel(ROUTE_LIBRARY) },
                                onNavigateToFloating = { navigateTopLevel(ROUTE_FLOATING) },
                                onNavigateToSettings = { navigateTopLevel(ROUTE_SETTINGS) },
                                onNavigateToDiagnostics = {
                                    navController.navigate(ROUTE_DIAGNOSTICS) { launchSingleTop = true }
                                },
                                onOpenHelp = {
                                    navController.navigate(helpRoute()) { launchSingleTop = true }
                                },
                                onCreateBlankMacro = {
                                    viewModel.createBlankMacro("Custom Macro ${allMacros.size + 1}") { newId ->
                                        navController.navigate(editorRoute(newId))
                                    }
                                }
                            )
                        }

                        composable(ROUTE_LIBRARY) {
                            LibraryScreen(
                                macros = filteredMacros,
                                searchQuery = searchQuery,
                                sortOption = sortOption,
                                playbackState = playbackState,
                                activePlaybacks = activePlaybacks,
                                onSearchQueryChange = viewModel::updateSearchQuery,
                                onSortOptionChange = viewModel::updateSortOption,
                                onPlayOrStopMacro = { macro ->
                                    if (activePlaybacks.containsKey(macro.id)) {
                                        viewModel.stopMacro(macro.id)
                                    } else {
                                        viewModel.playMacro(macro)
                                    }
                                },
                                onPauseMacro = viewModel::pauseMacro,
                                onResumeMacro = viewModel::resumeMacro,
                                onStopMacro = viewModel::stopMacro,
                                onStopAllPlayback = viewModel::stopAllPlayback,
                                onDismissPlaybackError = viewModel::dismissPlaybackError,
                                onEditMacro = { id -> navController.navigate(editorRoute(id)) },
                                onRenameMacro = viewModel::renameMacro,
                                onDuplicateMacro = viewModel::duplicateMacro,
                                onDeleteMacro = viewModel::deleteMacro,
                                onDeleteMacros = viewModel::deleteMacros,
                                onImportJson = {
                                    importJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                                },
                                onExportAllJson = {
                                    pendingExportMacroId = null
                                    pendingExportSelectedIds = null
                                    exportJsonLauncher.launch("macrox_macros_backup.json")
                                },
                                onExportSelectedJson = { ids ->
                                    pendingExportMacroId = null
                                    pendingExportSelectedIds = ids
                                    exportJsonLauncher.launch("macrox_selected_${ids.size}_macros.json")
                                },
                                onExportSingleJson = { macro ->
                                    pendingExportMacroId = macro.id
                                    pendingExportSelectedIds = null
                                    val safeFile = macro.name.replace(Regex("[^A-Za-z0-9_-]"), "_").lowercase()
                                    exportJsonLauncher.launch("${safeFile.ifBlank { "macro" }}.json")
                                },
                                onCreateBlankMacro = {
                                    viewModel.createBlankMacro("Custom Macro ${allMacros.size + 1}") { newId ->
                                        navController.navigate(editorRoute(newId))
                                    }
                                }
                            )
                        }

                        composable(ROUTE_RECORD) {
                            RecordingScreen(
                                preferredMode = settings.preferredRecordingMode,
                                recordingState = recordingState,
                                directStatus = directStatus,
                                preferDirectMode = settings.preferDirectMode,
                                liveTouchEchoEnabled = settings.liveTouchEchoEnabled,
                                isRecordingOverlayActive = isRecordingOverlayActive,
                                permissionStatus = permissionStatus,
                                compatibilityReport = viewModel.compatibilityReport,
                                onSelectPreferredMode = viewModel::setPreferredRecordingMode,
                                onLaunchRecordingOverlay = { mode -> viewModel.startRecordingSession(mode) },
                                onResumeOrStartRecording = viewModel::resumeOrStartRecordingInSession,
                                onPauseRecording = viewModel::pauseRecordingInSession,
                                onStopAndSaveRecording = viewModel::stopAndFinalizeRecordingInSession,
                                onCancelRecording = viewModel::cancelRecordingInSession,
                                onOpenOverlaySettings = { PermissionsManager.openOverlaySettings(context) },
                                onOpenAccessibilitySettings = requestOpenAccessibilitySettings,
                                onOpenActivationCenter = {
                                    navController.navigate(ROUTE_ACTIVATE) { launchSingleTop = true }
                                }
                            )
                        }

                        composable(ROUTE_FLOATING) {
                            FloatingControlsScreen(
                                buttons = floatingButtons,
                                macros = allMacros,
                                settings = settings,
                                permissionStatus = permissionStatus,
                                isMacroOverlayActive = isMacroOverlayActive,
                                gameProfiles = gameProfiles,
                                overlapReport = overlapReport,
                                previewScreenWidthPx = previewScreenWidthPx,
                                previewScreenHeightPx = previewScreenHeightPx,
                                displayDensity = viewModel.displayDensity,
                                onToggleMacroOverlay = viewModel::toggleMacroOverlay,
                                onOpenOverlaySettings = { PermissionsManager.openOverlaySettings(context) },
                                onStopAllPlayback = viewModel::stopAllPlayback,
                                onAddButton = viewModel::addFloatingButton,
                                onUpdateButton = viewModel::updateFloatingButton,
                                onDeleteButton = viewModel::deleteFloatingButton,
                                onResetPositions = viewModel::resetFloatingButtonPositions,
                                onResetDockPosition = viewModel::resetDockPosition,
                                onUpdateCollapsedByDefault = viewModel::setPanelCollapsedByDefault,
                                onUpdateDockAutoHideDelaySec = viewModel::setDockAutoHideDelaySec,
                                onUpdateAutoCreateButtonOnQuickSave = viewModel::setAutoCreateButtonOnQuickSave,
                                onCreateProfile = viewModel::createGameProfileFromCurrent,
                                onActivateProfile = viewModel::activateGameProfile,
                                onSyncProfile = viewModel::syncCurrentLayoutToProfile,
                                onRenameProfile = viewModel::renameGameProfile,
                                onDuplicateProfile = viewModel::duplicateGameProfile,
                                onDeleteProfile = viewModel::deleteGameProfile
                            )
                        }

                        composable(ROUTE_SETTINGS) {
                            SettingsScreen(
                                settings = settings,
                                permissionStatus = permissionStatus,
                                compatibilityReport = viewModel.compatibilityReport,
                                directStatus = directStatus,
                                isForegroundServiceActive = isMacroOverlayActive || isRecordingOverlayActive,
                                onOpenActivationCenter = {
                                    navController.navigate(ROUTE_ACTIVATE) { launchSingleTop = true }
                                },
                                onOpenHelp = {
                                    navController.navigate(helpRoute()) { launchSingleTop = true }
                                },
                                onOpenDiagnostics = {
                                    navController.navigate(ROUTE_DIAGNOSTICS) { launchSingleTop = true }
                                },
                                onSetDefaultSpeed = viewModel::setDefaultSpeed,
                                onSetTurboZeroGap = viewModel::setTurboZeroGapEnabled,
                                onSetDefaultRepeatMode = viewModel::setDefaultRepeatMode,
                                onSetDefaultRepeatCount = viewModel::setDefaultRepeatCount,
                                onSetPreferredRecordingMode = viewModel::setPreferredRecordingMode,
                                onSetShowTouchTrails = viewModel::setShowTouchTrails,
                                onSetLiveTouchEcho = viewModel::setLiveTouchEchoEnabled,
                                onSetVolumeDownStop = viewModel::setVolumeDownEmergencyStop,
                                onSetVolumeUpHoldToRepeat = viewModel::setVolumeUpHoldToRepeat,
                                onSetDockAutoHideDelaySec = viewModel::setDockAutoHideDelaySec,
                                onSetAutoCreateButtonOnQuickSave = viewModel::setAutoCreateButtonOnQuickSave,
                                onSetDefaultButtonAppearance = viewModel::setDefaultButtonAppearance,
                                onSetPanelCollapsedByDefault = viewModel::setPanelCollapsedByDefault,
                                onOpenAccessibilitySettings = requestOpenAccessibilitySettings,
                                onReviewAccessibilityDisclosure = { showAccessibilityDisclosure = true },
                                onOpenOverlaySettings = { PermissionsManager.openOverlaySettings(context) },
                                onRequestNotificationPermission = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        PermissionsManager.openAppNotificationSettings(context)
                                    }
                                },
                                updateUiState = updateUiState,
                                onCheckForUpdates = viewModel::checkForUpdatesManual,
                                onOpenUpdateDialog = viewModel::openUpdateDialog,
                                onInstallReadyUpdate = viewModel::installVerifiedUpdate,
                            )
                        }

                        composable(ROUTE_DIAGNOSTICS) {
                            DiagnosticsScreen(
                                diagnostics = diagnosticsSnapshot,
                                settings = settings,
                                onBack = { navController.popBackStack() },
                                onOpenOverlaySettings = { PermissionsManager.openOverlaySettings(context) },
                                onOpenAccessibilitySettings = requestOpenAccessibilitySettings,
                                onRequestNotificationPermission = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        PermissionsManager.openAppNotificationSettings(context)
                                    }
                                },
                                onOpenActivationCenter = {
                                    navController.navigate(ROUTE_ACTIVATE) { launchSingleTop = true }
                                }
                            )
                        }

                        composable(ROUTE_ACTIVATE) {
                            ActivationCenterScreen(
                                directStatus = directStatus,
                                shizukuStatus = shizukuStatus,
                                wirelessState = wirelessDiscoveryState,
                                notificationsGranted = permissionStatus.notificationsGranted,
                                settings = settings,
                                onBack = { navController.popBackStack() },
                                onOpenHelp = {
                                    navController.navigate(helpRoute(HelpTopic.DIRECT_MODE)) { launchSingleTop = true }
                                },
                                onActivateShizuku = viewModel::activateWithShizuku,
                                onRequestShizukuPermission = viewModel::requestShizukuPermission,
                                onOpenShizukuApp = viewModel::openShizukuApp,
                                onStartWirelessDiscovery = viewModel::startWirelessDiscovery,
                                onStopWirelessDiscovery = viewModel::stopWirelessDiscovery,
                                onOpenDeveloperOptions = viewModel::openDeveloperOptions,
                                onStartPairingNotification = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        !permissionStatus.notificationsGranted
                                    ) {
                                        openSettingsAfterNotificationGrant = true
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        viewModel.launchWirelessPairingNotificationAndSettings()
                                    }
                                },
                                onPairWirelessCode = viewModel::pairWirelessWithCode,
                                onReconnectWireless = viewModel::reconnectWirelessDirect,
                                onTestConnection = viewModel::testDirectConnection,
                                onStopHelper = viewModel::stopDirectHelper,
                                onSetPreferDirectMode = viewModel::setPreferDirectMode,
                                onSetAutoFallback = viewModel::setAutoFallbackOnDisconnect,
                                onCopiedMessage = viewModel::notifyCopied
                            )
                        }

                        composable(
                            route = ROUTE_HELP_PATTERN,
                            arguments = listOf(
                                navArgument("topic") {
                                    type = NavType.StringType
                                    defaultValue = HelpTopic.ALL.name
                                }
                            )
                        ) { entry ->
                            val initialTopic = entry.arguments?.getString("topic") ?: HelpTopic.ALL.name
                            HelpScreen(
                                initialTopicName = initialTopic,
                                permissionStatus = permissionStatus,
                                compatibilityReport = viewModel.compatibilityReport,
                                directStatus = directStatus,
                                onBack = { navController.popBackStack() },
                                onLaunchUnifiedDock = {
                                    viewModel.launchUnifiedDock()
                                },
                                onNavigateToRecord = { navigateTopLevel(ROUTE_RECORD) },
                                onNavigateToFloating = { navigateTopLevel(ROUTE_FLOATING) },
                                onNavigateToSettings = { navigateTopLevel(ROUTE_SETTINGS) },
                                onOpenActivationCenter = {
                                    navController.navigate(ROUTE_ACTIVATE) { launchSingleTop = true }
                                },
                                onOpenAccessibilitySettings = requestOpenAccessibilitySettings,
                                onOpenOverlaySettings = { PermissionsManager.openOverlaySettings(context) }
                            )
                        }

                        composable(
                            route = ROUTE_EDITOR_PATTERN,
                            arguments = listOf(navArgument("macroId") { type = NavType.LongType })
                        ) { entry ->
                            val macroId = entry.arguments?.getLong("macroId") ?: -1L
                            val macro by viewModel.observeMacro(macroId).collectAsStateWithLifecycle(initialValue = null)
                            EditorScreen(
                                macro = macro,
                                turboZeroGapEnabled = settings.turboZeroGapEnabled,
                                onSetTurboZeroGap = viewModel::setTurboZeroGapEnabled,
                                onBack = { navController.popBackStack() },
                                onSaveMacro = { updated -> viewModel.updateMacro(updated) },
                                onPlayLiveMacro = { target -> viewModel.playMacro(target) }
                            )
                        }
                    }
                }
            }
        }
    }

    recordingState.pendingSaveMacro?.let { pendingMacro ->
        SaveRecordedMacroDialog(
            macro = pendingMacro,
            onSave = { name, openEditor ->
                viewModel.savePendingRecordedMacro(name) { savedId ->
                    if (openEditor) {
                        navController.navigate(editorRoute(savedId))
                    }
                }
            },
            onDiscard = { viewModel.discardPendingRecordedMacro() }
        )
    }

    val availableUpdate = updateUiState.availableUpdate
    if (updateUiState.showUpdateDialog && availableUpdate != null) {
        AppUpdateDialog(
            uiState = updateUiState,
            manifest = availableUpdate,
            onUpdateNow = viewModel::startUpdateDownload,
            onCancelDownload = viewModel::cancelUpdateDownload,
            onInstallNow = viewModel::installVerifiedUpdate,
            onDismissLater = viewModel::dismissUpdateDialog,
        )
    }

    if (updateUiState.showInstallPermissionDialog) {
        InstallPermissionRequiredDialog(
            onOpenSettings = viewModel::openInstallPermissionSettings,
            onDismiss = viewModel::dismissInstallPermissionDialog,
        )
    }

    if (showAccessibilityDisclosure) {
        AccessibilityDisclosureDialog(
            disclosureVersion = AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION,
            alreadyConsentedVersion = settings.accessibilityDisclosureVersion,
            onAgreeAndContinue = {
                showAccessibilityDisclosure = false
                viewModel.recordAccessibilityDisclosureConsent(
                    AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION
                )
                PermissionsManager.openAccessibilitySettings(context)
            },
            onDecline = {
                showAccessibilityDisclosure = false
                viewModel.notifyAccessibilityDisclosureDeclined()
            }
        )
    }
}
