package com.example.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.BuildConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates automatic startup checks (throttled & non-blocking), manual Settings -> About checks,
 * cached update state, WorkManager APK downloads, process-death recovery, integrity re-verification
 * off the main thread, and secure installation.
 */
class AppUpdateCoordinator(
    private val context: Context,
    private val updateProvider: UpdateProvider,
    private val preferencesStore: UpdatePreferencesStore,
    private val verifier: ApkIntegrityVerifier,
    private val installer: ApkInstaller,
    private val workManager: WorkManager,
    private val installedVersionCode: Int = BuildConfig.VERSION_CODE,
    private val installedVersionName: String = BuildConfig.VERSION_NAME,
    private val expectedPackageId: String = BuildConfig.APPLICATION_ID,
    private val autoCheckIntervalMs: Long = DEFAULT_AUTO_CHECK_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isNetworkAvailable: () -> Boolean = { checkNetworkConnected(context) },
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    companion object {
        const val DEFAULT_AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L // 6 hours
        private val UPDATE_FILE_VERSION_REGEX =
            Regex("^macrox_update_v(\\d+)\\.(apk(?:\\.part)?|manifest\\.json(?:\\.tmp)?)$")

        private fun isActiveState(state: WorkInfo.State): Boolean {
            return state == WorkInfo.State.ENQUEUED ||
                state == WorkInfo.State.RUNNING ||
                state == WorkInfo.State.BLOCKED
        }

        private fun checkNetworkConnected(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return true
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } catch (_: Exception) {
                true
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val startupTriggered = AtomicBoolean(false)
    private val checkInProgress = AtomicBoolean(false)
    private val downloadStartInProgress = AtomicBoolean(false)

    @Volatile
    private var inSessionWorkId: UUID? = null

    private val _uiState = MutableStateFlow(
        UpdateUiState(
            channel = updateProvider.channel,
            installedVersionName = installedVersionName,
            installedVersionCode = installedVersionCode,
            canRequestPackageInstalls = installer.canRequestPackageInstalls(),
        )
    )
    val uiState: StateFlow<UpdateUiState> = _uiState.asStateFlow()

    init {
        observeDownloadWork()
    }

    /**
     * Non-blocking startup entry point called once per app process.
     * - Queries active WorkManager jobs BEFORE cleanup so an active background download's
     *   `.part` and `.manifest.json` files are never deleted after process death
     * - Cleans interrupted/orphaned `.part` files and obsolete APKs from older versions
     * - Restores any cached available update immediately
     * - Checks GitHub Releases only if the automatic check interval has elapsed and not rate-limited
     */
    fun checkOnAppStart() {
        if (!startupTriggered.compareAndSet(false, true)) return
        scope.launch {
            val existingInfos = queryUniqueWorkInfos()
            val activeWorkInfo = existingInfos.firstOrNull { isActiveState(it.state) }
            val activeWorkVersion = activeWorkInfo?.let { ApkDownloadWorker.extractVersionCode(it) }

            val snapshot = preferencesStore.readSnapshot()
            val cachedManifest = restoreValidCachedManifest(snapshot)

            cleanupObsoleteUpdateFiles(
                hasActiveDownload = activeWorkInfo != null,
                activeDownloadVersionCode = activeWorkVersion,
                currentAvailableVersionCode = cachedManifest?.versionCode,
            )

            // Prune stale finished work from older versions or already-acknowledged failures
            val terminalInfo = existingInfos.firstOrNull { it.state.isFinished }
            if (activeWorkInfo == null && terminalInfo != null) {
                val terminalVersion = ApkDownloadWorker.extractVersionCode(terminalInfo)
                val terminalId = terminalInfo.id.toString()
                val isUnseenPendingFailure =
                    terminalInfo.state == WorkInfo.State.FAILED &&
                        cachedManifest != null &&
                        terminalVersion == cachedManifest.versionCode &&
                        terminalId == snapshot.pendingDownloadWorkId &&
                        terminalId != snapshot.lastAcknowledgedTerminalWorkId
                val isMatchingSuccess =
                    terminalInfo.state == WorkInfo.State.SUCCEEDED &&
                        cachedManifest != null &&
                        terminalVersion == cachedManifest.versionCode
                if (!isUnseenPendingFailure && !isMatchingSuccess) {
                    runCatching { workManager.pruneWork() }
                }
            }

            val now = clockMs()

            if (cachedManifest != null) {
                val isDownloadingThisVersion =
                    activeWorkInfo != null &&
                        (activeWorkVersion == null || activeWorkVersion == cachedManifest.versionCode)
                val preVerifiedApk = if (isDownloadingThisVersion) {
                    null
                } else {
                    findVerifiedCachedApk(cachedManifest)
                }
                val shouldAutoShowDialog =
                    cachedManifest.isCriticalFor(installedVersionCode) ||
                        snapshot.dismissedVersionCode < cachedManifest.versionCode
                _uiState.update {
                    it.copy(
                        lastCheckedAtMs = snapshot.lastCheckedAtMs,
                        availableUpdate = cachedManifest,
                        downloadState = when {
                            isDownloadingThisVersion -> if (it.isDownloadActive) {
                                it.downloadState
                            } else {
                                workInfoToActiveDownloadState(activeWorkInfo, cachedManifest)
                            }
                            preVerifiedApk != null -> UpdateDownloadState.ReadyToInstall(
                                preVerifiedApk.absolutePath,
                                cachedManifest
                            )
                            else -> it.downloadState
                        },
                        showUpdateDialog = shouldAutoShowDialog,
                        statusMessage = "MacroX v${cachedManifest.versionName} is available.",
                    )
                }
            } else {
                _uiState.update { it.copy(lastCheckedAtMs = snapshot.lastCheckedAtMs) }
            }

            if (updateProvider.channel != UpdateDistributionChannel.GITHUB_DIRECT) {
                return@launch
            }
            if (snapshot.rateLimitUntilMs > now) {
                return@launch
            }
            val elapsed = now - snapshot.lastSuccessfulCheckAtMs
            if (snapshot.lastSuccessfulCheckAtMs > 0L && elapsed in 0 until autoCheckIntervalMs) {
                return@launch
            }

            performUpdateCheck(isManual = false, dismissedVersionCode = snapshot.dismissedVersionCode)
        }
    }

    /**
     * Triggered explicitly by the user in Settings -> About -> Check for updates.
     * Bypasses the automatic check interval throttle and surfaces clear status/error feedback.
     */
    fun checkForUpdatesManual() {
        scope.launch {
            val snapshot = preferencesStore.readSnapshot()
            performUpdateCheck(isManual = true, dismissedVersionCode = snapshot.dismissedVersionCode)
        }
    }

    private suspend fun performUpdateCheck(isManual: Boolean, dismissedVersionCode: Int) {
        if (!checkInProgress.compareAndSet(false, true)) return
        try {
            if (updateProvider.channel != UpdateDistributionChannel.GITHUB_DIRECT) {
                if (isManual) {
                    _uiState.update {
                        it.copy(
                            isChecking = false,
                            errorMessage = "Updates for this build are delivered through Google Play Store.",
                        )
                    }
                }
                return
            }

            val now = clockMs()
            if (!isNetworkAvailable()) {
                if (isManual) {
                    _uiState.update {
                        it.copy(
                            isChecking = false,
                            errorMessage = "Offline: connect to the internet to check for updates.",
                        )
                    }
                }
                return
            }

            _uiState.update {
                it.copy(
                    isChecking = true,
                    errorMessage = if (isManual) null else it.errorMessage,
                    statusMessage = if (isManual) "Checking GitHub Releases…" else it.statusMessage,
                )
            }

            when (val result = updateProvider.checkForUpdate(installedVersionCode, installedVersionName)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    val manifest = result.manifest
                    preferencesStore.saveUpdateAvailable(manifest, now)
                    val activeInfos = queryUniqueWorkInfos()
                    val activeInfo = activeInfos.firstOrNull { isActiveState(it.state) }
                    val activeVersion = activeInfo?.let { ApkDownloadWorker.extractVersionCode(it) }
                    val isDownloadingThisVersion = activeInfo != null && activeVersion == manifest.versionCode
                    val verifiedFile = if (isDownloadingThisVersion) null else findVerifiedCachedApk(manifest)
                    val shouldPopDialog = isManual ||
                        manifest.isCriticalFor(installedVersionCode) ||
                        dismissedVersionCode < manifest.versionCode

                    _uiState.update { current ->
                        current.copy(
                            isChecking = false,
                            lastCheckedAtMs = now,
                            availableUpdate = manifest,
                            errorMessage = null,
                            statusMessage = "Update available: v${manifest.versionName}",
                            showUpdateDialog = shouldPopDialog,
                            downloadState = when {
                                isDownloadingThisVersion -> if (current.isDownloadActive) {
                                    current.downloadState
                                } else {
                                    workInfoToActiveDownloadState(activeInfo, manifest)
                                }
                                verifiedFile != null -> UpdateDownloadState.ReadyToInstall(
                                    verifiedFile.absolutePath,
                                    manifest
                                )
                                else -> UpdateDownloadState.Idle
                            },
                        )
                    }
                }

                is UpdateCheckResult.UpToDate -> {
                    preferencesStore.saveUpToDate(now)
                    _uiState.update {
                        it.copy(
                            isChecking = false,
                            lastCheckedAtMs = now,
                            availableUpdate = null,
                            errorMessage = null,
                            statusMessage = "You are on the latest version (v$installedVersionName).",
                            showUpdateDialog = false,
                            downloadState = if (it.isDownloadActive) it.downloadState else UpdateDownloadState.Idle,
                        )
                    }
                }

                is UpdateCheckResult.Error -> {
                    if (result.kind == UpdateErrorKind.RATE_LIMITED && result.retryAfterEpochMs != null) {
                        preferencesStore.saveRateLimit(result.retryAfterEpochMs, now)
                    }
                    _uiState.update {
                        it.copy(
                            isChecking = false,
                            errorMessage = if (isManual) result.message else it.errorMessage,
                            statusMessage = if (isManual) null else it.statusMessage,
                        )
                    }
                }
            }
        } finally {
            checkInProgress.set(false)
        }
    }

    /**
     * Enqueues a single unique WorkManager download job for the available update off the Main thread.
     * Performs cached-APK SHA-256 + package archive inspection on `ioDispatcher` and avoids duplicate
     * simultaneous downloads for the same version.
     */
    fun startDownload() {
        val manifest = _uiState.value.availableUpdate ?: return
        if (updateProvider.channel != UpdateDistributionChannel.GITHUB_DIRECT) return
        if (!downloadStartInProgress.compareAndSet(false, true)) return

        scope.launch {
            try {
                // If already downloaded & verified on disk (computed off main thread!), go straight to install.
                val cachedApk = findVerifiedCachedApk(manifest)
                if (cachedApk != null) {
                    _uiState.update {
                        it.copy(
                            downloadState = UpdateDownloadState.ReadyToInstall(cachedApk.absolutePath, manifest),
                            errorMessage = null,
                        )
                    }
                    installVerifiedUpdateInternal(manifest, cachedApk)
                    return@launch
                }

                // If WorkManager is already actively downloading this exact version, reattach instead of duplicating
                val existingInfos = queryUniqueWorkInfos()
                val activeInfo = existingInfos.firstOrNull { isActiveState(it.state) }
                val activeVersion = activeInfo?.let { ApkDownloadWorker.extractVersionCode(it) }
                if (activeInfo != null && activeVersion == manifest.versionCode) {
                    inSessionWorkId = activeInfo.id
                    preferencesStore.savePendingDownloadWorkId(activeInfo.id.toString())
                    _uiState.update {
                        it.copy(
                            downloadState = workInfoToActiveDownloadState(activeInfo, manifest),
                            errorMessage = null,
                            showUpdateDialog = true,
                        )
                    }
                    return@launch
                }

                if (!isNetworkAvailable()) {
                    _uiState.update {
                        it.copy(
                            downloadState = UpdateDownloadState.Failed(
                                UpdateErrorKind.OFFLINE,
                                "No internet connection. Connect and tap Retry Download."
                            ),
                            errorMessage = "No internet connection.",
                        )
                    }
                    return@launch
                }

                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

                val inputData = ApkDownloadWorker.buildInputData(
                    cacheDir = context.cacheDir,
                    manifest = manifest,
                    installedVersionCode = installedVersionCode,
                    expectedPackageId = expectedPackageId,
                )

                val request = OneTimeWorkRequestBuilder<ApkDownloadWorker>()
                    .setConstraints(constraints)
                    .addTag(ApkDownloadWorker.versionTag(manifest.versionCode))
                    .setInputData(inputData)
                    .build()

                inSessionWorkId = request.id
                preferencesStore.savePendingDownloadWorkId(request.id.toString())

                _uiState.update {
                    it.copy(
                        downloadState = UpdateDownloadState.Enqueued,
                        errorMessage = null,
                        showUpdateDialog = true,
                    )
                }

                workManager.enqueueUniqueWork(
                    ApkDownloadWorker.UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request,
                )
            } finally {
                downloadStartInProgress.set(false)
            }
        }
    }

    /**
     * Cancels any active WorkManager APK download cleanly and removes partial files.
     */
    fun cancelDownload() {
        val cancelledWorkId = inSessionWorkId?.toString().orEmpty()
        workManager.cancelUniqueWork(ApkDownloadWorker.UNIQUE_WORK_NAME)
        _uiState.update {
            it.copy(
                downloadState = UpdateDownloadState.Cancelled,
                errorMessage = null,
                statusMessage = "Download cancelled.",
            )
        }
        scope.launch {
            if (cancelledWorkId.isNotBlank()) {
                preferencesStore.acknowledgeTerminalWorkId(cancelledWorkId)
            } else {
                preferencesStore.savePendingDownloadWorkId("")
            }
            val updatesDir = UpdateUrlValidator.updatesDirectory(context.cacheDir)
            updatesDir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".part")) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    /**
     * Verifies the downloaded APK (SHA-256 + package ID + versionCode + signing cert) off the main
     * thread right before launching Android's PackageInstaller. If "Install unknown apps" permission
     * is missing, shows clear guidance instead of silently failing.
     */
    fun installVerifiedUpdate() {
        val currentState = _uiState.value
        val manifest = currentState.availableUpdate ?: return
        val readyState = currentState.downloadState as? UpdateDownloadState.ReadyToInstall
        val apkFile = if (readyState != null) {
            File(readyState.apkFilePath)
        } else {
            UpdateUrlValidator.targetApkFile(context.cacheDir, manifest.versionCode)
        }

        scope.launch {
            installVerifiedUpdateInternal(manifest, apkFile)
        }
    }

    private suspend fun installVerifiedUpdateInternal(manifest: UpdateManifest, apkFile: File) {
        val verification = verifier.verify(
            apkFile = apkFile,
            manifest = manifest,
            installedVersionCode = installedVersionCode,
            deleteOnFailure = true,
        )
        when (verification) {
            is ApkVerificationResult.Rejected -> {
                _uiState.update {
                    it.copy(
                        downloadState = UpdateDownloadState.Failed(verification.kind, verification.reason),
                        errorMessage = verification.reason,
                        pendingInstallAfterPermission = false,
                    )
                }
            }

            is ApkVerificationResult.Valid -> {
                val canInstall = installer.canRequestPackageInstalls()
                if (!canInstall) {
                    _uiState.update {
                        it.copy(
                            canRequestPackageInstalls = false,
                            showInstallPermissionDialog = true,
                            pendingInstallAfterPermission = true,
                            downloadState = UpdateDownloadState.ReadyToInstall(
                                verification.apkFile.absolutePath,
                                manifest
                            ),
                        )
                    }
                    return
                }

                when (val launchResult = installer.launchInstaller(verification.apkFile)) {
                    ApkInstallLaunchResult.Launched -> {
                        _uiState.update {
                            it.copy(
                                canRequestPackageInstalls = true,
                                showInstallPermissionDialog = false,
                                pendingInstallAfterPermission = false,
                                errorMessage = null,
                                statusMessage = "Android installer opened. Confirm installation to update MacroX.",
                            )
                        }
                    }

                    ApkInstallLaunchResult.PermissionRequired -> {
                        _uiState.update {
                            it.copy(
                                canRequestPackageInstalls = false,
                                showInstallPermissionDialog = true,
                                pendingInstallAfterPermission = true,
                            )
                        }
                    }

                    is ApkInstallLaunchResult.Failed -> {
                        _uiState.update {
                            it.copy(
                                downloadState = UpdateDownloadState.Failed(
                                    launchResult.kind,
                                    launchResult.message
                                ),
                                errorMessage = launchResult.message,
                                pendingInstallAfterPermission = false,
                            )
                        }
                    }
                }
            }
        }
    }

    fun openInstallPermissionSettings() {
        val opened = installer.openUnknownSourcesSettings()
        if (!opened) {
            _uiState.update {
                it.copy(
                    errorMessage = "Could not open Android install permission settings automatically. Open Settings -> Apps -> MacroX -> Install unknown apps."
                )
            }
        }
    }

    fun dismissInstallPermissionDialog() {
        _uiState.update {
            it.copy(
                showInstallPermissionDialog = false,
                pendingInstallAfterPermission = false,
            )
        }
    }

    /**
     * Called on Activity `ON_RESUME`. Refreshes `canRequestPackageInstalls()` and automatically
     * resumes launching the verified installer if the user just returned from granting permission.
     */
    fun onHostResumed() {
        val canInstall = installer.canRequestPackageInstalls()
        val shouldResumeInstall = _uiState.value.pendingInstallAfterPermission && canInstall
        _uiState.update {
            it.copy(
                canRequestPackageInstalls = canInstall,
                showInstallPermissionDialog = if (canInstall) false else it.showInstallPermissionDialog,
            )
        }
        if (shouldResumeInstall) {
            installVerifiedUpdate()
        }
    }

    fun openUpdateDialog() {
        if (_uiState.value.hasUpdateAvailable) {
            _uiState.update { it.copy(showUpdateDialog = true) }
        }
    }

    /**
     * Dismisses the update dialog (`Later`) while keeping the persistent update indicator visible
     * inside Settings -> About. Also acknowledges any terminal failure so it does not replay.
     */
    fun dismissUpdateDialog() {
        val current = _uiState.value
        val versionCode = current.availableUpdate?.versionCode ?: 0
        val ackWorkId = inSessionWorkId?.toString().orEmpty()
        val clearTerminalError =
            current.downloadState is UpdateDownloadState.Failed ||
                current.downloadState is UpdateDownloadState.Cancelled
        _uiState.update {
            it.copy(
                showUpdateDialog = false,
                downloadState = if (clearTerminalError) UpdateDownloadState.Idle else it.downloadState,
                errorMessage = if (clearTerminalError) null else it.errorMessage,
            )
        }
        scope.launch {
            if (versionCode > 0) {
                preferencesStore.markVersionDismissed(versionCode)
            }
            if (clearTerminalError && ackWorkId.isNotBlank()) {
                preferencesStore.acknowledgeTerminalWorkId(ackWorkId)
            }
        }
    }

    private fun observeDownloadWork() {
        scope.launch {
            val availableUpdateFlow = _uiState
                .map { it.availableUpdate }
                .distinctUntilChanged()

            combine(
                workManager.getWorkInfosForUniqueWorkFlow(ApkDownloadWorker.UNIQUE_WORK_NAME),
                availableUpdateFlow,
            ) { infos, manifest ->
                infos.firstOrNull() to manifest
            }.collectLatest { (info, manifest) ->
                if (info == null) return@collectLatest
                reconcileWorkInfo(info, manifest)
            }
        }
    }

    private suspend fun reconcileWorkInfo(info: WorkInfo, manifest: UpdateManifest?) {
        val workVersionCode = ApkDownloadWorker.extractVersionCode(info)
        val matchesCurrentManifest = manifest != null &&
            (workVersionCode == null || workVersionCode == manifest.versionCode)

        when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> {
                if (manifest != null && workVersionCode != null && workVersionCode != manifest.versionCode) {
                    return
                }
                inSessionWorkId = info.id
                _uiState.update {
                    if (it.downloadState is UpdateDownloadState.ReadyToInstall) it
                    else it.copy(downloadState = UpdateDownloadState.Enqueued, errorMessage = null)
                }
            }

            WorkInfo.State.RUNNING -> {
                if (manifest != null && workVersionCode != null && workVersionCode != manifest.versionCode) {
                    return
                }
                inSessionWorkId = info.id
                val nextDownloadState = workInfoToActiveDownloadState(info, manifest)
                _uiState.update { it.copy(downloadState = nextDownloadState, errorMessage = null) }
            }

            WorkInfo.State.SUCCEEDED -> {
                val apkPath = info.outputData.getString(ApkDownloadWorker.KEY_OUT_APK_PATH)
                val outVersionCode = info.outputData.getInt(ApkDownloadWorker.KEY_OUT_VERSION_CODE, -1)
                if (apkPath != null && manifest != null && outVersionCode == manifest.versionCode) {
                    preferencesStore.acknowledgeTerminalWorkId(info.id.toString())
                    val alreadyReady = _uiState.value.downloadState is UpdateDownloadState.ReadyToInstall
                    _uiState.update {
                        it.copy(
                            downloadState = UpdateDownloadState.ReadyToInstall(apkPath, manifest),
                            errorMessage = null,
                            statusMessage = "Update verified and ready to install.",
                        )
                    }
                    // Automatically hand off to verified installer when download finishes
                    if (!alreadyReady && _uiState.value.showUpdateDialog) {
                        installVerifiedUpdate()
                    }
                }
            }

            WorkInfo.State.FAILED -> {
                // Never replay failures for missing, upgraded, or mismatched versions
                if (manifest == null || workVersionCode != manifest.versionCode) {
                    return
                }
                val workIdStr = info.id.toString()
                val snapshot = preferencesStore.readSnapshot()
                if (workIdStr == snapshot.lastAcknowledgedTerminalWorkId) {
                    return
                }
                val belongsToCurrentOrPendingDownload =
                    inSessionWorkId == info.id || snapshot.pendingDownloadWorkId == workIdStr
                if (!belongsToCurrentOrPendingDownload) {
                    return
                }

                // If surfaced after process death, consume pendingDownloadWorkId so a subsequent
                // cold restart does not replay this historical failure again.
                if (inSessionWorkId != info.id && snapshot.pendingDownloadWorkId == workIdStr) {
                    inSessionWorkId = info.id
                    preferencesStore.savePendingDownloadWorkId("")
                }

                val kindName = info.outputData.getString(ApkDownloadWorker.KEY_ERROR_KIND)
                val kind = UpdateErrorKind.entries.firstOrNull { it.name == kindName }
                    ?: UpdateErrorKind.DOWNLOAD_FAILED
                val msg = info.outputData.getString(ApkDownloadWorker.KEY_ERROR_MESSAGE)
                    ?: "Update download failed. Please try again."
                _uiState.update {
                    it.copy(
                        downloadState = UpdateDownloadState.Failed(kind, msg),
                        errorMessage = msg,
                    )
                }
            }

            WorkInfo.State.CANCELLED -> {
                if (!matchesCurrentManifest) return
                if (inSessionWorkId != info.id) return
                _uiState.update {
                    if (it.downloadState is UpdateDownloadState.Idle) it
                    else it.copy(downloadState = UpdateDownloadState.Cancelled)
                }
            }
        }
    }

    private fun workInfoToActiveDownloadState(
        info: WorkInfo,
        manifest: UpdateManifest?,
    ): UpdateDownloadState {
        if (info.state != WorkInfo.State.RUNNING) {
            return UpdateDownloadState.Enqueued
        }
        val phase = info.progress.getString(ApkDownloadWorker.KEY_PROGRESS_PHASE)
        val downloaded = info.progress.getLong(ApkDownloadWorker.KEY_PROGRESS_DOWNLOADED, 0L)
        val total = info.progress.getLong(
            ApkDownloadWorker.KEY_PROGRESS_TOTAL,
            manifest?.apkSizeBytes ?: 0L
        )
        return if (phase == ApkDownloadWorker.PHASE_VERIFYING) {
            UpdateDownloadState.Verifying
        } else {
            UpdateDownloadState.Downloading(downloaded, total)
        }
    }

    private fun queryUniqueWorkInfos(): List<WorkInfo> {
        return runCatching {
            workManager.getWorkInfosForUniqueWork(ApkDownloadWorker.UNIQUE_WORK_NAME).get()
        }.getOrDefault(emptyList())
    }

    private suspend fun restoreValidCachedManifest(snapshot: UpdateCacheSnapshot): UpdateManifest? {
        if (snapshot.cachedManifestJson.isBlank()) return null
        val parsed = try {
            UpdateManifestParser.parseManifestJson(snapshot.cachedManifestJson, expectedPackageId)
        } catch (_: Exception) {
            preferencesStore.clearCachedManifest()
            return null
        }
        return if (parsed.versionCode > installedVersionCode) {
            parsed
        } else {
            // User already upgraded past cached manifest
            preferencesStore.clearCachedManifest()
            null
        }
    }

    private fun findVerifiedCachedApk(manifest: UpdateManifest): File? {
        val candidate = UpdateUrlValidator.targetApkFile(context.cacheDir, manifest.versionCode)
        if (!candidate.exists()) return null
        val result = verifier.verify(
            apkFile = candidate,
            manifest = manifest,
            installedVersionCode = installedVersionCode,
            deleteOnFailure = true,
        )
        return (result as? ApkVerificationResult.Valid)?.apkFile
    }

    /**
     * Distinguishes active, interrupted, and stale update cache artifacts:
     * - Active WorkManager download (`hasActiveDownload == true`): NEVER delete `.part` or
     *   `.manifest.json` belonging to `activeDownloadVersionCode` (or any `.part`/`.manifest.json`
     *   if active version could not be determined).
     * - Interrupted download (`hasActiveDownload == false`): delete orphaned `.part` files so a
     *   subsequent retry starts cleanly.
     * - Stale artifacts (`fileVersion == null || fileVersion <= installedVersionCode` or older
     *   versions no longer active/available): delete to reclaim storage.
     */
    internal fun cleanupObsoleteUpdateFiles(
        hasActiveDownload: Boolean = false,
        activeDownloadVersionCode: Int? = null,
        currentAvailableVersionCode: Int? = null,
    ) {
        val dir = UpdateUrlValidator.updatesDirectory(context.cacheDir)
        dir.listFiles()?.forEach { file ->
            val match = UPDATE_FILE_VERSION_REGEX.matchEntire(file.name)
            val fileVersion = match?.groupValues?.getOrNull(1)?.toIntOrNull()
            val suffix = match?.groupValues?.getOrNull(2).orEmpty()
            val isPart = suffix == "apk.part"
            val isManifestRef = suffix == "manifest.json"
            val isTempManifest = suffix == "manifest.json.tmp"

            if (isTempManifest) {
                if (!hasActiveDownload) runCatching { file.delete() }
                return@forEach
            }

            if (fileVersion == null || fileVersion <= installedVersionCode) {
                // Obsolete/unknown artifact (never keep anything <= installedVersionCode unless actively downloading)
                val protectActive = hasActiveDownload && fileVersion != null && fileVersion == activeDownloadVersionCode
                if (!protectActive) {
                    runCatching { file.delete() }
                }
                return@forEach
            }

            val belongsToActiveDownload =
                hasActiveDownload && (activeDownloadVersionCode == null || fileVersion == activeDownloadVersionCode)

            when {
                isPart -> {
                    // Preserve active download's .part file; delete interrupted/orphaned .part files
                    if (!belongsToActiveDownload) {
                        runCatching { file.delete() }
                    }
                }

                isManifestRef -> {
                    // Keep manifest ref for active download or current available update; delete stale ones
                    val keepForAvailable =
                        currentAvailableVersionCode != null && fileVersion == currentAvailableVersionCode
                    if (!belongsToActiveDownload && !keepForAvailable) {
                        runCatching { file.delete() }
                    }
                }

                else -> {
                    // Completed .apk for a newer version: keep if it matches current available or active version
                    val keepApk =
                        belongsToActiveDownload ||
                            currentAvailableVersionCode == null ||
                            fileVersion == currentAvailableVersionCode
                    if (!keepApk) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
    }
}

