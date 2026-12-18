package com.example

import android.app.Application
import android.content.Context
import android.os.Process
import com.example.accessibility.AccessibilityServiceBridge
import com.example.database.AppDatabase
import com.example.direct.DirectEngineCoordinator
import com.example.direct.PlaybackRouter
import com.example.direct.RecordingRouter
import com.example.playback.AccessibilityGestureBatchDispatcher
import com.example.playback.PlaybackEngine
import com.example.recording.RecordingEngine
import androidx.work.WorkManager
import com.example.repository.MacroRepository
import com.example.repository.SettingsRepository
import com.example.update.AndroidApkInstaller
import com.example.update.ApkIntegrityVerifier
import com.example.update.AppUpdateCoordinator
import com.example.update.GitHubReleaseUpdateProvider
import com.example.update.OkHttpUpdateHttpClient
import com.example.update.PlayStoreUpdateProvider
import com.example.update.UpdateDistributionChannel
import com.example.update.UpdatePreferencesStore
import com.example.update.UpdateProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /** Process-scoped I/O scope for bounded cleanup tasks that must survive Service.onDestroy(). */
    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var preferDirectModeCached: Boolean = true

    @Volatile
    var autoFallbackOnDisconnectCached: Boolean = true

    private val _processRecoveryNotice =
        MutableStateFlow<com.example.repository.ProcessRecoveryNotice?>(null)
    val processRecoveryNotice: StateFlow<com.example.repository.ProcessRecoveryNotice?> =
        _processRecoveryNotice.asStateFlow()

    fun publishProcessRecoveryNotice(notice: com.example.repository.ProcessRecoveryNotice?) {
        _processRecoveryNotice.value = notice
    }

    fun dismissProcessRecoveryNotice() {
        _processRecoveryNotice.value = null
    }

    val database: AppDatabase = AppDatabase.getInstance(appContext)
    val macroRepository: MacroRepository = MacroRepository(
        macroDao = database.macroDao(),
        floatingButtonDao = database.floatingButtonDao(),
        database = database,
        gameProfileDao = database.gameProfileDao()
    )
    val settingsRepository: SettingsRepository = SettingsRepository(appContext)
    val directCoordinator: DirectEngineCoordinator = DirectEngineCoordinator(
        context = appContext,
        settingsRepository = settingsRepository
    )
    val recordingEngine: RecordingEngine = RecordingEngine()
    val recordingRouter: RecordingRouter = RecordingRouter(
        directEngine = directCoordinator.directEngine,
        directModeFeatureEnabled = BuildConfig.DIRECT_MODE_ENABLED
    )
    val playbackRouter: PlaybackRouter = PlaybackRouter(
        directEngine = directCoordinator.directEngine,
        accessibilityDispatcher = AccessibilityGestureBatchDispatcher,
        preferDirectProvider = { preferDirectModeCached },
        autoFallbackProvider = { autoFallbackOnDisconnectCached },
        directModeFeatureEnabled = BuildConfig.DIRECT_MODE_ENABLED
    )
    val playbackEngine: PlaybackEngine = PlaybackEngine(
        onMacroPlayed = { macroId -> macroRepository.markPlayed(macroId) },
        dispatcher = playbackRouter
    )

    val updateCoordinator: AppUpdateCoordinator by lazy {
        val channel = UpdateDistributionChannel.fromBuildConfig(BuildConfig.UPDATE_DISTRIBUTION_CHANNEL)
        val provider: UpdateProvider = when (channel) {
            UpdateDistributionChannel.GITHUB_DIRECT -> GitHubReleaseUpdateProvider(
                repository = BuildConfig.GITHUB_UPDATE_REPO,
                expectedPackageId = BuildConfig.APPLICATION_ID,
                httpClient = OkHttpUpdateHttpClient(),
            )
            UpdateDistributionChannel.GOOGLE_PLAY -> PlayStoreUpdateProvider()
        }
        AppUpdateCoordinator(
            context = appContext,
            updateProvider = provider,
            preferencesStore = UpdatePreferencesStore(appContext),
            verifier = ApkIntegrityVerifier(appContext, BuildConfig.APPLICATION_ID),
            installer = AndroidApkInstaller(appContext),
            workManager = WorkManager.getInstance(appContext),
            installedVersionCode = BuildConfig.VERSION_CODE,
            installedVersionName = BuildConfig.VERSION_NAME,
            expectedPackageId = BuildConfig.APPLICATION_ID,
        )
    }
}

class GameMacroApplication : Application() {
    lateinit var container: AppContainer
        private set

    val isContainerInitialized: Boolean
        get() = ::container.isInitialized

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        // Shizuku's UserService process runs as UID 2000 (shell) or UID 0 (root) and calls
        // LoadedApk.makeApplication(). Skip opening app-private Room/DataStore from that UID
        // or the UserService child crashes before ShizukuDirectUserService is constructed.
        if (Process.myUid() != applicationInfo.uid) {
            return
        }
        container = AppContainer(this)
        appScope.launch {
            container.settingsRepository.settingsFlow.collect { cfg ->
                AccessibilityServiceBridge.volumeDownStopEnabled = cfg.volumeDownEmergencyStop
                AccessibilityServiceBridge.volumeUpHoldEnabled = cfg.volumeUpHoldToRepeat
                container.preferDirectModeCached = cfg.preferDirectMode
                container.autoFallbackOnDisconnectCached = cfg.autoFallbackOnDisconnect
            }
        }
        appScope.launch(Dispatchers.IO) {
            val recovery = runCatching {
                container.settingsRepository.consumeInterruptedRuntimeRecovery()
            }.getOrNull()
            if (recovery != null) {
                container.publishProcessRecoveryNotice(recovery)
                container.playbackEngine.notifyInterrupted(
                    macroName = recovery.label,
                    reason = "Previous ${recovery.kind.lowercase()} session '${recovery.label}' was stopped when Android closed the background process. Playback was not resumed automatically."
                )
            }
        }
    }
}
