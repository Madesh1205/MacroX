package com.example.direct.adb

import android.annotation.SuppressLint
import android.net.ssl.SSLSockets
import android.os.Build
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.crypto.AEADBadTagException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

sealed class AdbPairResult {
    data object Paired : AdbPairResult()
    data class Failed(val reason: String, val isBadCode: Boolean = false) : AdbPairResult()
}

sealed class AdbLaunchResult {
    data class Launched(
        val boundPort: Int? = null,
        val diagnostic: String? = null
    ) : AdbLaunchResult()
    data class Failed(
        val reason: String,
        val authRejected: Boolean = false,
        val isConnectError: Boolean = false
    ) : AdbLaunchResult()
}

/**
 * Pure-Kotlin TLS 1.3 Wireless Debugging pairing (`_adb-tls-pairing._tcp.`) and
 * ADB over TLS (`_adb-tls-connect._tcp.` `STLS` + `shell,v2`) launcher.
 */
class AdbTlsClient(
    private val keyExportFn: (SSLSocket, String, Int) -> ByteArray? = { sock, label, len ->
        exportTlsKeyingMaterial(sock, label, len)
    }
) {

    fun pair(
        host: String,
        port: Int,
        pairingCode: String,
        identity: AdbKeyStore.AdbIdentity,
        timeoutMs: Int = 10_000
    ): AdbPairResult {
        val cleanCode = pairingCode.trim()
        if (!cleanCode.matches(Regex("^\\d{6}$"))) {
            return AdbPairResult.Failed("Enter a valid 6-digit Wireless Debugging pairing code.")
        }
        if (port !in 1..65535) {
            return AdbPairResult.Failed("Invalid Wireless Debugging pairing port ($port).")
        }

        val sslContext = buildPairingSslContext(identity)
        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            rawSocket = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, port), timeoutMs)
                soTimeout = timeoutMs
            }
            sslSocket = (sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket).apply {
                enabledProtocols = arrayOf("TLSv1.3")
                soTimeout = timeoutMs
                startHandshake()
            }

            val (exportedKey, exportErr) = tryExportTlsKeyingMaterial(
                socket = sslSocket,
                label = Spake2Protocol.EXPORTED_KEY_LABEL,
                length = Spake2Protocol.EXPORTED_KEY_SIZE,
                customFn = keyExportFn
            )
            if (exportedKey == null || exportedKey.isEmpty()) {
                val detail = exportErr?.let { " ($it)" }.orEmpty()
                return AdbPairResult.Failed(
                    "Device TLS stack did not export pairing keying material for $host:$port$detail."
                )
            }

            val codeBytes = cleanCode.toByteArray(Charsets.UTF_8)
            val password = ByteArray(codeBytes.size + exportedKey.size)
            System.arraycopy(codeBytes, 0, password, 0, codeBytes.size)
            System.arraycopy(exportedKey, 0, password, codeBytes.size, exportedKey.size)

            val spake = Spake2Protocol.Spake2Session(Spake2Protocol.Role.CLIENT, password)
            val mySpakeMsg = spake.generateMessage()

            val out = sslSocket.outputStream
            val input = BufferedInputStream(sslSocket.inputStream)

            // 1. Exchange SPAKE2 messages
            out.write(Spake2Protocol.encodePairingPacket(Spake2Protocol.PACKET_TYPE_SPAKE2_MSG, mySpakeMsg))
            out.flush()

            val serverSpakePacket = readPairingPacket(input, maxPayload = 1024)
            if (serverSpakePacket.type != Spake2Protocol.PACKET_TYPE_SPAKE2_MSG || serverSpakePacket.payload.size != 32) {
                return AdbPairResult.Failed("Unexpected SPAKE2 response from $host:$port.")
            }

            val sharedSecret = spake.processPeerMessage(serverSpakePacket.payload)
            val cipher = Spake2Protocol.Aes128GcmCipher(sharedSecret)

            // 2. Exchange encrypted PeerInfo (client ADB RSA key -> server device GUID)
            val clientPeerInfo = Spake2Protocol.buildPeerInfo(
                Spake2Protocol.PEER_INFO_TYPE_ADB_RSA_PUB_KEY,
                identity.adbPublicKeyLine
            )
            val encryptedClientPeer = cipher.encrypt(clientPeerInfo)
            out.write(Spake2Protocol.encodePairingPacket(Spake2Protocol.PACKET_TYPE_PEER_INFO, encryptedClientPeer))
            out.flush()

            val serverPeerPacket = readPairingPacket(input, maxPayload = 16_384)
            if (serverPeerPacket.type != Spake2Protocol.PACKET_TYPE_PEER_INFO) {
                return AdbPairResult.Failed("Device aborted pairing before confirming identity ($host:$port).")
            }

            val decryptedServerPeer = try {
                cipher.decrypt(serverPeerPacket.payload)
            } catch (_: AEADBadTagException) {
                return AdbPairResult.Failed(
                    reason = "Pairing code rejected by $host:$port. Double-check the active 6-digit code in Wireless Debugging.",
                    isBadCode = true
                )
            }

            if (decryptedServerPeer.size != Spake2Protocol.PEER_INFO_TOTAL_SIZE) {
                return AdbPairResult.Failed("Malformed PeerInfo confirmation from $host:$port.")
            }

            AdbPairResult.Paired
        } catch (e: AEADBadTagException) {
            AdbPairResult.Failed(
                reason = "Pairing code rejected by $host:$port (${e.message ?: "GCM tag mismatch"}).",
                isBadCode = true
            )
        } catch (_: EOFException) {
            AdbPairResult.Failed(
                reason = "Pairing closed by $host:$port. Keep the 6-digit pairing popup open while submitting the code.",
                isBadCode = true
            )
        } catch (e: java.net.ConnectException) {
            AdbPairResult.Failed(
                reason = "Could not connect to $host:$port (${e.message ?: "connection refused"}). Check the pairing popup port or enter IP:Port manually."
            )
        } catch (_: java.net.SocketTimeoutException) {
            AdbPairResult.Failed(
                reason = "Timed out reaching $host:$port. Ensure Wi-Fi is active and the 'Pair with pairing code' dialog is open."
            )
        } catch (e: Throwable) {
            AdbPairResult.Failed("Wireless pairing failed ($host:$port): ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket?.close() }
        }
    }

    fun launchDirectHelper(
        host: String,
        port: Int,
        identity: AdbKeyStore.AdbIdentity,
        appPackage: String,
        helperClass: String,
        processTag: String,
        ipcPort: Int,
        sessionToken: String,
        timeoutMs: Int = 10_000,
        fallbackApkPath: String? = null
    ): AdbLaunchResult {
        if (port !in 1..65535) {
            return AdbLaunchResult.Failed("Invalid Wireless ADB connect port ($port).")
        }

        val rawSocket = Socket()
        var sslSocket: SSLSocket? = null
        var authHandshakeInProgress = false
        return try {
            rawSocket.tcpNoDelay = true
            rawSocket.connect(InetSocketAddress(host, port), timeoutMs)
            rawSocket.soTimeout = timeoutMs

            // Use the raw unbuffered socket stream prior to STLS so no TLS handshake bytes
            // coalesced right after the 24-byte CMD_STLS packet can ever be read ahead into
            // a discarded BufferedInputStream buffer before SSLSocket wraps rawSocket.
            var inStream: InputStream = rawSocket.inputStream
            var outStream: OutputStream = rawSocket.outputStream

            // 1. Send initial ADB CNXN banner
            writeAdbPacket(
                outStream,
                AdbPacket(
                    command = CMD_CNXN,
                    arg0 = A_VERSION,
                    arg1 = MAX_PAYLOAD,
                    data = "host::features=shell_v2,cmd,stat_v2\u0000".toByteArray(Charsets.UTF_8)
                )
            )

            // 2. Expect STLS (Android 11+ Wireless ADB TLS) or AUTH / CNXN
            var firstReply = readAdbPacket(inStream)
            if (firstReply.command == CMD_STLS) {
                writeAdbPacket(
                    outStream,
                    AdbPacket(
                        command = CMD_STLS,
                        arg0 = firstReply.arg0,
                        arg1 = 0,
                        data = ByteArray(0)
                    )
                )
                authHandshakeInProgress = true
                val tlsCtx = buildPairingSslContext(identity)
                val wrapped = (tlsCtx.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket).apply {
                    enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
                    soTimeout = timeoutMs
                    startHandshake()
                }
                sslSocket = wrapped
                inStream = BufferedInputStream(wrapped.inputStream)
                outStream = wrapped.outputStream
                firstReply = readAdbPacket(inStream)
            } else {
                // Plaintext fallback (no STLS upgrade): safe to buffer remaining ADB traffic.
                inStream = BufferedInputStream(rawSocket.inputStream)
            }

            // Handle optional RSA AUTH fallback if adbd didn't skip AUTH via mTLS client cert
            var sentPubKey = false
            var packet = firstReply
            while (packet.command == CMD_AUTH) {
                authHandshakeInProgress = true
                when (packet.arg0) {
                    AUTH_TOKEN -> {
                        if (!sentPubKey) {
                            val sig = identity.signAdbAuthToken(packet.data)
                            writeAdbPacket(outStream, AdbPacket(CMD_AUTH, AUTH_SIGNATURE, 0, sig))
                            sentPubKey = true
                        } else {
                            val pub = "${identity.adbPublicKeyLine}\u0000".toByteArray(Charsets.UTF_8)
                            writeAdbPacket(outStream, AdbPacket(CMD_AUTH, AUTH_RSAPUBLICKEY, 0, pub))
                        }
                        packet = readAdbPacket(inStream)
                    }
                    else -> break
                }
            }

            if (packet.command != CMD_CNXN) {
                return AdbLaunchResult.Failed(
                    reason = "Device did not accept Wireless ADB connection (expected CNXN). Ensure device is paired first.",
                    authRejected = true
                )
            }
            authHandshakeInProgress = false

            // 3. Execute POSIX shell launcher via shell,v2,raw (with legacy shell: fallback)
            val shellScript = buildHelperLaunchScript(
                appPackage = appPackage,
                helperClass = helperClass,
                processTag = processTag,
                ipcPort = ipcPort,
                fallbackApkPath = fallbackApkPath
            )
            val v2Outcome = runShellV2Command(inStream, outStream, shellScript, sessionToken, host, port)
            if (v2Outcome.tryLegacyFallback) {
                runLegacyShellCommand(inStream, outStream, shellScript, sessionToken, host, port)
            } else {
                v2Outcome.result
            }
        } catch (e: java.net.ConnectException) {
            AdbLaunchResult.Failed(
                reason = "Could not connect to Wireless Debugging at $host:$port (${e.message ?: "connection refused"}). Wireless Debugging may have rotated its port.",
                isConnectError = true
            )
        } catch (_: java.net.SocketTimeoutException) {
            AdbLaunchResult.Failed(
                reason = "Timed out communicating with Wireless Debugging at $host:$port. Ensure Wi-Fi and Wireless Debugging stay enabled.",
                isConnectError = true
            )
        } catch (_: EOFException) {
            AdbLaunchResult.Failed(
                reason = "Wireless ADB connection closed by device ($host:$port). Re-pair with a fresh 6-digit code if authorization expired.",
                authRejected = true
            )
        } catch (e: SSLException) {
            if (isTlsCertificateAuthAlert(e) || (authHandshakeInProgress && isTransportClosureDuringAuth(e))) {
                AdbLaunchResult.Failed(
                    reason = "Wireless Debugging rejected MacroX's client certificate ($host:$port). Tap 'Pairing Notification & Settings' to pair once with a fresh 6-digit code.",
                    authRejected = true
                )
            } else {
                AdbLaunchResult.Failed(
                    reason = "Wireless ADB TLS error ($host:$port): ${sanitizeSslMessage(e)}"
                )
            }
        } catch (e: java.net.SocketException) {
            if (authHandshakeInProgress) {
                AdbLaunchResult.Failed(
                    reason = "Wireless Debugging closed the TLS connection during authentication ($host:$port). Tap 'Pairing Notification & Settings' to pair once with a fresh 6-digit code.",
                    authRejected = true
                )
            } else {
                AdbLaunchResult.Failed("Wireless ADB shell launch failed ($host:$port): ${e.message ?: e.javaClass.simpleName}")
            }
        } catch (e: Throwable) {
            AdbLaunchResult.Failed("Wireless ADB shell launch failed ($host:$port): ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket.close() }
        }
    }

    private data class ShellAttempt(
        val result: AdbLaunchResult,
        val tryLegacyFallback: Boolean = false
    )

    private fun runShellV2Command(
        inStream: InputStream,
        outStream: OutputStream,
        shellScript: String,
        sessionToken: String,
        host: String,
        port: Int
    ): ShellAttempt {
        val localId = 1
        // Use `raw` so adbd allocates Unix pipes instead of a PTY (prevents PTY echo of the
        // 256-bit stdin token and prevents PTY SIGHUP teardown when the ADB shell closes).
        writeAdbPacket(
            outStream,
            AdbPacket(
                command = CMD_OPEN,
                arg0 = localId,
                arg1 = 0,
                data = "shell,v2,TERM=dumb,raw:$shellScript\u0000".toByteArray(Charsets.UTF_8)
            )
        )

        var remoteId = 0
        while (true) {
            val pkt = readAdbPacket(inStream)
            when (pkt.command) {
                CMD_OKAY -> {
                    if (pkt.arg1 == localId) {
                        remoteId = pkt.arg0
                        break
                    }
                }
                CMD_CLSE -> {
                    return ShellAttempt(
                        result = AdbLaunchResult.Failed("shell,v2 rejected by adbd."),
                        tryLegacyFallback = true
                    )
                }
            }
        }

        // Send 256-bit token over shell,v2 STDIN (id = 0)
        val stdinBytes = "$sessionToken\n".toByteArray(Charsets.UTF_8)
        writeAdbPacket(
            outStream,
            AdbPacket(
                command = CMD_WRTE,
                arg0 = localId,
                arg1 = remoteId,
                data = encodeShellV2Frame(SHELL_V2_ID_STDIN, stdinBytes)
            )
        )

        val outputText = StringBuilder()
        val frameBuffer = ByteArrayOutputStream()
        while (true) {
            val pkt = readAdbPacket(inStream)
            when (pkt.command) {
                CMD_WRTE -> {
                    if (pkt.arg1 == localId) {
                        frameBuffer.write(pkt.data)
                        val parsed = drainShellV2Frames(frameBuffer)
                        outputText.append(parsed.textOutput)
                        val outStr = outputText.toString()
                        if (outStr.contains(LAUNCH_MISSING_APK_MARKER)) {
                            sendBestEffortPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                            sendBestEffortPacket(outStream, AdbPacket(CMD_CLSE, localId, remoteId, ByteArray(0)))
                            return ShellAttempt(AdbLaunchResult.Failed("Could not locate installed MacroX APK via pm path ($host:$port)."))
                        }
                        if (hasCompleteFailureLine(outStr)) {
                            sendBestEffortPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                            sendBestEffortPacket(outStream, AdbPacket(CMD_CLSE, localId, remoteId, ByteArray(0)))
                            val detail = parseLaunchFailure(outStr, sessionToken) ?: "unknown error"
                            return ShellAttempt(
                                AdbLaunchResult.Failed("Direct Helper failed to start via Wireless ADB ($host:$port): $detail")
                            )
                        }
                        if (outStr.contains(LAUNCH_OK_MARKER)) {
                            sendBestEffortPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                            sendBestEffortPacket(outStream, AdbPacket(CMD_CLSE, localId, remoteId, ByteArray(0)))
                            return ShellAttempt(
                                AdbLaunchResult.Launched(
                                    boundPort = parseBoundPort(outStr),
                                    diagnostic = parseLaunchDiagnostic(outStr, sessionToken)
                                )
                            )
                        }
                        if (parsed.exitCode != null) {
                            sendBestEffortPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                            sendBestEffortPacket(outStream, AdbPacket(CMD_CLSE, localId, remoteId, ByteArray(0)))
                            val failureDetail = parseLaunchFailure(outStr, sessionToken)
                            return if (parsed.exitCode == 0 && failureDetail == null) {
                                ShellAttempt(
                                    AdbLaunchResult.Launched(
                                        boundPort = parseBoundPort(outStr),
                                        diagnostic = parseLaunchDiagnostic(outStr, sessionToken)
                                    )
                                )
                            } else {
                                val detail = failureDetail ?: redactSecret(outStr, sessionToken).trim().take(180)
                                ShellAttempt(
                                    AdbLaunchResult.Failed(
                                        "Direct Helper launch exited (${parsed.exitCode}) on $host:$port: ${detail.ifEmpty { "no output" }}"
                                    )
                                )
                            }
                        }
                        writeAdbPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                    }
                }
                CMD_CLSE -> {
                    val outStr = outputText.toString()
                    val failureDetail = parseLaunchFailure(outStr, sessionToken)
                    return when {
                        failureDetail != null -> ShellAttempt(
                            AdbLaunchResult.Failed("Direct Helper failed to start via Wireless ADB ($host:$port): $failureDetail")
                        )
                        outStr.contains(LAUNCH_OK_MARKER) -> ShellAttempt(
                            AdbLaunchResult.Launched(
                                boundPort = parseBoundPort(outStr),
                                diagnostic = parseLaunchDiagnostic(outStr, sessionToken)
                            )
                        )
                        else -> {
                            val detail = redactSecret(outStr, sessionToken).trim().take(160)
                            ShellAttempt(
                                AdbLaunchResult.Failed(
                                    if (detail.isNotEmpty()) {
                                        "Wireless ADB shell closed before helper launched ($host:$port): $detail"
                                    } else {
                                        "Wireless ADB shell closed before helper launched ($host:$port)."
                                    }
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    private fun runLegacyShellCommand(
        inStream: InputStream,
        outStream: OutputStream,
        shellScript: String,
        sessionToken: String,
        host: String,
        port: Int
    ): AdbLaunchResult {
        val localId = 2
        writeAdbPacket(
            outStream,
            AdbPacket(
                command = CMD_OPEN,
                arg0 = localId,
                arg1 = 0,
                data = "shell:$shellScript\u0000".toByteArray(Charsets.UTF_8)
            )
        )

        var remoteId = 0
        while (true) {
            val pkt = readAdbPacket(inStream)
            when (pkt.command) {
                CMD_OKAY -> if (pkt.arg1 == localId) {
                    remoteId = pkt.arg0
                    break
                }
                CMD_CLSE -> return AdbLaunchResult.Failed("Device refused ADB shell stream ($host:$port).")
            }
        }

        writeAdbPacket(
            outStream,
            AdbPacket(
                command = CMD_WRTE,
                arg0 = localId,
                arg1 = remoteId,
                data = "$sessionToken\n".toByteArray(Charsets.UTF_8)
            )
        )

        val outputText = StringBuilder()
        while (true) {
            val pkt = readAdbPacket(inStream)
            when (pkt.command) {
                CMD_WRTE -> if (pkt.arg1 == localId) {
                    outputText.append(String(pkt.data, Charsets.UTF_8))
                    val outStr = outputText.toString()
                    if (outStr.contains(LAUNCH_MISSING_APK_MARKER)) {
                        sendBestEffortPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                        sendBestEffortPacket(outStream, AdbPacket(CMD_CLSE, localId, remoteId, ByteArray(0)))
                        return AdbLaunchResult.Failed("Could not locate installed MacroX APK via pm path ($host:$port).")
                    }
                    if (hasCompleteFailureLine(outStr)) {
                        sendBestEffortPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                        sendBestEffortPacket(outStream, AdbPacket(CMD_CLSE, localId, remoteId, ByteArray(0)))
                        val detail = parseLaunchFailure(outStr, sessionToken) ?: "unknown error"
                        return AdbLaunchResult.Failed("Direct Helper failed to start via Wireless ADB ($host:$port): $detail")
                    }
                    if (outStr.contains(LAUNCH_OK_MARKER)) {
                        sendBestEffortPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                        sendBestEffortPacket(outStream, AdbPacket(CMD_CLSE, localId, remoteId, ByteArray(0)))
                        return AdbLaunchResult.Launched(
                            boundPort = parseBoundPort(outStr),
                            diagnostic = parseLaunchDiagnostic(outStr, sessionToken)
                        )
                    }
                    writeAdbPacket(outStream, AdbPacket(CMD_OKAY, localId, pkt.arg0, ByteArray(0)))
                }
                CMD_CLSE -> {
                    val outStr = outputText.toString()
                    val failureDetail = parseLaunchFailure(outStr, sessionToken)
                    return when {
                        failureDetail != null -> AdbLaunchResult.Failed(
                            "Direct Helper failed to start via Wireless ADB ($host:$port): $failureDetail"
                        )
                        outStr.contains(LAUNCH_OK_MARKER) -> AdbLaunchResult.Launched(
                            boundPort = parseBoundPort(outStr),
                            diagnostic = parseLaunchDiagnostic(outStr, sessionToken)
                        )
                        else -> AdbLaunchResult.Failed(
                            "ADB shell closed ($host:$port): ${redactSecret(outStr, sessionToken).trim().ifEmpty { "no helper output" }.take(160)}"
                        )
                    }
                }
            }
        }
    }

    internal data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val data: ByteArray
    )

    internal data class PairingPacket(
        val version: Byte,
        val type: Byte,
        val payload: ByteArray
    )

    private data class ParsedShellV2Frames(
        val textOutput: String,
        val exitCode: Int?
    )

    companion object {
        const val CMD_SYNC = 0x434e5953
        const val CMD_CNXN = 0x4e584e43
        const val CMD_AUTH = 0x48545541
        const val CMD_OPEN = 0x4e45504f
        const val CMD_OKAY = 0x59414b4f
        const val CMD_CLSE = 0x45534c43
        const val CMD_WRTE = 0x45545257
        const val CMD_STLS = 0x534c5453

        const val A_VERSION = 0x01000001
        const val MAX_PAYLOAD = 1024 * 1024

        const val AUTH_TOKEN = 1
        const val AUTH_SIGNATURE = 2
        const val AUTH_RSAPUBLICKEY = 3

        private const val SHELL_V2_ID_STDIN: Byte = 0
        private const val SHELL_V2_ID_STDOUT: Byte = 1
        private const val SHELL_V2_ID_STDERR: Byte = 2
        private const val SHELL_V2_ID_EXIT: Byte = 3

        const val LAUNCH_OK_MARKER = "MACROX_HELPER_LAUNCHED"
        const val LAUNCH_MISSING_APK_MARKER = "MACROX_APK_MISSING"
        const val LAUNCH_FAILED_PREFIX = "MACROX_HELPER_FAILED:"
        const val LAUNCH_DIAG_PREFIX = "MACROX_HELPER_DIAG:"
        const val HELPER_BOUND_PREFIX = "MACROX_HELPER_BOUND:"

        internal fun parseBoundPort(output: String): Int? {
            val idx = output.indexOf(HELPER_BOUND_PREFIX)
            if (idx < 0) return null
            val tail = output.substring(idx + HELPER_BOUND_PREFIX.length)
            val digits = tail.takeWhile { it.isDigit() }
            return digits.toIntOrNull()?.takeIf { it in 1024..65535 }
        }

        internal fun hasCompleteFailureLine(output: String): Boolean {
            val idx = output.indexOf(LAUNCH_FAILED_PREFIX)
            if (idx < 0) return false
            return output.indexOf('\n', startIndex = idx) >= 0
        }

        internal fun parseLaunchFailure(output: String, secretToRedact: String? = null): String? {
            val idx = output.indexOf(LAUNCH_FAILED_PREFIX)
            if (idx < 0) return null
            val rawLine = output.substring(idx + LAUNCH_FAILED_PREFIX.length)
                .lineSequence()
                .firstOrNull()
                .orEmpty()
                .trim()
            val clean = redactSecret(rawLine, secretToRedact).take(240)
            return clean.ifEmpty { "helper exited before binding loopback IPC" }
        }

        internal fun parseLaunchDiagnostic(output: String, secretToRedact: String? = null): String? {
            val idx = output.indexOf(LAUNCH_DIAG_PREFIX)
            if (idx < 0) return null
            val rawLine = output.substring(idx + LAUNCH_DIAG_PREFIX.length)
                .lineSequence()
                .firstOrNull()
                .orEmpty()
                .trim()
            val clean = redactSecret(rawLine, secretToRedact).take(220)
            return clean.ifEmpty { null }
        }

        private fun redactSecret(text: String, secret: String?): String {
            if (secret.isNullOrBlank()) return text
            return text.replace(secret, "[REDACTED]")
        }

        private val TLS_CERT_AUTH_ALERT_MARKERS = listOf(
            "CERTIFICATE_REQUIRED",
            "BAD_CERTIFICATE",
            "UNKNOWN_CA",
            "UNSUPPORTED_CERTIFICATE",
            "CERTIFICATE_EXPIRED",
            "CERTIFICATE_REVOKED",
            "CERTIFICATE_UNKNOWN",
            "ACCESS_DENIED",
            "HANDSHAKE_FAILURE",
            "certificate_required",
            "bad_certificate"
        )

        internal fun isTlsCertificateAuthAlert(error: Throwable): Boolean {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is SSLHandshakeException) return true
                val msg = cur.message.orEmpty()
                if (TLS_CERT_AUTH_ALERT_MARKERS.any { msg.contains(it, ignoreCase = true) }) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        private val TLS_AUTH_TRANSPORT_CLOSURE_MARKERS = listOf(
            "broken pipe",
            "connection reset",
            "socket closed",
            "eof",
            "closed by peer",
            "software caused connection abort"
        )

        internal fun isTransportClosureDuringAuth(error: Throwable): Boolean {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is java.net.SocketException || cur is EOFException) return true
                val msg = cur.message.orEmpty()
                if (TLS_AUTH_TRANSPORT_CLOSURE_MARKERS.any { msg.contains(it, ignoreCase = true) }) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        private fun sendBestEffortPacket(outStream: OutputStream, packet: AdbPacket) {
            runCatching { writeAdbPacket(outStream, packet) }
        }

        internal fun sanitizeSslMessage(error: Throwable): String {
            val raw = error.message?.trim().orEmpty()
            if (raw.isEmpty()) return error.javaClass.simpleName
            // Strip low-level BoringSSL pointer addresses & file paths for user-facing messages
            val cleaned = raw
                .replace(Regex("ssl=0x[0-9a-fA-F]+:?\\s*"), "")
                .replace(Regex("\\(external/boringssl/[^)]*\\)"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            return cleaned.take(180).ifEmpty { error.javaClass.simpleName }
        }

        internal fun buildHelperLaunchScript(
            appPackage: String,
            helperClass: String,
            processTag: String,
            ipcPort: Int,
            channel: String = "WIRELESS_ADB",
            fallbackApkPath: String? = null
        ): String {
            // CRITICAL: Never embed the literal `processTag` in the `sh -c "..."` text alongside
            // `pkill -f`, otherwise `pkill -f '[m]acrox_direct_helper'` matches `--nice-name=macrox_direct_helper`
            // inside `sh -c`'s own /proc/<pid>/cmdline and kills the launcher shell before it runs.
            val sanitizedTag = processTag.replace("'", "").replace("\"", "")
            val splitIdx = (sanitizedTag.length / 2).coerceAtLeast(1).coerceAtMost(sanitizedTag.length)
            val tagPartA = sanitizedTag.substring(0, splitIdx)
            val tagPartB = sanitizedTag.substring(splitIdx)
            val tagFirstChar = sanitizedTag.firstOrNull() ?: 'm'
            val tagSetup = if (sanitizedTag.length >= 2) {
                "P_A='$tagPartA'; P_B='$tagPartB'; P_TAG=\"\${P_A}\${P_B}\"; " +
                    "P_PK=\"[$tagFirstChar]\${P_A#?}\${P_B}\"; " +
                    "pkill -f \"\$P_PK\" >/dev/null 2>&1 || true; "
            } else {
                "P_TAG='$sanitizedTag'; "
            }
            val safeFallbackApk = fallbackApkPath?.takeIf { it.isNotBlank() && !it.contains('\'') && !it.contains('"') }
            val fallbackClause = if (safeFallbackApk != null) {
                "[ -n \"\$APK\" ] || APK=\"$safeFallbackApk\"; "
            } else {
                ""
            }
            // Note: Avoid `exec 3<` (Android mksh sets FD_CLOEXEC on FDs >= 3) and instead use
            // plain mode-0600 `<"$TF"` redirection with cleanup right before the launcher exits.
            return "APK=\$(pm path $appPackage </dev/null 2>/dev/null | grep base.apk | head -n 1 | cut -d: -f2 | tr -d '\\r'); " +
                "[ -n \"\$APK\" ] || APK=\$(pm path $appPackage </dev/null 2>/dev/null | head -n 1 | cut -d: -f2 | tr -d '\\r'); " +
                fallbackClause +
                "[ -n \"\$APK\" ] || { echo $LAUNCH_MISSING_APK_MARKER; exit 4; }; " +
                "IFS= read -r MACROX_TOK; " +
                "MACROX_TOK=\$(printf '%s' \"\$MACROX_TOK\" | tr -d '\\r'); " +
                tagSetup +
                "umask 077; " +
                "TDIR=/data/local/tmp; [ -d \"\$TDIR\" ] && [ -w \"\$TDIR\" ] || TDIR=\"\${TMPDIR:-/tmp}\"; " +
                "TF=\"\$TDIR/.mx_tok_\$\$\"; LF=\"\$TDIR/.mx_log_\$\$\"; " +
                "printf '%s\\n' \"\$MACROX_TOK\" > \"\$TF\" || { echo ${LAUNCH_FAILED_PREFIX}tmp_write_failed; exit 5; }; " +
                "trap '' HUP; " +
                "DET=''; command -v setsid >/dev/null 2>&1 && DET='setsid '; " +
                "command -v nohup >/dev/null 2>&1 && DET=\"\${DET}nohup \"; " +
                "( trap '' HUP; export CLASSPATH=\"\$APK\"; exec \$DET app_process /system/bin " +
                "--nice-name=\"\$P_TAG\" $helperClass " +
                "--daemon --bind 127.0.0.1 --port $ipcPort --stdin-auth --channel $channel ) " +
                "<\"\$TF\" >\"\$LF\" 2>&1 & " +
                "HPID=\$!; " +
                "SL='0.1'; MAX=50; sleep 0.1 2>/dev/null || { SL='1'; MAX=5; }; " +
                "i=0; " +
                "while [ \"\$i\" -lt \"\$MAX\" ]; do " +
                "if grep -q '$HELPER_BOUND_PREFIX' \"\$LF\" 2>/dev/null; then " +
                "BOUND=\$(grep '$HELPER_BOUND_PREFIX' \"\$LF\" 2>/dev/null | head -n 1 | tr -d '\\r'); " +
                "rm -f \"\$TF\" \"\$LF\"; echo \"\$BOUND\"; echo $LAUNCH_OK_MARKER; exit 0; " +
                "fi; " +
                "if grep -q 'MACROX_HELPER_ERROR:' \"\$LF\" 2>/dev/null; then " +
                "ERR=\$(head -n 4 \"\$LF\" 2>/dev/null | tr '\\r\\n' '  '); " +
                "rm -f \"\$TF\" \"\$LF\"; echo \"${LAUNCH_FAILED_PREFIX}\$ERR\"; exit 6; " +
                "fi; " +
                "if ! kill -0 \"\$HPID\" 2>/dev/null; then " +
                "wait \"\$HPID\" 2>/dev/null; RC=\$?; " +
                "sleep \"\$SL\" 2>/dev/null || true; " +
                "if grep -q '$HELPER_BOUND_PREFIX' \"\$LF\" 2>/dev/null; then " +
                "BOUND=\$(grep '$HELPER_BOUND_PREFIX' \"\$LF\" 2>/dev/null | head -n 1 | tr -d '\\r'); " +
                "rm -f \"\$TF\" \"\$LF\"; echo \"\$BOUND\"; echo $LAUNCH_OK_MARKER; exit 0; " +
                "fi; " +
                "if [ \"\$RC\" -ne 0 ] || [ -s \"\$LF\" ]; then " +
                "ERR=\$(head -n 6 \"\$LF\" 2>/dev/null | tr '\\r\\n' '  '); " +
                "rm -f \"\$TF\" \"\$LF\"; echo \"${LAUNCH_FAILED_PREFIX}exit=\$RC \${ERR:-no_stderr}\"; exit 6; " +
                "fi; " +
                "sleep 0.2 2>/dev/null || true; " +
                "if grep -q '$HELPER_BOUND_PREFIX' \"\$LF\" 2>/dev/null; then " +
                "BOUND=\$(grep '$HELPER_BOUND_PREFIX' \"\$LF\" 2>/dev/null | head -n 1 | tr -d '\\r'); " +
                "rm -f \"\$TF\" \"\$LF\"; echo \"\$BOUND\"; echo $LAUNCH_OK_MARKER; exit 0; " +
                "fi; " +
                "if [ -s \"\$LF\" ]; then " +
                "ERR=\$(head -n 6 \"\$LF\" 2>/dev/null | tr '\\r\\n' '  '); " +
                "rm -f \"\$TF\" \"\$LF\"; echo \"${LAUNCH_FAILED_PREFIX}exit=0 \$ERR\"; exit 6; " +
                "fi; " +
                "break; " +
                "fi; " +
                "sleep \"\$SL\" 2>/dev/null || true; " +
                "i=\$((i + 1)); " +
                "done; " +
                "if grep -q '$HELPER_BOUND_PREFIX' \"\$LF\" 2>/dev/null; then " +
                "BOUND=\$(grep '$HELPER_BOUND_PREFIX' \"\$LF\" 2>/dev/null | head -n 1 | tr -d '\\r'); " +
                "rm -f \"\$TF\" \"\$LF\"; echo \"\$BOUND\"; echo $LAUNCH_OK_MARKER; exit 0; " +
                "fi; " +
                "DIAG=\$(head -n 6 \"\$LF\" 2>/dev/null | tr '\\r\\n' '  '); " +
                "ALIVE=0; kill -0 \"\$HPID\" 2>/dev/null && ALIVE=1; " +
                "rm -f \"\$TF\" \"\$LF\"; " +
                "[ -n \"\$DIAG\" ] && echo \"${LAUNCH_DIAG_PREFIX}\$DIAG\" || echo \"${LAUNCH_DIAG_PREFIX}no_bound_marker(alive=\$ALIVE,det=\${DET:-none})\"; " +
                "echo $LAUNCH_OK_MARKER"
        }

        internal fun encodeShellV2Frame(id: Byte, payload: ByteArray): ByteArray {
            val buf = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            buf.put(id)
            buf.putInt(payload.size)
            buf.put(payload)
            return buf.array()
        }

        private fun drainShellV2Frames(buffer: ByteArrayOutputStream): ParsedShellV2Frames {
            val raw = buffer.toByteArray()
            var offset = 0
            val text = StringBuilder()
            var exitCode: Int? = null
            while (raw.size - offset >= 5) {
                val id = raw[offset]
                val len = ByteBuffer.wrap(raw, offset + 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (len < 0 || raw.size - offset - 5 < len) break
                val payloadStart = offset + 5
                when (id) {
                    SHELL_V2_ID_STDOUT, SHELL_V2_ID_STDERR -> {
                        text.append(String(raw, payloadStart, len, Charsets.UTF_8))
                    }
                    SHELL_V2_ID_EXIT -> {
                        if (len >= 1) {
                            exitCode = raw[payloadStart].toInt() and 0xFF
                        }
                    }
                }
                offset += 5 + len
            }
            if (offset > 0) {
                buffer.reset()
                if (offset < raw.size) {
                    buffer.write(raw, offset, raw.size - offset)
                }
            }
            return ParsedShellV2Frames(text.toString(), exitCode)
        }

        internal fun writeAdbPacket(out: OutputStream, packet: AdbPacket) {
            var sum = 0
            for (b in packet.data) {
                sum += b.toInt() and 0xFF
            }
            val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            hdr.putInt(packet.command)
            hdr.putInt(packet.arg0)
            hdr.putInt(packet.arg1)
            hdr.putInt(packet.data.size)
            hdr.putInt(sum)
            hdr.putInt(packet.command xor -1)
            out.write(hdr.array())
            if (packet.data.isNotEmpty()) {
                out.write(packet.data)
            }
            out.flush()
        }

        internal fun readAdbPacket(input: InputStream): AdbPacket {
            val hdrBytes = readFully(input, 24)
            val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = hdr.int
            val arg0 = hdr.int
            val arg1 = hdr.int
            val len = hdr.int
            hdr.int // checksum
            val magic = hdr.int
            if (magic != (cmd xor -1)) {
                throw IllegalStateException("Corrupt ADB packet magic.")
            }
            if (len < 0 || len > MAX_PAYLOAD * 2) {
                throw IllegalStateException("Invalid ADB packet payload length: $len")
            }
            val data = if (len > 0) readFully(input, len) else ByteArray(0)
            return AdbPacket(cmd, arg0, arg1, data)
        }

        internal fun readPairingPacket(input: InputStream, maxPayload: Int): PairingPacket {
            val hdrBytes = readFully(input, 6)
            val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.BIG_ENDIAN)
            val version = hdr.get()
            val type = hdr.get()
            val len = hdr.int
            if (version != Spake2Protocol.PACKET_VERSION) {
                throw IllegalStateException("Unsupported ADB pairing version: $version")
            }
            if (len < 0 || len > maxPayload) {
                throw IllegalStateException("Invalid ADB pairing packet payload length: $len")
            }
            val payload = if (len > 0) readFully(input, len) else ByteArray(0)
            return PairingPacket(version, type, payload)
        }

        private fun readFully(input: InputStream, count: Int): ByteArray {
            val out = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(out, read, count - read)
                if (n < 0) throw EOFException("Unexpected EOF while reading $count bytes.")
                read += n
            }
            return out
        }

        private fun tryExportTlsKeyingMaterial(
            socket: SSLSocket,
            label: String,
            length: Int,
            customFn: (SSLSocket, String, Int) -> ByteArray?
        ): Pair<ByteArray?, String?> {
            var lastError: String? = null
            try {
                val res = customFn(socket, label, length)
                if (res != null && res.isNotEmpty()) return res to null
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            }
            // Also try direct platform Conscrypt if custom/SSLSockets failed on an OEM build
            for (className in listOf("com.android.org.conscrypt.Conscrypt", "org.conscrypt.Conscrypt")) {
                try {
                    val clazz = Class.forName(className)
                    val method = clazz.getMethod(
                        "exportKeyingMaterial",
                        SSLSocket::class.java,
                        String::class.java,
                        ByteArray::class.java,
                        Int::class.javaPrimitiveType
                    )
                    val exported = method.invoke(null, socket, label, null, length) as? ByteArray
                    if (exported != null && exported.isNotEmpty()) return exported to null
                } catch (t: Throwable) {
                    val cause = t.cause ?: t
                    lastError = cause.message ?: cause.javaClass.simpleName
                }
            }
            return null to lastError
        }

        fun exportTlsKeyingMaterial(socket: SSLSocket, label: String, length: Int): ByteArray? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val apiResult = runCatching {
                    SSLSockets.exportKeyingMaterial(socket, label, null, length)
                }.getOrNull()
                if (apiResult != null && apiResult.isNotEmpty()) return apiResult
            }
            // Fallback via platform Conscrypt (Android 11 API 30, or if SSLSockets wrapper fails)
            for (className in listOf("com.android.org.conscrypt.Conscrypt", "org.conscrypt.Conscrypt")) {
                val exported = runCatching {
                    val clazz = Class.forName(className)
                    val method = clazz.getMethod(
                        "exportKeyingMaterial",
                        SSLSocket::class.java,
                        String::class.java,
                        ByteArray::class.java,
                        Int::class.javaPrimitiveType
                    )
                    method.invoke(null, socket, label, null, length) as? ByteArray
                }.getOrNull()
                if (exported != null && exported.isNotEmpty()) return exported
            }
            return null
        }

        private fun buildPairingSslContext(identity: AdbKeyStore.AdbIdentity): SSLContext {
            @SuppressLint("CustomX509TrustManager")
            val pairingTrustManager = object : X509TrustManager {
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    // Server authentication is bound cryptographically via SPAKE2 + 6-digit PIN
                    // (for pairing) or mTLS client certificate acceptance by local adbd.
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            return SSLContext.getInstance("TLSv1.3").apply {
                init(identity.buildKeyManagers(), arrayOf<TrustManager>(pairingTrustManager), SecureRandom())
            }
        }
    }
}
