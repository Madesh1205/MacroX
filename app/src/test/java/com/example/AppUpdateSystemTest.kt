package com.example

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.database.AppDatabase
import com.example.database.FloatingButtonEntity
import com.example.database.MacroEntity
import com.example.repository.SettingsRepository
import com.example.update.AndroidApkInstaller
import com.example.update.ApkDownloadWorker
import com.example.update.ApkInstallLaunchResult
import com.example.update.ApkInstaller
import com.example.update.ApkIntegrityVerifier
import com.example.update.ApkVerificationResult
import com.example.update.AppUpdateCoordinator
import com.example.update.GitHubReleaseUpdateProvider
import com.example.update.InspectedApkSignature
import com.example.update.OkHttpUpdateHttpClient
import com.example.update.PackageSignatureInspector
import com.example.update.PlayStoreUpdateProvider
import com.example.update.UpdateCheckResult
import com.example.update.UpdateDistributionChannel
import com.example.update.UpdateDownloadState
import com.example.update.UpdateErrorKind
import com.example.update.UpdateHttpClient
import com.example.update.UpdateManifest
import com.example.update.UpdateManifestParser
import com.example.update.UpdatePreferencesStore
import com.example.update.UpdateProvider
import com.example.update.UpdateUrlValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdateSystemTest {

    private lateinit var context: Context
    private val pkgId = "com.aistudio.gamemacro.kqvnpx"
    private val validCertHash = "a1b2c3d4".repeat(8)
    private val wrongCertHash = "ffeeddcc".repeat(8)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        cleanupUpdatesDir()
    }

    @After
    fun tearDown() {
        ApkDownloadWorker.httpClientFactory = { OkHttpUpdateHttpClient() }
        ApkDownloadWorker.verifierFactory = { ctx, pkg -> ApkIntegrityVerifier(ctx, pkg) }
        ApkDownloadWorker.preferencesStoreFactory = { ctx -> UpdatePreferencesStore(ctx) }
        cleanupUpdatesDir()
    }

    private fun cleanupUpdatesDir() {
        val dir = UpdateUrlValidator.updatesDirectory(context.cacheDir)
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun sha256Of(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun newIsolatedPreferencesStore(): UpdatePreferencesStore {
        val file = File(context.cacheDir, "test_update_prefs_${UUID.randomUUID()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { file }
        )
        return UpdatePreferencesStore(ds)
    }

    private fun buildManifestJson(
        versionName: String = "1.4.0",
        versionCode: Int = 12,
        apkFileName: String = "MacroX-v1.4.0-release.apk",
        apkDownloadUrl: String = "https://github.com/Madesh1205/MacroX/releases/download/v1.4.0/MacroX-v1.4.0-release.apk",
        apkSizeBytes: Long = 1024L,
        sha256: String = "a".repeat(64),
        packageId: String = pkgId,
        releaseNotes: String = "- New automatic update engine",
        releaseDate: String = "2026-12-14T19:00:00Z",
        minSupportedVersionCode: Int = 0,
        isCritical: Boolean = false,
        criticalReason: String = "",
    ): String {
        return """
            {
              "schemaVersion": 1,
              "packageId": "$packageId",
              "versionName": "$versionName",
              "versionCode": $versionCode,
              "apkFileName": "$apkFileName",
              "apkDownloadUrl": "$apkDownloadUrl",
              "apkSizeBytes": $apkSizeBytes,
              "sha256": "$sha256",
              "releaseNotes": "$releaseNotes",
              "releaseDate": "$releaseDate",
              "minSupportedVersionCode": $minSupportedVersionCode,
              "isCritical": $isCritical,
              "criticalReason": "$criticalReason"
            }
        """.trimIndent()
    }

    private fun buildReleaseEntryJson(
        tag: String,
        draft: Boolean = false,
        prerelease: Boolean = false,
        apkName: String? = "MacroX-$tag-release.apk",
        apkSize: Long = 1024L,
        includeManifest: Boolean = true,
    ): String {
        val assets = mutableListOf<String>()
        if (apkName != null) {
            assets += """
                {
                  "name": "$apkName",
                  "size": $apkSize,
                  "browser_download_url": "https://github.com/Madesh1205/MacroX/releases/download/$tag/$apkName"
                }
            """.trimIndent()
        }
        if (includeManifest) {
            assets += """
                {
                  "name": "macrox-update-manifest.json",
                  "size": 512,
                  "browser_download_url": "https://github.com/Madesh1205/MacroX/releases/download/$tag/macrox-update-manifest.json"
                }
            """.trimIndent()
        }
        return """
            {
              "tag_name": "$tag",
              "name": "MacroX $tag",
              "draft": $draft,
              "prerelease": $prerelease,
              "published_at": "2026-12-14T19:00:00Z",
              "body": "Release $tag notes",
              "assets": [${assets.joinToString(",")}]
            }
        """.trimIndent()
    }

    private class FakeHttpClient(
        private val textResponder: (String) -> UpdateHttpClient.TextResponse = {
            UpdateHttpClient.TextResponse(404, "")
        },
        private val streamResponder: (String) -> UpdateHttpClient.StreamResponse = {
            throw IOException("Unexpected stream request")
        },
    ) : UpdateHttpClient {
        override suspend fun getText(
            url: String,
            maxBytes: Int,
            acceptHeader: String,
        ): UpdateHttpClient.TextResponse = textResponder(url)

        override suspend fun openStream(url: String): UpdateHttpClient.StreamResponse =
            streamResponder(url)
    }

    private class FakeSignatureInspector(
        private val installed: InspectedApkSignature?,
        private val archive: InspectedApkSignature?,
    ) : PackageSignatureInspector {
        override fun inspectInstalledApp(context: Context): InspectedApkSignature? = installed
        override fun inspectArchiveApk(context: Context, apkFile: File): InspectedApkSignature? = archive
    }

    private class FakeApkInstaller(
        var permissionGranted: Boolean = true,
    ) : ApkInstaller {
        val launchedFiles = mutableListOf<File>()
        var settingsOpenedCount = 0

        override fun canRequestPackageInstalls(): Boolean = permissionGranted

        override fun buildUnknownSourcesSettingsIntent(): Intent {
            return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
        }

        override fun openUnknownSourcesSettings(): Boolean {
            settingsOpenedCount += 1
            return true
        }

        override fun launchInstaller(apkFile: File): ApkInstallLaunchResult {
            if (!permissionGranted) return ApkInstallLaunchResult.PermissionRequired
            launchedFiles += apkFile
            return ApkInstallLaunchResult.Launched
        }
    }

    // 1. Newer version detection (plus optional vs critical classification)
    @Test
    fun scenario01_newerVersionDetection_andCriticalClassification() = runBlocking {
        val releasesJson = "[${buildReleaseEntryJson(tag = "v1.4.0", apkSize = 2048L)}]"
        val manifestJson = buildManifestJson(
            versionName = "1.4.0",
            versionCode = 12,
            apkFileName = "MacroX-v1.4.0-release.apk",
            apkSizeBytes = 2048L,
            minSupportedVersionCode = 11,
            isCritical = false,
        )
        val provider = GitHubReleaseUpdateProvider(
            repository = "Madesh1205/MacroX",
            expectedPackageId = pkgId,
            httpClient = FakeHttpClient(
                textResponder = { url ->
                    if (url.contains("/releases?")) UpdateHttpClient.TextResponse(200, releasesJson)
                    else UpdateHttpClient.TextResponse(200, manifestJson)
                }
            )
        )

        val result = provider.checkForUpdate(installedVersionCode = 10, installedVersionName = "1.3.6")
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val manifest = (result as UpdateCheckResult.UpdateAvailable).manifest
        assertEquals("1.4.0", manifest.versionName)
        assertEquals(12, manifest.versionCode)
        assertTrue("Version 10 < minSupportedVersionCode 11 must be flagged critical", manifest.isCriticalFor(10))
        assertFalse("Version 11 >= minSupportedVersionCode 11 must remain optional", manifest.isCriticalFor(11))
    }

    // 2. Same-version detection
    @Test
    fun scenario02_sameVersionDetection_reportsUpToDate() = runBlocking {
        val releasesJson = "[${buildReleaseEntryJson(tag = "v1.3.6", apkSize = 2048L)}]"
        val manifestJson = buildManifestJson(
            versionName = "1.3.6",
            versionCode = 10,
            apkFileName = "MacroX-v1.3.6-release.apk",
            apkDownloadUrl = "https://github.com/Madesh1205/MacroX/releases/download/v1.3.6/MacroX-v1.3.6-release.apk",
            apkSizeBytes = 2048L,
        )
        val provider = GitHubReleaseUpdateProvider(
            repository = "Madesh1205/MacroX",
            expectedPackageId = pkgId,
            httpClient = FakeHttpClient(
                textResponder = { url ->
                    if (url.contains("/releases?")) UpdateHttpClient.TextResponse(200, releasesJson)
                    else UpdateHttpClient.TextResponse(200, manifestJson)
                }
            )
        )

        val result = provider.checkForUpdate(installedVersionCode = 10, installedVersionName = "1.3.6")
        assertTrue(result is UpdateCheckResult.UpToDate)
    }

    // 3. Older release rejection (never offers downgrade)
    @Test
    fun scenario03_olderReleaseRejection_neverOffersDowngrade() = runBlocking {
        val releasesJson = "[${buildReleaseEntryJson(tag = "v1.3.0", apkSize = 2048L)}]"
        val manifestJson = buildManifestJson(
            versionName = "1.3.0",
            versionCode = 7,
            apkFileName = "MacroX-v1.3.0-release.apk",
            apkDownloadUrl = "https://github.com/Madesh1205/MacroX/releases/download/v1.3.0/MacroX-v1.3.0-release.apk",
            apkSizeBytes = 2048L,
        )
        val provider = GitHubReleaseUpdateProvider(
            repository = "Madesh1205/MacroX",
            expectedPackageId = pkgId,
            httpClient = FakeHttpClient(
                textResponder = { url ->
                    if (url.contains("/releases?")) UpdateHttpClient.TextResponse(200, releasesJson)
                    else UpdateHttpClient.TextResponse(200, manifestJson)
                }
            )
        )

        val result = provider.checkForUpdate(installedVersionCode = 10, installedVersionName = "1.3.6")
        assertTrue("Older release must be treated as UpToDate, never downgrade", result is UpdateCheckResult.UpToDate)
    }

    // 4. Prerelease and draft rejection
    @Test
    fun scenario04_prereleaseAndDraftReleasesAreIgnored() {
        val releasesJson = """
            [
              ${buildReleaseEntryJson(tag = "v2.0.0-draft", draft = true, prerelease = false)},
              ${buildReleaseEntryJson(tag = "v1.9.0-beta.1", draft = false, prerelease = true)},
              ${buildReleaseEntryJson(tag = "v1.4.2", draft = false, prerelease = false)}
            ]
        """.trimIndent()

        val selected = UpdateManifestParser.selectLatestStableRelease(releasesJson)
        assertNotNull(selected)
        assertEquals("v1.4.2", selected!!.tagName)

        // When ONLY draft + prerelease exist, returns null
        val unstableOnly = """
            [
              ${buildReleaseEntryJson(tag = "v2.0.0-draft", draft = true)},
              ${buildReleaseEntryJson(tag = "v1.9.0-rc1", prerelease = true)}
            ]
        """.trimIndent()
        assertNull(UpdateManifestParser.selectLatestStableRelease(unstableOnly))
    }

    // 5. Missing APK rejection
    @Test
    fun scenario05_releaseMissingValidApkAssetIsIgnored() {
        val releasesJson = """
            [
              ${buildReleaseEntryJson(tag = "v1.5.0", apkName = null, includeManifest = true)},
              ${buildReleaseEntryJson(tag = "v1.4.9", apkName = "README.txt", includeManifest = true)},
              ${buildReleaseEntryJson(tag = "v1.4.8", apkName = "MacroX-v1.4.8-release.apk", includeManifest = false)}
            ]
        """.trimIndent()

        val selected = UpdateManifestParser.selectLatestStableRelease(releasesJson)
        assertNull("Releases without both a valid APK and manifest must be ignored", selected)
    }

    // 6. Invalid manifest rejection (malformed JSON, bad SHA-256, wrong packageId, untrusted URL)
    @Test
    fun scenario06_invalidManifestRejectedStrictly() = runBlocking {
        val releasesJson = "[${buildReleaseEntryJson(tag = "v1.4.0", apkSize = 1024L)}]"
        val badManifests = listOf(
            "{ not valid json",
            buildManifestJson(sha256 = "short-bad-hash"),
            buildManifestJson(packageId = "com.evil.imposter"),
            buildManifestJson(apkDownloadUrl = "http://evil.example.com/MacroX.apk"),
            buildManifestJson(apkSizeBytes = 999999L), // mismatches release asset size 1024
        )

        for (bad in badManifests) {
            val provider = GitHubReleaseUpdateProvider(
                repository = "Madesh1205/MacroX",
                expectedPackageId = pkgId,
                httpClient = FakeHttpClient(
                    textResponder = { url ->
                        if (url.contains("/releases?")) UpdateHttpClient.TextResponse(200, releasesJson)
                        else UpdateHttpClient.TextResponse(200, bad)
                    }
                )
            )
            val result = provider.checkForUpdate(installedVersionCode = 9, installedVersionName = "1.3.5")
            assertTrue("Expected Error for bad manifest, got $result", result is UpdateCheckResult.Error)
            assertEquals(UpdateErrorKind.INVALID_MANIFEST, (result as UpdateCheckResult.Error).kind)
        }
    }

    // 7. SHA-256 mismatch rejection (and automatic deletion of corrupted/tampered APK)
    @Test
    fun scenario07_sha256MismatchRejectsAndDeletesApk() = runBlocking {
        val payload = "corrupted-apk-bytes".toByteArray()
        val wrongExpectedSha = "0".repeat(64)
        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(
                versionCode = 12,
                apkSizeBytes = payload.size.toLong(),
                sha256 = wrongExpectedSha,
            ),
            expectedPackageId = pkgId
        )

        ApkDownloadWorker.httpClientFactory = {
            FakeHttpClient(
                streamResponder = {
                    UpdateHttpClient.StreamResponse(
                        statusCode = 200,
                        contentLength = payload.size.toLong(),
                        bodyStream = ByteArrayInputStream(payload),
                        closeAction = {},
                    )
                }
            )
        }
        ApkDownloadWorker.verifierFactory = { ctx, pkg ->
            ApkIntegrityVerifier(
                context = ctx,
                expectedPackageId = pkg,
                signatureInspector = FakeSignatureInspector(
                    installed = InspectedApkSignature(pkgId, 9L, setOf(validCertHash)),
                    archive = InspectedApkSignature(pkgId, 12L, setOf(validCertHash)),
                )
            )
        }

        val worker = TestListenableWorkerBuilder<ApkDownloadWorker>(context)
            .setInputData(
                ApkDownloadWorker.buildInputData(
                    cacheDir = context.cacheDir,
                    manifest = manifest,
                    installedVersionCode = 9,
                    expectedPackageId = pkgId
                )
            )
            .build()

        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Failure)
        val failure = result as ListenableWorker.Result.Failure
        assertEquals(UpdateErrorKind.INTEGRITY_MISMATCH.name, failure.outputData.getString(ApkDownloadWorker.KEY_ERROR_KIND))
        assertFalse(
            "Unverified/mismatched APK must be deleted immediately",
            UpdateUrlValidator.targetApkFile(context.cacheDir, 12).exists()
        )
    }

    // 8. Signing certificate mismatch rejection (deletes APK, never installs)
    @Test
    fun scenario08_signingCertificateMismatchRejectsAndDeletesApk() = runBlocking {
        val payload = "signed-with-wrong-key-apk-bytes".toByteArray()
        val exactSha = sha256Of(payload)
        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(
                versionCode = 12,
                apkSizeBytes = payload.size.toLong(),
                sha256 = exactSha,
            ),
            expectedPackageId = pkgId
        )

        val targetFile = UpdateUrlValidator.targetApkFile(context.cacheDir, 12)
        targetFile.writeBytes(payload)

        val verifier = ApkIntegrityVerifier(
            context = context,
            expectedPackageId = pkgId,
            signatureInspector = FakeSignatureInspector(
                installed = InspectedApkSignature(pkgId, 9L, setOf(validCertHash)),
                archive = InspectedApkSignature(pkgId, 12L, setOf(wrongCertHash)),
            )
        )

        val result = verifier.verify(targetFile, manifest, installedVersionCode = 9)
        assertTrue(result is ApkVerificationResult.Rejected)
        assertEquals(UpdateErrorKind.SIGNATURE_MISMATCH, (result as ApkVerificationResult.Rejected).kind)
        assertFalse("APK with mismatched signing certificate must be deleted", targetFile.exists())
    }

    // 9. Interrupted download handling & safe retry cleanup
    @Test
    fun scenario09_interruptedDownloadCleansPartialFileAndAllowsSafeRetry() = runBlocking {
        val fullPayload = ByteArray(4096) { (it % 251).toByte() }
        val exactSha = sha256Of(fullPayload)
        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(
                versionCode = 13,
                apkSizeBytes = fullPayload.size.toLong(),
                sha256 = exactSha,
            ),
            expectedPackageId = pkgId
        )

        var attempt = 0
        ApkDownloadWorker.httpClientFactory = {
            FakeHttpClient(
                streamResponder = {
                    attempt += 1
                    val stream: InputStream = if (attempt == 1) {
                        object : InputStream() {
                            private var sent = 0
                            override fun read(): Int = throw IOException("Connection reset mid-download")
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (sent == 0) {
                                    val chunk = minOf(len, 512)
                                    System.arraycopy(fullPayload, 0, b, off, chunk)
                                    sent += chunk
                                    return chunk
                                }
                                throw IOException("Connection reset mid-download")
                            }
                        }
                    } else {
                        ByteArrayInputStream(fullPayload)
                    }
                    UpdateHttpClient.StreamResponse(
                        statusCode = 200,
                        contentLength = fullPayload.size.toLong(),
                        bodyStream = stream,
                        closeAction = {},
                    )
                }
            )
        }
        ApkDownloadWorker.verifierFactory = { ctx, pkg ->
            ApkIntegrityVerifier(
                context = ctx,
                expectedPackageId = pkg,
                signatureInspector = FakeSignatureInspector(
                    installed = InspectedApkSignature(pkgId, 9L, setOf(validCertHash)),
                    archive = InspectedApkSignature(pkgId, 13L, setOf(validCertHash)),
                )
            )
        }

        // First attempt fails mid-stream and must leave no partial/corrupt files
        val worker1 = TestListenableWorkerBuilder<ApkDownloadWorker>(context)
            .setInputData(
                ApkDownloadWorker.buildInputData(
                    cacheDir = context.cacheDir,
                    manifest = manifest,
                    installedVersionCode = 9,
                    expectedPackageId = pkgId
                )
            )
            .build()
        val res1 = worker1.doWork()
        assertTrue(res1 is ListenableWorker.Result.Failure)
        assertFalse(UpdateUrlValidator.partialApkFile(context.cacheDir, 13).exists())
        assertFalse(UpdateUrlValidator.targetApkFile(context.cacheDir, 13).exists())

        // Retry succeeds cleanly and verifies SHA-256 + signing cert
        val worker2 = TestListenableWorkerBuilder<ApkDownloadWorker>(context)
            .setInputData(
                ApkDownloadWorker.buildInputData(
                    cacheDir = context.cacheDir,
                    manifest = manifest,
                    installedVersionCode = 9,
                    expectedPackageId = pkgId
                )
            )
            .build()
        val res2 = worker2.doWork()
        assertTrue("Retry after interrupted download should succeed, got $res2", res2 is ListenableWorker.Result.Success)
        val success = res2 as ListenableWorker.Result.Success
        assertEquals(exactSha, success.outputData.getString(ApkDownloadWorker.KEY_OUT_SHA256))
        assertTrue(UpdateUrlValidator.targetApkFile(context.cacheDir, 13).exists())
    }

    // 10. Network failure, offline handling, and HTTP 403/429 rate-limit handling
    @Test
    fun scenario10_networkFailureOfflineAndRateLimitHandledGracefully() = runBlocking {
        // Offline / UnknownHostException
        val offlineProvider = GitHubReleaseUpdateProvider(
            repository = "Madesh1205/MacroX",
            expectedPackageId = pkgId,
            httpClient = FakeHttpClient(textResponder = { throw UnknownHostException("api.github.com") })
        )
        val offlineRes = offlineProvider.checkForUpdate(9, "1.3.5")
        assertTrue(offlineRes is UpdateCheckResult.Error)
        assertEquals(UpdateErrorKind.OFFLINE, (offlineRes as UpdateCheckResult.Error).kind)

        // Rate limited HTTP 403 with Retry-After
        val fixedNow = 1_700_000_000_000L
        val rateLimitProvider = GitHubReleaseUpdateProvider(
            repository = "Madesh1205/MacroX",
            expectedPackageId = pkgId,
            httpClient = FakeHttpClient(
                textResponder = {
                    UpdateHttpClient.TextResponse(
                        statusCode = 403,
                        body = """{"message":"API rate limit exceeded"}""",
                        headers = mapOf("retry-after" to "120"),
                    )
                }
            ),
            clockMs = { fixedNow }
        )
        val rateRes = rateLimitProvider.checkForUpdate(9, "1.3.5")
        assertTrue(rateRes is UpdateCheckResult.Error)
        val rateErr = rateRes as UpdateCheckResult.Error
        assertEquals(UpdateErrorKind.RATE_LIMITED, rateErr.kind)
        assertEquals(fixedNow + 120_000L, rateErr.retryAfterEpochMs)

        // Play Store channel gracefully avoids direct GitHub APK installation
        val playProvider = PlayStoreUpdateProvider()
        assertEquals(UpdateDistributionChannel.GOOGLE_PLAY, playProvider.channel)
        val playRes = playProvider.checkForUpdate(9, "1.3.5")
        assertTrue(playRes is UpdateCheckResult.Error)
        assertEquals(UpdateErrorKind.CHANNEL_UNSUPPORTED, (playRes as UpdateCheckResult.Error).kind)
    }

    // 11. Installation permission unavailable -> guidance dialog + resume install when granted
    @Test
    fun scenario11_installPermissionUnavailableShowsGuidanceAndResumesOnGrant() = runBlocking {
        val payload = "verified-macrox-apk-content".toByteArray()
        val exactSha = sha256Of(payload)
        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(
                versionName = "1.4.0",
                versionCode = 12,
                apkSizeBytes = payload.size.toLong(),
                sha256 = exactSha,
            ),
            expectedPackageId = pkgId
        )
        val targetFile = UpdateUrlValidator.targetApkFile(context.cacheDir, 12)
        targetFile.writeBytes(payload)

        val fakeInstaller = FakeApkInstaller(permissionGranted = false)
        val verifier = ApkIntegrityVerifier(
            context = context,
            expectedPackageId = pkgId,
            signatureInspector = FakeSignatureInspector(
                installed = InspectedApkSignature(pkgId, 9L, setOf(validCertHash)),
                archive = InspectedApkSignature(pkgId, 12L, setOf(validCertHash)),
            )
        )
        val stubProvider = object : UpdateProvider {
            override val channel = UpdateDistributionChannel.GITHUB_DIRECT
            override suspend fun checkForUpdate(installedVersionCode: Int, installedVersionName: String) =
                UpdateCheckResult.UpdateAvailable(manifest)
        }

        val coordinator = AppUpdateCoordinator(
            context = context,
            updateProvider = stubProvider,
            preferencesStore = newIsolatedPreferencesStore(),
            verifier = verifier,
            installer = fakeInstaller,
            workManager = WorkManager.getInstance(context),
            installedVersionCode = 9,
            installedVersionName = "1.3.5",
            expectedPackageId = pkgId,
            isNetworkAvailable = { true },
        )

        coordinator.checkForUpdatesManual()
        awaitCondition { coordinator.uiState.value.hasUpdateAvailable }

        coordinator.installVerifiedUpdate()
        awaitCondition { coordinator.uiState.value.showInstallPermissionDialog }
        assertTrue(coordinator.uiState.value.pendingInstallAfterPermission)
        assertTrue("Installer must not launch while permission is denied", fakeInstaller.launchedFiles.isEmpty())

        // Verify AndroidApkInstaller builds valid ACTION_MANAGE_UNKNOWN_APP_SOURCES intent
        val realInstaller = AndroidApkInstaller(context)
        val settingsIntent = realInstaller.buildUnknownSourcesSettingsIntent()
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, settingsIntent.action)
        assertEquals("package:${context.packageName}", settingsIntent.dataString)

        // User grants permission in Android Settings and returns to MacroX -> auto-launches verified installer
        coordinator.openInstallPermissionSettings()
        assertEquals(1, fakeInstaller.settingsOpenedCount)
        fakeInstaller.permissionGranted = true
        coordinator.onHostResumed()
        awaitCondition { fakeInstaller.launchedFiles.size == 1 }
        assertEquals(targetFile.absolutePath, fakeInstaller.launchedFiles.single().absolutePath)
        assertFalse(coordinator.uiState.value.showInstallPermissionDialog)
    }

    // 12. User cancellation & Later dismissal (persistent badge preserved)
    @Test
    fun scenario12_userCancellationAndLaterDismissalKeepPersistentIndicator() = runBlocking {
        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(versionName = "1.4.5", versionCode = 14, apkSizeBytes = 2048L),
            expectedPackageId = pkgId
        )
        val stubProvider = object : UpdateProvider {
            override val channel = UpdateDistributionChannel.GITHUB_DIRECT
            override suspend fun checkForUpdate(installedVersionCode: Int, installedVersionName: String) =
                UpdateCheckResult.UpdateAvailable(manifest)
        }
        val coordinator = AppUpdateCoordinator(
            context = context,
            updateProvider = stubProvider,
            preferencesStore = newIsolatedPreferencesStore(),
            verifier = ApkIntegrityVerifier(context, pkgId),
            installer = FakeApkInstaller(permissionGranted = true),
            workManager = WorkManager.getInstance(context),
            installedVersionCode = 9,
            installedVersionName = "1.3.5",
            expectedPackageId = pkgId,
            isNetworkAvailable = { true },
        )

        coordinator.checkForUpdatesManual()
        awaitCondition { coordinator.uiState.value.showUpdateDialog }

        // User taps "Later" -> dialog closes, persistent Settings indicator stays true
        coordinator.dismissUpdateDialog()
        assertFalse(coordinator.uiState.value.showUpdateDialog)
        assertTrue("Persistent update indicator must remain available after Later", coordinator.uiState.value.hasUpdateAvailable)

        // User opens dialog again, triggers cancel -> partial file cleaned & Cancelled state emitted
        coordinator.openUpdateDialog()
        assertTrue(coordinator.uiState.value.showUpdateDialog)
        val partFile = UpdateUrlValidator.partialApkFile(context.cacheDir, 14)
        partFile.writeBytes(byteArrayOf(1, 2, 3))
        coordinator.cancelDownload()
        assertEquals(UpdateDownloadState.Cancelled, coordinator.uiState.value.downloadState)
        awaitCondition { !partFile.exists() }
    }

    // 13. Existing user data preservation (Room macros, floating buttons, DataStore settings intact)
    @Test
    fun scenario13_updateWorkflowPreservesExistingUserMacrosAndSettings() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val now = System.currentTimeMillis()
            val macroId = db.macroDao().insertMacro(
                MacroEntity(
                    name = "Combo Finisher",
                    description = "Saved user combo",
                    strokesJson = "[]",
                    recordedWidth = 1080,
                    recordedHeight = 2400,
                    recordedOrientation = 1,
                    defaultSpeed = 1.0f,
                    repeatMode = "ONCE",
                    repeatCount = 1,
                    createdAt = now,
                    updatedAt = now,
                    lastPlayedAt = null,
                )
            )
            db.floatingButtonDao().insertButton(
                FloatingButtonEntity(
                    macroId = macroId,
                    label = "COMBO",
                    colorArgb = 0xFF7C3AEDL,
                    sizeDp = 56,
                    alpha = 0.9f,
                    posX = 120,
                    posY = 340,
                    isEnabled = true,
                )
            )
            val settingsRepo = SettingsRepository(context)
            settingsRepo.updateDefaultSpeed(1.75f)
            settingsRepo.updateVolumeDownEmergencyStop(false)

            // Execute full update check & cache persistence
            val manifest = UpdateManifestParser.parseManifestJson(
                buildManifestJson(versionName = "1.5.0", versionCode = 15, apkSizeBytes = 1024L),
                expectedPackageId = pkgId
            )
            val store = newIsolatedPreferencesStore()
            store.saveUpdateAvailable(manifest, System.currentTimeMillis())

            // Verify user macros, floating buttons, and settings are completely untouched
            val savedMacros = db.macroDao().observeAllMacros().first()
            val savedButtons = db.floatingButtonDao().observeAllButtons().first()
            val savedSettings = settingsRepo.settingsFlow.first()

            assertEquals(1, savedMacros.size)
            assertEquals("Combo Finisher", savedMacros.first().name)
            assertEquals(1, savedButtons.size)
            assertEquals("COMBO", savedButtons.first().label)
            assertEquals(1.75f, savedSettings.defaultPlaybackSpeed, 0.001f)
            assertFalse(savedSettings.volumeDownEmergencyStop)
        } finally {
            db.close()
        }
    }

    // 14. Defect #3: Large 16 KB releaseNotes stays safely under WorkManager 10 KB Data ceiling
    @Test
    fun scenario14_largeReleaseNotesManifestStaysUnderWorkManagerDataLimitAndSupportsFallback() = runBlocking {
        val payload = ByteArray(2048) { (it % 199).toByte() }
        val exactSha = sha256Of(payload)
        val hugeReleaseNotes = "Changelog entry line with details. ".repeat(450).take(16_000)
        assertTrue("Release notes must exceed 10 KB to exercise WorkManager ceiling", hugeReleaseNotes.length > Data.MAX_DATA_BYTES)

        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(
                versionName = "1.6.0",
                versionCode = 16,
                apkSizeBytes = payload.size.toLong(),
                sha256 = exactSha,
                releaseNotes = hugeReleaseNotes,
            ),
            expectedPackageId = pkgId
        )

        // Building WorkManager input Data must NOT throw IllegalStateException and must remain tiny
        val inputData = ApkDownloadWorker.buildInputData(
            cacheDir = context.cacheDir,
            manifest = manifest,
            installedVersionCode = 10,
            expectedPackageId = pkgId,
        )
        val serializedSize = inputData.toByteArray().size
        assertTrue("WorkManager Data must stay well below 10 KB, was $serializedSize bytes", serializedSize < 1024)
        assertTrue(
            "Confined manifest reference file must be created in cacheDir/updates",
            UpdateUrlValidator.manifestRefFile(context.cacheDir, 16).isFile
        )

        ApkDownloadWorker.httpClientFactory = {
            FakeHttpClient(
                streamResponder = {
                    UpdateHttpClient.StreamResponse(
                        statusCode = 200,
                        contentLength = payload.size.toLong(),
                        bodyStream = ByteArrayInputStream(payload),
                        closeAction = {},
                    )
                }
            )
        }
        ApkDownloadWorker.verifierFactory = { ctx, pkg ->
            ApkIntegrityVerifier(
                context = ctx,
                expectedPackageId = pkg,
                signatureInspector = FakeSignatureInspector(
                    installed = InspectedApkSignature(pkgId, 10L, setOf(validCertHash)),
                    archive = InspectedApkSignature(pkgId, 16L, setOf(validCertHash)),
                )
            )
        }

        // Primary path via persisted manifest ref file succeeds
        val worker1 = TestListenableWorkerBuilder<ApkDownloadWorker>(context)
            .setInputData(inputData)
            .build()
        val res1 = worker1.doWork()
        assertTrue("Worker with 16 KB releaseNotes must succeed via manifest ref, got $res1", res1 is ListenableWorker.Result.Success)

        // Fallback path: if cacheDir manifest ref file is evicted, worker recovers from UpdatePreferencesStore
        val isolatedStore = newIsolatedPreferencesStore()
        isolatedStore.saveUpdateAvailable(manifest, System.currentTimeMillis())
        ApkDownloadWorker.preferencesStoreFactory = { isolatedStore }
        assertTrue(UpdateUrlValidator.manifestRefFile(context.cacheDir, 16).delete())
        assertTrue(UpdateUrlValidator.targetApkFile(context.cacheDir, 16).delete())

        val worker2 = TestListenableWorkerBuilder<ApkDownloadWorker>(context)
            .setInputData(inputData)
            .build()
        val res2 = worker2.doWork()
        assertTrue("Worker must recover manifest from DataStore if cache ref was evicted, got $res2", res2 is ListenableWorker.Result.Success)
    }

    // 15. Defect #4A: Process death preserves active WorkManager .part file while cleaning interrupted/stale files
    @Test
    fun scenario15_processDeathPreservesActivePartFileAndCleansInterruptedOrStaleFiles() = runBlocking {
        val workManager = WorkManager.getInstance(context)
        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(versionName = "1.7.0", versionCode = 17, apkSizeBytes = 2048L),
            expectedPackageId = pkgId
        )
        val store = newIsolatedPreferencesStore()
        store.saveUpdateAvailable(manifest, System.currentTimeMillis())

        // Enqueue a constrained WorkRequest so it remains ENQUEUED (active) in WorkManager across simulated process death
        val activeInput = ApkDownloadWorker.buildInputData(context.cacheDir, manifest, 10, pkgId)
        val activeReq = OneTimeWorkRequestBuilder<ApkDownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            .addTag(ApkDownloadWorker.versionTag(17))
            .setInputData(activeInput)
            .build()
        workManager.enqueueUniqueWork(ApkDownloadWorker.UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, activeReq).result.get()

        val activePartFile = UpdateUrlValidator.partialApkFile(context.cacheDir, 17).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val activeManifestRef = UpdateUrlValidator.manifestRefFile(context.cacheDir, 17)
        val interruptedOtherPart = UpdateUrlValidator.partialApkFile(context.cacheDir, 15).apply { writeBytes(byteArrayOf(9, 9)) }
        val staleInstalledApk = UpdateUrlValidator.targetApkFile(context.cacheDir, 9).apply { writeBytes(byteArrayOf(7, 7)) }

        val stubProvider = object : UpdateProvider {
            override val channel = UpdateDistributionChannel.GITHUB_DIRECT
            override suspend fun checkForUpdate(installedVersionCode: Int, installedVersionName: String) =
                UpdateCheckResult.UpdateAvailable(manifest)
        }

        // Simulate app restart after process death while WorkManager job is still active
        val coordinatorAfterRestart = AppUpdateCoordinator(
            context = context,
            updateProvider = stubProvider,
            preferencesStore = store,
            verifier = ApkIntegrityVerifier(context, pkgId),
            installer = FakeApkInstaller(),
            workManager = workManager,
            installedVersionCode = 10,
            installedVersionName = "1.3.6",
            expectedPackageId = pkgId,
            isNetworkAvailable = { true },
        )
        coordinatorAfterRestart.checkOnAppStart()
        awaitCondition { coordinatorAfterRestart.uiState.value.availableUpdate?.versionCode == 17 }

        assertTrue("Active WorkManager download .part file MUST NOT be deleted on restart", activePartFile.exists())
        assertTrue("Active WorkManager manifest ref file MUST NOT be deleted on restart", activeManifestRef.exists())
        assertFalse("Orphaned .part file for non-active version must be cleaned", interruptedOtherPart.exists())
        assertFalse("Stale APK <= installedVersionCode must be cleaned", staleInstalledApk.exists())
        assertTrue("Coordinator must reflect active download after restart", coordinatorAfterRestart.uiState.value.isDownloadActive)

        // Now cancel work so no download is active -> next restart must recognize v17 .part as interrupted and delete it
        workManager.cancelUniqueWork(ApkDownloadWorker.UNIQUE_WORK_NAME).result.get()
        val coordinatorAfterInterrupt = AppUpdateCoordinator(
            context = context,
            updateProvider = stubProvider,
            preferencesStore = store,
            verifier = ApkIntegrityVerifier(context, pkgId),
            installer = FakeApkInstaller(),
            workManager = workManager,
            installedVersionCode = 10,
            installedVersionName = "1.3.6",
            expectedPackageId = pkgId,
            isNetworkAvailable = { true },
        )
        coordinatorAfterInterrupt.checkOnAppStart()
        awaitCondition { !activePartFile.exists() }
        assertFalse("Interrupted .part file with no active work must be cleaned on next start", activePartFile.exists())
    }

    // 16. Defect #4B: Old FAILED WorkInfo states never replay across restarts or newer versions, and retry works cleanly
    @Test
    fun scenario16_staleFailedWorkInfoDoesNotReplayAcrossRestartsAndAllowsSafeRetry() = runBlocking {
        val workManager = WorkManager.getInstance(context)
        val payload = ByteArray(1024) { 42 }
        val exactSha = sha256Of(payload)
        val manifestV12 = UpdateManifestParser.parseManifestJson(
            buildManifestJson(versionName = "1.4.0", versionCode = 12, apkSizeBytes = payload.size.toLong(), sha256 = exactSha),
            expectedPackageId = pkgId
        )
        val manifestV13 = UpdateManifestParser.parseManifestJson(
            buildManifestJson(versionName = "1.5.0", versionCode = 13, apkSizeBytes = payload.size.toLong(), sha256 = exactSha),
            expectedPackageId = pkgId
        )

        // Force an initial failing WorkManager job for v12
        ApkDownloadWorker.httpClientFactory = {
            FakeHttpClient(streamResponder = { throw IOException("Simulated network drop") })
        }
        val failingReq = OneTimeWorkRequestBuilder<ApkDownloadWorker>()
            .addTag(ApkDownloadWorker.versionTag(12))
            .setInputData(ApkDownloadWorker.buildInputData(context.cacheDir, manifestV12, 10, pkgId))
            .build()
        workManager.enqueueUniqueWork(ApkDownloadWorker.UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, failingReq).result.get()
        awaitCondition { workManager.getWorkInfoById(failingReq.id).get()?.state == WorkInfo.State.FAILED }
        val failedInfo = workManager.getWorkInfoById(failingReq.id).get()
        assertEquals(WorkInfo.State.FAILED, failedInfo?.state)

        // Case A: Newer version v13 is now available -> old FAILED v12 work must NOT replay!
        val storeV13 = newIsolatedPreferencesStore()
        storeV13.saveUpdateAvailable(manifestV13, System.currentTimeMillis())
        val coordinatorV13 = AppUpdateCoordinator(
            context = context,
            updateProvider = object : UpdateProvider {
                override val channel = UpdateDistributionChannel.GITHUB_DIRECT
                override suspend fun checkForUpdate(installedVersionCode: Int, installedVersionName: String) =
                    UpdateCheckResult.UpdateAvailable(manifestV13)
            },
            preferencesStore = storeV13,
            verifier = ApkIntegrityVerifier(context, pkgId),
            installer = FakeApkInstaller(),
            workManager = workManager,
            installedVersionCode = 10,
            installedVersionName = "1.3.6",
            expectedPackageId = pkgId,
            isNetworkAvailable = { true },
        )
        coordinatorV13.checkOnAppStart()
        awaitCondition { coordinatorV13.uiState.value.availableUpdate?.versionCode == 13 }
        delay(100L)
        assertFalse(
            "Old FAILED work for v12 must never replay when v13 is available",
            coordinatorV13.uiState.value.downloadState is UpdateDownloadState.Failed
        )

        // Re-enqueue a FAILED v12 job to test Case B (same version, prior session already consumed/not pending)
        val failingReq2 = OneTimeWorkRequestBuilder<ApkDownloadWorker>()
            .addTag(ApkDownloadWorker.versionTag(12))
            .setInputData(ApkDownloadWorker.buildInputData(context.cacheDir, manifestV12, 10, pkgId))
            .build()
        workManager.enqueueUniqueWork(ApkDownloadWorker.UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, failingReq2).result.get()
        awaitCondition { workManager.getWorkInfoById(failingReq2.id).get()?.state == WorkInfo.State.FAILED }
        assertEquals(WorkInfo.State.FAILED, workManager.getWorkInfoById(failingReq2.id).get()?.state)

        val storeV12 = newIsolatedPreferencesStore()
        storeV12.saveUpdateAvailable(manifestV12, System.currentTimeMillis())
        // pendingDownloadWorkId is empty (e.g., subsequent cold restart after prior failure)
        val coordinatorV12 = AppUpdateCoordinator(
            context = context,
            updateProvider = object : UpdateProvider {
                override val channel = UpdateDistributionChannel.GITHUB_DIRECT
                override suspend fun checkForUpdate(installedVersionCode: Int, installedVersionName: String) =
                    UpdateCheckResult.UpdateAvailable(manifestV12)
            },
            preferencesStore = storeV12,
            verifier = ApkIntegrityVerifier(
                context = context,
                expectedPackageId = pkgId,
                signatureInspector = FakeSignatureInspector(
                    installed = InspectedApkSignature(pkgId, 10L, setOf(validCertHash)),
                    archive = InspectedApkSignature(pkgId, 12L, setOf(validCertHash)),
                )
            ),
            installer = FakeApkInstaller(permissionGranted = true),
            workManager = workManager,
            installedVersionCode = 10,
            installedVersionName = "1.3.6",
            expectedPackageId = pkgId,
            isNetworkAvailable = { true },
        )
        coordinatorV12.checkOnAppStart()
        awaitCondition { coordinatorV12.uiState.value.availableUpdate?.versionCode == 12 }
        delay(100L)
        assertEquals(
            "Historical FAILED work from a prior session must not replay on fresh startup",
            UpdateDownloadState.Idle,
            coordinatorV12.uiState.value.downloadState
        )

        // Case C: User taps Update Now / Retry -> replaces failed job cleanly and succeeds
        ApkDownloadWorker.httpClientFactory = {
            FakeHttpClient(
                streamResponder = {
                    UpdateHttpClient.StreamResponse(
                        statusCode = 200,
                        contentLength = payload.size.toLong(),
                        bodyStream = ByteArrayInputStream(payload),
                        closeAction = {},
                    )
                }
            )
        }
        ApkDownloadWorker.verifierFactory = { ctx, pkg ->
            ApkIntegrityVerifier(
                context = ctx,
                expectedPackageId = pkg,
                signatureInspector = FakeSignatureInspector(
                    installed = InspectedApkSignature(pkgId, 10L, setOf(validCertHash)),
                    archive = InspectedApkSignature(pkgId, 12L, setOf(validCertHash)),
                )
            )
        }
        coordinatorV12.startDownload()
        awaitCondition {
            workManager.getWorkInfosForUniqueWork(ApkDownloadWorker.UNIQUE_WORK_NAME).get()
                .firstOrNull()?.let { it.id != failingReq2.id } == true
        }
        val retryWorkId = workManager.getWorkInfosForUniqueWork(ApkDownloadWorker.UNIQUE_WORK_NAME)
            .get()
            .first()
            .id
        WorkManagerTestInitHelper.getTestDriver(context)?.setAllConstraintsMet(retryWorkId)
        awaitCondition { coordinatorV12.uiState.value.downloadState is UpdateDownloadState.ReadyToInstall }
    }

    // 17. Defect #5A: startDownload() runs cached-APK SHA-256 & archive inspection off the main thread
    @Test
    fun scenario17_startDownloadOffloadsApkHashingAndArchiveInspectionOffMainThread() = runBlocking {
        val payload = "cached-verified-apk-bytes".toByteArray()
        val exactSha = sha256Of(payload)
        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(versionName = "1.8.0", versionCode = 18, apkSizeBytes = payload.size.toLong(), sha256 = exactSha),
            expectedPackageId = pkgId
        )
        val cachedFile = UpdateUrlValidator.targetApkFile(context.cacheDir, 18)
        cachedFile.writeBytes(payload)

        val inspectThreadName = AtomicReference<String?>(null)
        val callingThreadName = Thread.currentThread().name
        val bgExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "macrox-update-io-test")
        }
        val bgDispatcher = bgExecutor.asCoroutineDispatcher()
        try {
            val verifier = ApkIntegrityVerifier(
                context = context,
                expectedPackageId = pkgId,
                signatureInspector = object : PackageSignatureInspector {
                    override fun inspectInstalledApp(context: Context) =
                        InspectedApkSignature(pkgId, 10L, setOf(validCertHash))

                    override fun inspectArchiveApk(context: Context, apkFile: File): InspectedApkSignature {
                        inspectThreadName.set(Thread.currentThread().name)
                        return InspectedApkSignature(pkgId, 18L, setOf(validCertHash))
                    }
                }
            )
            val fakeInstaller = FakeApkInstaller(permissionGranted = true)
            val coordinator = AppUpdateCoordinator(
                context = context,
                updateProvider = object : UpdateProvider {
                    override val channel = UpdateDistributionChannel.GITHUB_DIRECT
                    override suspend fun checkForUpdate(installedVersionCode: Int, installedVersionName: String) =
                        UpdateCheckResult.UpdateAvailable(manifest)
                },
                preferencesStore = newIsolatedPreferencesStore(),
                verifier = verifier,
                installer = fakeInstaller,
                workManager = WorkManager.getInstance(context),
                installedVersionCode = 10,
                installedVersionName = "1.3.6",
                expectedPackageId = pkgId,
                isNetworkAvailable = { true },
                ioDispatcher = bgDispatcher,
            )

            coordinator.checkForUpdatesManual()
            awaitCondition { coordinator.uiState.value.availableUpdate?.versionCode == 18 }
            inspectThreadName.set(null)

            // Invoke startDownload() directly from the test/UI thread
            coordinator.startDownload()
            awaitCondition { fakeInstaller.launchedFiles.size == 1 }

            assertTrue(
                "APK archive inspection must execute on IO dispatcher thread (was: ${inspectThreadName.get()})",
                inspectThreadName.get()?.startsWith("macrox-update-io-test") == true
            )
            assertFalse("APK hashing/inspection must never run synchronously on caller/main thread", inspectThreadName.get() == callingThreadName)
        } finally {
            bgExecutor.shutdownNow()
        }
    }

    // 18. Defect #5B: Cancelling ApkDownloadWorker actively cancels the in-flight HTTP call immediately
    @Test
    fun scenario18_workerCancellationActivelyCancelsInFlightHttpStream() = runBlocking {
        val manifest = UpdateManifestParser.parseManifestJson(
            buildManifestJson(versionName = "1.9.0", versionCode = 19, apkSizeBytes = 1024 * 1024L),
            expectedPackageId = pkgId
        )
        val readEnteredLatch = CountDownLatch(1)
        val streamUnblockLatch = CountDownLatch(1)
        val cancelInvoked = AtomicBoolean(false)

        ApkDownloadWorker.httpClientFactory = {
            FakeHttpClient(
                streamResponder = {
                    val blockingStream = object : InputStream() {
                        override fun read(): Int = read(ByteArray(1), 0, 1)
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            readEnteredLatch.countDown()
                            streamUnblockLatch.await(10, TimeUnit.SECONDS)
                            throw IOException("OkHttp call canceled")
                        }
                    }
                    UpdateHttpClient.StreamResponse(
                        statusCode = 200,
                        contentLength = manifest.apkSizeBytes,
                        bodyStream = blockingStream,
                        closeAction = { streamUnblockLatch.countDown() },
                        cancelAction = {
                            cancelInvoked.set(true)
                            streamUnblockLatch.countDown()
                        },
                    )
                }
            )
        }

        val worker = TestListenableWorkerBuilder<ApkDownloadWorker>(context)
            .setInputData(ApkDownloadWorker.buildInputData(context.cacheDir, manifest, 10, pkgId))
            .build()

        var threwCancellation = false
        val job = launch(Dispatchers.IO) {
            try {
                worker.doWork()
            } catch (ce: CancellationException) {
                threwCancellation = true
                throw ce
            }
        }

        assertTrue("Worker should enter stream read", readEnteredLatch.await(3, TimeUnit.SECONDS))
        job.cancel()
        withTimeout(3_000L) { job.join() }

        assertTrue("In-flight HTTP cancelAction must be triggered immediately on worker cancel", cancelInvoked.get())
        assertTrue("Cancelled worker must propagate CancellationException", threwCancellation)
        assertFalse(
            "Partial file must be removed upon cancellation",
            UpdateUrlValidator.partialApkFile(context.cacheDir, 19).exists()
        )
    }

    // 19. Defect #5C: Relative HTTP redirect locations resolved safely before HTTPS + GitHub host allowlist validation
    @Test
    fun scenario19_relativeRedirectsResolvedAndValidatedAgainstHttpsGitHubAllowlist() = runBlocking {
        val base = "https://github.com/Madesh1205/MacroX/releases/download/v1.4.0/MacroX.apk"

        // Valid relative & absolute GitHub HTTPS redirects
        assertEquals(
            "https://github.com/Madesh1205/MacroX/releases/download/v1.4.0/MacroX-signed.apk",
            UpdateUrlValidator.resolveAndValidateRedirectUrl(base, "/Madesh1205/MacroX/releases/download/v1.4.0/MacroX-signed.apk")
        )
        assertEquals(
            "https://github.com/Madesh1205/MacroX/releases/download/v1.4.0/MacroX-signed.apk",
            UpdateUrlValidator.resolveAndValidateRedirectUrl(base, "./MacroX-signed.apk")
        )
        assertEquals(
            "https://objects.githubusercontent.com/github-production-release-asset/12345",
            UpdateUrlValidator.resolveAndValidateRedirectUrl(base, "https://objects.githubusercontent.com/github-production-release-asset/12345")
        )

        // Malicious / downgraded redirects MUST be rejected
        assertNull(
            "Protocol-relative redirect to untrusted host must be blocked",
            UpdateUrlValidator.resolveAndValidateRedirectUrl(base, "//evil.example.com/malicious.apk")
        )
        assertNull(
            "Cleartext HTTP downgrade redirect must be blocked",
            UpdateUrlValidator.resolveAndValidateRedirectUrl(base, "http://github.com/Madesh1205/MacroX/releases/download/v1.4.0/MacroX.apk")
        )
        assertNull(
            "Untrusted HTTPS host redirect must be blocked",
            UpdateUrlValidator.resolveAndValidateRedirectUrl(base, "https://evil.example.com/MacroX.apk")
        )
        assertNull(
            "Userinfo smuggling redirect must be blocked",
            UpdateUrlValidator.resolveAndValidateRedirectUrl(base, "https://github.com@evil.example.com/MacroX.apk")
        )

        // End-to-end OkHttpUpdateHttpClient test with simulated 302 relative redirect -> 200 OK
        val mockRedirectClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                when (req.url.toString()) {
                    base -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "/Madesh1205/MacroX/releases/download/v1.4.0/MacroX-final.apk")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()

                    "https://github.com/Madesh1205/MacroX/releases/download/v1.4.0/MacroX-final.apk" -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("relative-redirect-ok".toResponseBody("application/octet-stream".toMediaType()))
                        .build()

                    "https://github.com/Madesh1205/MacroX/releases/download/v1.4.0/evil-hop.apk" -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "//evil.example.com/hijack.apk")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()

                    else -> error("Unexpected URL: ${req.url}")
                }
            }
            .build()

        val httpClient = OkHttpUpdateHttpClient(mockRedirectClient)
        val okText = httpClient.getText(base, maxBytes = 1024, acceptHeader = "text/plain")
        assertEquals(200, okText.statusCode)
        assertEquals("relative-redirect-ok", okText.body)

        var blockedEvilRedirect = false
        try {
            httpClient.getText(
                "https://github.com/Madesh1205/MacroX/releases/download/v1.4.0/evil-hop.apk",
                maxBytes = 1024
            )
        } catch (_: SecurityException) {
            blockedEvilRedirect = true
        }
        assertTrue("Protocol-relative redirect to untrusted host must throw SecurityException", blockedEvilRedirect)
    }

    private suspend fun awaitCondition(timeoutMs: Long = 4000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(20L)
            }
        }
    }
}

