package com.example.update

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WorkManager worker that downloads a MacroX release APK into app-private `cacheDir/updates/`,
 * reports live byte progress, actively cancels in-flight HTTP calls on WorkManager cancellation,
 * cleans interrupted partial files safely, and ALWAYS verifies SHA-256 + package ID + versionCode
 * + signing certificate via [ApkIntegrityVerifier] before reporting success.
 *
 * Uses a compact persisted manifest reference in WorkManager `Data` (well below WorkManager's
 * 10,240-byte ceiling regardless of release notes length).
 */
class ApkDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val targetVersionCode = inputData.getInt(KEY_TARGET_VERSION_CODE, -1)
        val manifestRefName = inputData.getString(KEY_MANIFEST_REF_NAME)
        val installedVersionCode = inputData.getInt(KEY_INSTALLED_VERSION_CODE, BuildConfig.VERSION_CODE)
        val expectedPackageId = inputData.getString(KEY_EXPECTED_PACKAGE_ID) ?: BuildConfig.APPLICATION_ID

        val updatesDir = UpdateUrlValidator.updatesDirectory(applicationContext.cacheDir)
        val manifest = try {
            loadValidatedManifest(
                updatesDir = updatesDir,
                manifestRefName = manifestRefName,
                targetVersionCode = targetVersionCode,
                expectedPackageId = expectedPackageId,
            )
        } catch (e: Exception) {
            return@withContext failureData(
                kind = UpdateErrorKind.INVALID_MANIFEST,
                message = "Invalid update manifest: ${e.message ?: "parse error"}",
                versionCode = targetVersionCode,
            )
        }

        if (manifest.versionCode <= installedVersionCode) {
            return@withContext failureData(
                kind = UpdateErrorKind.INVALID_MANIFEST,
                message = "Target update version is not newer than the installed app.",
                versionCode = manifest.versionCode,
            )
        }

        val partFile = UpdateUrlValidator.partialApkFile(applicationContext.cacheDir, manifest.versionCode)
        val finalFile = UpdateUrlValidator.targetApkFile(applicationContext.cacheDir, manifest.versionCode)

        // Clean any stale partial files from previous/other downloads before starting
        cleanupPartialFiles(updatesDir)

        // If an already-downloaded file for this version exists and passes full verification, reuse it!
        val verifier = verifierFactory(applicationContext, expectedPackageId)
        if (finalFile.exists()) {
            val existingCheck = verifier.verify(
                apkFile = finalFile,
                manifest = manifest,
                installedVersionCode = installedVersionCode,
                deleteOnFailure = true,
            )
            if (existingCheck is ApkVerificationResult.Valid) {
                return@withContext Result.success(
                    workDataOf(
                        KEY_OUT_APK_PATH to finalFile.absolutePath,
                        KEY_OUT_SHA256 to existingCheck.sha256,
                        KEY_OUT_VERSION_CODE to manifest.versionCode,
                    )
                )
            }
        }

        setProgress(
            workDataOf(
                KEY_PROGRESS_PHASE to PHASE_DOWNLOADING,
                KEY_PROGRESS_DOWNLOADED to 0L,
                KEY_PROGRESS_TOTAL to manifest.apkSizeBytes,
                KEY_PROGRESS_VERSION_CODE to manifest.versionCode,
            )
        )

        val httpClient = httpClientFactory()
        try {
            val earlyFailure: Result? = httpClient.openStream(manifest.apkDownloadUrl).use { streamResponse ->
                coroutineScope {
                    val finishedReading = AtomicBoolean(false)
                    val cancelWatcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            if (!finishedReading.get()) {
                                runCatching { streamResponse.cancelAction() }
                            }
                        }
                    }
                    try {
                        val expectedTotal = manifest.apkSizeBytes
                        if (streamResponse.contentLength > 0L && streamResponse.contentLength != expectedTotal) {
                            return@coroutineScope failureData(
                                kind = UpdateErrorKind.INTEGRITY_MISMATCH,
                                message = "Server file size (${streamResponse.contentLength} B) does not match manifest ($expectedTotal B).",
                                versionCode = manifest.versionCode,
                            )
                        }

                        var downloaded = 0L
                        var lastProgressEmitMs = 0L
                        val buffer = ByteArray(32 * 1024)

                        FileOutputStream(partFile).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (isStopped) {
                                    runCatching { streamResponse.cancelAction() }
                                    throw CancellationException("Download cancelled by user.")
                                }
                                val bytesRead = streamResponse.bodyStream.read(buffer)
                                if (bytesRead == -1) break

                                downloaded += bytesRead
                                if (downloaded > expectedTotal || downloaded > UpdateUrlValidator.MAX_APK_SIZE_BYTES) {
                                    throw IOException("Downloaded APK exceeded expected manifest size ($expectedTotal B).")
                                }
                                output.write(buffer, 0, bytesRead)

                                val now = System.currentTimeMillis()
                                if (now - lastProgressEmitMs >= 180L || downloaded == expectedTotal) {
                                    lastProgressEmitMs = now
                                    setProgress(
                                        workDataOf(
                                            KEY_PROGRESS_PHASE to PHASE_DOWNLOADING,
                                            KEY_PROGRESS_DOWNLOADED to downloaded,
                                            KEY_PROGRESS_TOTAL to expectedTotal,
                                            KEY_PROGRESS_VERSION_CODE to manifest.versionCode,
                                        )
                                    )
                                }
                            }
                            output.flush()
                        }

                        if (downloaded != expectedTotal) {
                            safeDelete(partFile)
                            return@coroutineScope failureData(
                                kind = UpdateErrorKind.DOWNLOAD_FAILED,
                                message = "Download interrupted ($downloaded / $expectedTotal bytes received). Tap Retry to try again.",
                                versionCode = manifest.versionCode,
                            )
                        }
                        null
                    } finally {
                        finishedReading.set(true)
                        cancelWatcher.cancel()
                    }
                }
            }
            if (earlyFailure != null) {
                return@withContext earlyFailure
            }
        } catch (ce: CancellationException) {
            safeDelete(partFile)
            throw ce
        } catch (se: SecurityException) {
            safeDelete(partFile)
            return@withContext failureData(
                kind = UpdateErrorKind.DOWNLOAD_FAILED,
                message = se.message ?: "Blocked untrusted download redirect.",
                versionCode = manifest.versionCode,
            )
        } catch (io: IOException) {
            safeDelete(partFile)
            if (isStopped || !currentCoroutineContext().isActive) {
                throw CancellationException("Download cancelled.", io)
            }
            return@withContext failureData(
                kind = UpdateErrorKind.DOWNLOAD_FAILED,
                message = io.message ?: "Download interrupted due to a network error.",
                versionCode = manifest.versionCode,
            )
        } catch (e: Exception) {
            safeDelete(partFile)
            if (isStopped || !currentCoroutineContext().isActive) {
                throw CancellationException("Download cancelled.", e)
            }
            return@withContext failureData(
                kind = UpdateErrorKind.DOWNLOAD_FAILED,
                message = "Download failed: ${e.message ?: "unexpected error"}",
                versionCode = manifest.versionCode,
            )
        }

        // Move completed download into final confined path
        safeDelete(finalFile)
        if (!partFile.renameTo(finalFile)) {
            safeDelete(partFile)
            return@withContext failureData(
                kind = UpdateErrorKind.DOWNLOAD_FAILED,
                message = "Could not finalize downloaded update file.",
                versionCode = manifest.versionCode,
            )
        }

        setProgress(
            workDataOf(
                KEY_PROGRESS_PHASE to PHASE_VERIFYING,
                KEY_PROGRESS_DOWNLOADED to manifest.apkSizeBytes,
                KEY_PROGRESS_TOTAL to manifest.apkSizeBytes,
                KEY_PROGRESS_VERSION_CODE to manifest.versionCode,
            )
        )

        val verification = verifier.verify(
            apkFile = finalFile,
            manifest = manifest,
            installedVersionCode = installedVersionCode,
            deleteOnFailure = true,
        )

        return@withContext when (verification) {
            is ApkVerificationResult.Valid -> Result.success(
                workDataOf(
                    KEY_OUT_APK_PATH to verification.apkFile.absolutePath,
                    KEY_OUT_SHA256 to verification.sha256,
                    KEY_OUT_VERSION_CODE to manifest.versionCode,
                )
            )

            is ApkVerificationResult.Rejected -> failureData(
                kind = verification.kind,
                message = verification.reason,
                versionCode = manifest.versionCode,
            )
        }
    }

    private suspend fun loadValidatedManifest(
        updatesDir: File,
        manifestRefName: String?,
        targetVersionCode: Int,
        expectedPackageId: String,
    ): UpdateManifest {
        // 1. Primary path: load from confined persisted manifest reference file in cacheDir/updates/
        if (!manifestRefName.isNullOrBlank()) {
            if (!UpdateUrlValidator.isSafeManifestRefFileName(manifestRefName)) {
                throw IllegalArgumentException("Unsafe manifest reference filename.")
            }
            val refFile = File(updatesDir, manifestRefName)
            if (UpdateUrlValidator.isConfinedToUpdatesDir(applicationContext.cacheDir, refFile) && refFile.isFile) {
                val json = readBoundedUtf8File(refFile, UpdateUrlValidator.MAX_MANIFEST_JSON_BYTES)
                val parsed = UpdateManifestParser.parseManifestJson(json, expectedPackageId)
                if (targetVersionCode > 0 && parsed.versionCode != targetVersionCode) {
                    throw IllegalArgumentException(
                        "Manifest reference versionCode (${parsed.versionCode}) does not match target ($targetVersionCode)."
                    )
                }
                return parsed
            }
        }

        // 2. Resilient fallback across cache eviction: load from isolated UpdatePreferencesStore DataStore
        val snapshot = preferencesStoreFactory(applicationContext).readSnapshot()
        if (snapshot.cachedManifestJson.isNotBlank()) {
            val parsed = UpdateManifestParser.parseManifestJson(snapshot.cachedManifestJson, expectedPackageId)
            if (targetVersionCode <= 0 || parsed.versionCode == targetVersionCode) {
                return parsed
            }
        }

        throw IllegalArgumentException("Persisted update manifest reference not found for version $targetVersionCode.")
    }

    private fun readBoundedUtf8File(file: File, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Persisted manifest reference exceeded safety limit ($maxBytes bytes).")
                }
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun failureData(
        kind: UpdateErrorKind,
        message: String,
        versionCode: Int,
    ): Result {
        return Result.failure(
            workDataOf(
                KEY_ERROR_KIND to kind.name,
                KEY_ERROR_MESSAGE to message,
                KEY_OUT_VERSION_CODE to versionCode,
            )
        )
    }

    private fun cleanupPartialFiles(updatesDir: File) {
        updatesDir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".part")) {
                safeDelete(file)
            }
        }
    }

    private fun safeDelete(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "macrox_apk_update_download"
        private const val VERSION_TAG_PREFIX = "macrox_update_version_"

        const val KEY_TARGET_VERSION_CODE = "target_version_code"
        const val KEY_MANIFEST_REF_NAME = "manifest_ref_name"
        const val KEY_INSTALLED_VERSION_CODE = "installed_version_code"
        const val KEY_EXPECTED_PACKAGE_ID = "expected_package_id"

        const val KEY_PROGRESS_PHASE = "progress_phase"
        const val KEY_PROGRESS_DOWNLOADED = "progress_downloaded"
        const val KEY_PROGRESS_TOTAL = "progress_total"
        const val KEY_PROGRESS_VERSION_CODE = "progress_version_code"

        const val PHASE_DOWNLOADING = "downloading"
        const val PHASE_VERIFYING = "verifying"

        const val KEY_OUT_APK_PATH = "out_apk_path"
        const val KEY_OUT_SHA256 = "out_sha256"
        const val KEY_OUT_VERSION_CODE = "out_version_code"

        const val KEY_ERROR_KIND = "error_kind"
        const val KEY_ERROR_MESSAGE = "error_message"

        @Volatile
        internal var httpClientFactory: () -> UpdateHttpClient = { OkHttpUpdateHttpClient() }

        @Volatile
        internal var verifierFactory: (Context, String) -> ApkIntegrityVerifier = { ctx, pkg ->
            ApkIntegrityVerifier(ctx, pkg)
        }

        @Volatile
        internal var preferencesStoreFactory: (Context) -> UpdatePreferencesStore = { ctx ->
            UpdatePreferencesStore(ctx)
        }

        fun versionTag(versionCode: Int): String = "$VERSION_TAG_PREFIX$versionCode"

        fun extractVersionCode(info: WorkInfo): Int? {
            val outVersion = info.outputData.getInt(KEY_OUT_VERSION_CODE, -1)
            if (outVersion > 0) return outVersion
            val progressVersion = info.progress.getInt(KEY_PROGRESS_VERSION_CODE, -1)
            if (progressVersion > 0) return progressVersion
            for (tag in info.tags) {
                if (tag.startsWith(VERSION_TAG_PREFIX)) {
                    val parsed = tag.removePrefix(VERSION_TAG_PREFIX).toIntOrNull()
                    if (parsed != null && parsed > 0) return parsed
                }
            }
            return null
        }

        /**
         * Persists the validated [manifest] atomically to a confined reference file inside
         * `cacheDir/updates/` and returns a compact WorkManager [Data] payload (< 250 bytes)
         * containing only the reference filename, target versionCode, installed versionCode, and
         * expected package ID. Never embeds `releaseNotes` in WorkManager `Data`.
         */
        fun buildInputData(
            cacheDir: File,
            manifest: UpdateManifest,
            installedVersionCode: Int,
            expectedPackageId: String,
        ): Data {
            val refFile = persistManifestReference(cacheDir, manifest)
            return workDataOf(
                KEY_TARGET_VERSION_CODE to manifest.versionCode,
                KEY_MANIFEST_REF_NAME to refFile.name,
                KEY_INSTALLED_VERSION_CODE to installedVersionCode,
                KEY_EXPECTED_PACKAGE_ID to expectedPackageId,
            )
        }

        internal fun persistManifestReference(cacheDir: File, manifest: UpdateManifest): File {
            val target = UpdateUrlValidator.manifestRefFile(cacheDir, manifest.versionCode)
            val tmp = File(target.parentFile, "${target.name}.tmp")
            val jsonBytes = UpdateManifestParser.toJson(manifest).toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { out ->
                out.write(jsonBytes)
                out.flush()
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { out ->
                    out.write(jsonBytes)
                    out.flush()
                }
                runCatching { tmp.delete() }
            }
            return target
        }
    }
}

