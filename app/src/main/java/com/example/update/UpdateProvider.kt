package com.example.update

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException

/**
 * Abstraction for HTTP operations used by update checking and APK downloading.
 * Enforces HTTPS + GitHub host allowlist on every request and redirect hop.
 */
interface UpdateHttpClient {
    data class TextResponse(
        val statusCode: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap(),
    )

    data class StreamResponse(
        val statusCode: Int,
        val contentLength: Long,
        val bodyStream: InputStream,
        val closeAction: () -> Unit,
        val cancelAction: () -> Unit = closeAction,
    ) : AutoCloseable {
        override fun close() = closeAction()
    }

    suspend fun getText(
        url: String,
        maxBytes: Int,
        acceptHeader: String = "application/json",
    ): TextResponse

    suspend fun openStream(
        url: String,
    ): StreamResponse
}

/**
 * Production OkHttp implementation enforcing:
 * - HTTPS-only requests to allowlisted GitHub domains
 * - Manual redirect resolution (relative or absolute) & allowlist validation on every 30x hop
 * - Immediate OkHttp Call cancellation when the owning coroutine or WorkManager job is cancelled
 * - Strict connect/read/call timeouts
 * - Bounded text response reads to prevent OOM
 * - Zero personal/device data headers (only standard Accept & User-Agent)
 */
class OkHttpUpdateHttpClient(
    private val client: OkHttpClient = defaultClient(),
) : UpdateHttpClient {

    companion object {
        private const val USER_AGENT = "MacroX-Updater"

        fun defaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }

    override suspend fun getText(
        url: String,
        maxBytes: Int,
        acceptHeader: String,
    ): UpdateHttpClient.TextResponse = withContext(Dispatchers.IO) {
        val (call, response) = executeWithValidatedRedirects(url, acceptHeader)
        coroutineScope {
            val finishedReading = AtomicBoolean(false)
            val cancelWatcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finishedReading.get()) {
                        call.cancel()
                        runCatching { response.close() }
                    }
                }
            }
            try {
                response.use { res ->
                    val headers = mutableMapOf<String, String>()
                    for (name in res.headers.names()) {
                        headers[name.lowercase()] = res.headers[name].orEmpty()
                    }
                    val bodyStream = res.body?.byteStream()
                    val bodyText = if (bodyStream != null) {
                        readBoundedUtf8(bodyStream, maxBytes)
                    } else {
                        ""
                    }
                    UpdateHttpClient.TextResponse(
                        statusCode = res.code,
                        body = bodyText,
                        headers = headers,
                    )
                }
            } finally {
                finishedReading.set(true)
                cancelWatcher.cancel()
            }
        }
    }

    override suspend fun openStream(url: String): UpdateHttpClient.StreamResponse =
        withContext(Dispatchers.IO) {
            val (call, response) = executeWithValidatedRedirects(url, "application/octet-stream")
            val body = response.body
            if (!response.isSuccessful || body == null) {
                val code = response.code
                runCatching { response.close() }
                call.cancel()
                throw IOException("Unexpected HTTP status $code while downloading update APK.")
            }
            UpdateHttpClient.StreamResponse(
                statusCode = response.code,
                contentLength = body.contentLength(),
                bodyStream = body.byteStream(),
                closeAction = {
                    runCatching { response.close() }
                    call.cancel()
                },
                cancelAction = {
                    call.cancel()
                    runCatching { response.close() }
                },
            )
        }

    internal suspend fun executeWithValidatedRedirects(
        initialUrl: String,
        acceptHeader: String,
    ): Pair<Call, Response> {
        var currentUrl = initialUrl
        for (hop in 0..UpdateUrlValidator.MAX_REDIRECTS) {
            currentCoroutineContext().ensureActive()
            if (!UpdateUrlValidator.isAllowedGitHubHttpsUrl(currentUrl)) {
                throw SecurityException("Blocked non-allowlisted update URL: $currentUrl")
            }
            val request = Request.Builder()
                .url(currentUrl)
                .header("Accept", acceptHeader)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val (call, response) = executeCallCancellable(request)
            if (response.code in listOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")?.trim()
                val requestUrl = response.request.url.toString()
                runCatching { response.close() }
                if (location.isNullOrEmpty()) {
                    throw IOException("Redirect response missing Location header.")
                }
                val resolvedUrl = UpdateUrlValidator.resolveAndValidateRedirectUrl(requestUrl, location)
                    ?: throw SecurityException("Blocked non-allowlisted update redirect URL: $location")
                currentUrl = resolvedUrl
                continue
            }
            return call to response
        }
        throw IOException("Too many redirects while contacting update server.")
    }

    private suspend fun executeCallCancellable(request: Request): Pair<Call, Response> =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!cont.isActive) {
                        runCatching { response.close() }
                        call.cancel()
                        return
                    }
                    cont.resumeWith(Result.success(call to response))
                }
            })
        }

    private suspend fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = stream.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("Remote update response exceeded safety limit ($maxBytes bytes).")
            }
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

/**
 * Pluggable update source interface so GitHub direct updates can cleanly coexist with
 * a future Google Play In-App Updates implementation.
 */
interface UpdateProvider {
    val channel: UpdateDistributionChannel

    suspend fun checkForUpdate(
        installedVersionCode: Int,
        installedVersionName: String,
    ): UpdateCheckResult
}

/**
 * Queries official GitHub Releases API (`Madesh1205/MacroX`) for the latest stable release
 * containing both a valid APK and `macrox-update-manifest.json`.
 */
class GitHubReleaseUpdateProvider(
    private val repository: String,
    private val expectedPackageId: String,
    private val httpClient: UpdateHttpClient,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : UpdateProvider {

    override val channel: UpdateDistributionChannel = UpdateDistributionChannel.GITHUB_DIRECT

    override suspend fun checkForUpdate(
        installedVersionCode: Int,
        installedVersionName: String,
    ): UpdateCheckResult {
        val releasesUrl = "https://api.github.com/repos/$repository/releases?per_page=15"
        val releasesResponse = try {
            httpClient.getText(
                url = releasesUrl,
                maxBytes = UpdateUrlValidator.MAX_RELEASES_JSON_BYTES,
                acceptHeader = "application/vnd.github+json",
            )
        } catch (e: UnknownHostException) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.OFFLINE,
                message = "No internet connection. Connect to check for updates.",
            )
        } catch (e: SocketTimeoutException) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.NETWORK,
                message = "Update check timed out. Try again shortly.",
            )
        } catch (e: IOException) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.NETWORK,
                message = "Could not reach GitHub Releases. Try again later.",
            )
        } catch (e: Exception) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.NETWORK,
                message = "Update check failed: ${e.message ?: "unexpected error"}",
            )
        }

        if (releasesResponse.statusCode == 403 || releasesResponse.statusCode == 429) {
            val resetEpochMs = parseRateLimitResetMs(releasesResponse.headers, clockMs())
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.RATE_LIMITED,
                message = "GitHub API rate limit reached. Please try again later.",
                retryAfterEpochMs = resetEpochMs,
            )
        }

        if (releasesResponse.statusCode !in 200..299) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.NETWORK,
                message = "GitHub Releases returned HTTP ${releasesResponse.statusCode}.",
            )
        }

        val candidate = try {
            UpdateManifestParser.selectLatestStableRelease(releasesResponse.body)
        } catch (e: Exception) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.INVALID_MANIFEST,
                message = "Could not read GitHub release list.",
            )
        } ?: return UpdateCheckResult.UpToDate()

        val manifestResponse = try {
            httpClient.getText(
                url = candidate.manifestAsset.downloadUrl,
                maxBytes = UpdateUrlValidator.MAX_MANIFEST_JSON_BYTES,
                acceptHeader = "application/json",
            )
        } catch (e: UnknownHostException) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.OFFLINE,
                message = "No internet connection while fetching release manifest.",
            )
        } catch (e: Exception) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.NETWORK,
                message = "Could not download update manifest.",
            )
        }

        if (manifestResponse.statusCode !in 200..299) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.NETWORK,
                message = "Update manifest download returned HTTP ${manifestResponse.statusCode}.",
            )
        }

        val verifiedManifest = try {
            val parsed = UpdateManifestParser.parseManifestJson(
                manifestJson = manifestResponse.body,
                expectedPackageId = expectedPackageId,
            )
            UpdateManifestParser.crossVerifyWithRelease(parsed, candidate)
        } catch (e: Exception) {
            return UpdateCheckResult.Error(
                kind = UpdateErrorKind.INVALID_MANIFEST,
                message = "Latest release manifest failed validation: ${e.message ?: "invalid format"}",
            )
        }

        return if (verifiedManifest.versionCode > installedVersionCode) {
            UpdateCheckResult.UpdateAvailable(verifiedManifest)
        } else {
            // Same version OR older release -> never offer a downgrade
            UpdateCheckResult.UpToDate(
                latestRemoteVersionName = verifiedManifest.versionName,
                latestRemoteVersionCode = verifiedManifest.versionCode,
            )
        }
    }

    private fun parseRateLimitResetMs(headers: Map<String, String>, nowMs: Long): Long {
        val retryAfterSec = headers["retry-after"]?.trim()?.toLongOrNull()
        if (retryAfterSec != null && retryAfterSec > 0L) {
            return nowMs + retryAfterSec * 1000L
        }
        val resetEpochSec = headers["x-ratelimit-reset"]?.trim()?.toLongOrNull()
        if (resetEpochSec != null && resetEpochSec * 1000L > nowMs) {
            return resetEpochSec * 1000L
        }
        return nowMs + 15 * 60 * 1000L // Sensible 15-minute backoff fallback
    }
}

/**
 * Extensible provider for a future Google Play Store edition.
 * When MacroX is distributed via Google Play (`UPDATE_DISTRIBUTION_CHANNEL = GOOGLE_PLAY`),
 * self-installing APKs via `REQUEST_INSTALL_PACKAGES` is disabled and updates must be
 * delegated to Google Play In-App Updates (`com.google.android.play:app-update-ktx`).
 */
class PlayStoreUpdateProvider : UpdateProvider {
    override val channel: UpdateDistributionChannel = UpdateDistributionChannel.GOOGLE_PLAY

    override suspend fun checkForUpdate(
        installedVersionCode: Int,
        installedVersionName: String,
    ): UpdateCheckResult {
        return UpdateCheckResult.Error(
            kind = UpdateErrorKind.CHANNEL_UNSUPPORTED,
            message = "Updates for Google Play builds are managed through Google Play Store.",
        )
    }
}
