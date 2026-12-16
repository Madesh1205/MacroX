package com.example.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

data class InspectedApkSignature(
    val packageName: String,
    val versionCode: Long,
    val signerSha256Set: Set<String>,
)

/**
 * Abstraction over Android's PackageManager signature/metadata inspection so integrity checks
 * are verifiable in JVM/Robolectric unit tests as well as on real Android 10-16 devices.
 */
interface PackageSignatureInspector {
    fun inspectInstalledApp(context: Context): InspectedApkSignature?
    fun inspectArchiveApk(context: Context, apkFile: File): InspectedApkSignature?
}

class AndroidPackageSignatureInspector : PackageSignatureInspector {

    override fun inspectInstalledApp(context: Context): InspectedApkSignature? {
        val pm = context.packageManager
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        } catch (_: Exception) {
            return null
        }
        return extractSignature(info)
    }

    override fun inspectArchiveApk(context: Context, apkFile: File): InspectedApkSignature? {
        val pm = context.packageManager
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            }
        } catch (_: Exception) {
            return null
        } ?: return null
        return extractSignature(info)
    }

    private fun extractSignature(info: PackageInfo): InspectedApkSignature? {
        val signingInfo = info.signingInfo ?: return null
        val signatures = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return null
        if (signatures.isEmpty()) return null

        val hashes = signatures.map { sig ->
            val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
            digest.joinToString("") { "%02x".format(it) }
        }.toSet()

        return InspectedApkSignature(
            packageName = info.packageName.orEmpty(),
            versionCode = info.longVersionCode,
            signerSha256Set = hashes,
        )
    }
}

sealed interface ApkVerificationResult {
    data class Valid(val apkFile: File, val sha256: String) : ApkVerificationResult
    data class Rejected(val kind: UpdateErrorKind, val reason: String) : ApkVerificationResult
}

/**
 * Verifies every downloaded APK BEFORE any installation intent is allowed:
 * 1. Path confinement inside app-private `cacheDir/updates/`
 * 2. Exact byte size match against manifest (`apkSizeBytes`) and hard ceiling
 * 3. Streaming SHA-256 checksum constant-time equality against manifest `sha256`
 * 4. APK package ID matches expected MacroX `applicationId`
 * 5. APK versionCode matches manifest `versionCode` AND is strictly greater than installed versionCode
 * 6. APK signing certificate SHA-256 matches the currently installed MacroX signing certificate
 *
 * Any rejected APK is immediately deleted so an unverified binary can never remain on disk.
 */
class ApkIntegrityVerifier(
    private val context: Context,
    private val expectedPackageId: String,
    private val signatureInspector: PackageSignatureInspector = AndroidPackageSignatureInspector(),
) {

    fun verify(
        apkFile: File,
        manifest: UpdateManifest,
        installedVersionCode: Int,
        deleteOnFailure: Boolean = true,
    ): ApkVerificationResult {
        fun reject(kind: UpdateErrorKind, reason: String): ApkVerificationResult.Rejected {
            if (deleteOnFailure) {
                runCatching { if (apkFile.exists()) apkFile.delete() }
            }
            return ApkVerificationResult.Rejected(kind, reason)
        }

        if (!apkFile.exists() || !apkFile.isFile) {
            return reject(UpdateErrorKind.INTEGRITY_MISMATCH, "Downloaded APK file is missing.")
        }

        if (!UpdateUrlValidator.isConfinedToUpdatesDir(context.cacheDir, apkFile)) {
            return reject(UpdateErrorKind.INTEGRITY_MISMATCH, "APK path is outside MacroX private updates directory.")
        }

        val actualSize = apkFile.length()
        if (actualSize <= 0L || actualSize > UpdateUrlValidator.MAX_APK_SIZE_BYTES) {
            return reject(UpdateErrorKind.INTEGRITY_MISMATCH, "Downloaded APK size is invalid ($actualSize bytes).")
        }
        if (actualSize != manifest.apkSizeBytes) {
            return reject(
                UpdateErrorKind.INTEGRITY_MISMATCH,
                "Downloaded file size ($actualSize B) does not match manifest (${manifest.apkSizeBytes} B)."
            )
        }

        val expectedSha = manifest.sha256.trim().lowercase(Locale.US)
        if (!UpdateUrlValidator.isValidSha256(expectedSha)) {
            return reject(UpdateErrorKind.INVALID_MANIFEST, "Manifest SHA-256 checksum is invalid.")
        }

        val computedSha = try {
            computeSha256Hex(apkFile)
        } catch (_: Exception) {
            return reject(UpdateErrorKind.INTEGRITY_MISMATCH, "Failed to hash downloaded APK.")
        }

        val digestsMatch = MessageDigest.isEqual(
            computedSha.toByteArray(Charsets.US_ASCII),
            expectedSha.toByteArray(Charsets.US_ASCII),
        )
        if (!digestsMatch) {
            return reject(
                UpdateErrorKind.INTEGRITY_MISMATCH,
                "SHA-256 checksum mismatch. The download may be corrupted or modified."
            )
        }

        val installedSig = signatureInspector.inspectInstalledApp(context)
            ?: return reject(
                UpdateErrorKind.SIGNATURE_MISMATCH,
                "Could not read signing certificate of the installed MacroX app."
            )
        val archiveSig = signatureInspector.inspectArchiveApk(context, apkFile)
            ?: return reject(
                UpdateErrorKind.INTEGRITY_MISMATCH,
                "Downloaded file is not a valid Android APK package."
            )

        if (archiveSig.packageName != expectedPackageId) {
            return reject(
                UpdateErrorKind.SIGNATURE_MISMATCH,
                "Downloaded APK package ID '${archiveSig.packageName}' does not match MacroX."
            )
        }

        if (archiveSig.versionCode != manifest.versionCode.toLong()) {
            return reject(
                UpdateErrorKind.INTEGRITY_MISMATCH,
                "Downloaded APK versionCode (${archiveSig.versionCode}) does not match manifest (${manifest.versionCode})."
            )
        }

        if (archiveSig.versionCode <= installedVersionCode.toLong()) {
            return reject(
                UpdateErrorKind.INTEGRITY_MISMATCH,
                "Downloaded APK is not newer than the installed version ($installedVersionCode)."
            )
        }

        if (installedSig.signerSha256Set.isEmpty() ||
            archiveSig.signerSha256Set.isEmpty() ||
            installedSig.signerSha256Set != archiveSig.signerSha256Set
        ) {
            return reject(
                UpdateErrorKind.SIGNATURE_MISMATCH,
                "Downloaded APK signing certificate does not match the installed MacroX signature."
            )
        }

        return ApkVerificationResult.Valid(apkFile = apkFile, sha256 = computedSha)
    }

    companion object {
        fun computeSha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
