package com.example

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectCapabilities
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngineClient
import com.example.direct.DirectPointerPoint
import com.example.direct.activation.ShizukuActivationManager
import com.example.direct.activation.ShizukuBindGateway
import com.example.direct.activation.ShizukuStatusSnapshot
import com.example.direct.activation.UsbAdbActivationHelper
import com.example.direct.activation.WirelessAdbActivationManager
import com.example.direct.activation.WirelessAdbDiscoveryManager
import com.example.direct.adb.AdbKeyStore
import com.example.direct.adb.AdbLaunchResult
import com.example.direct.adb.AdbPairResult
import com.example.direct.adb.AdbTlsClient
import com.example.direct.adb.Spake2Protocol
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectMotionEventSink
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.protocol.DirectIpcProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * Pure-JVM verification suite for Android 11+ Wireless Debugging pairing/launch crypto
 * (`AdbKeyStore`, `Spake2Protocol`, `AdbTlsClient`, `WirelessAdbDiscoveryManager`) and
 * `ShizukuActivationManager` timeout cleanup + non-daemon retry recovery.
 *
 * NOTE ON TEST BOUNDARIES:
 * - Crypto, X.509 DER, AOSP RSA public key struct, TLS 1.3 handshake, SPAKE2 + AES-128-GCM,
 *   ADB CNXN/STLS/AUTH/shell,v2 packet framing, and loopback `DirectHelperServer` IPC run live
 *   against real JVM sockets and JCA crypto.
 * - Real `adbd` on Android 11+ phones and real `moe.shizuku.privileged.api` Binder IPC still
 *   require physical-device verification.
 */
class WirelessPairingAndShizukuTest {

    // -------------------------------------------------------------------------
    // 1. AdbKeyStore: RSA-2048 identity, X.509 DER cert, AOSP 524-byte pubkey
    // -------------------------------------------------------------------------

    @Test
    fun adbKeyStore_persistsRsaIdentityX509AndAospStruct() {
        val tempDir = Files.createTempDirectory("macrox_adb_key_test").toFile()
        try {
            val store1 = AdbKeyStore(tempDir, keyLabel = "macrox@test")
            assertFalse(store1.hasPairedSuccessfully())

            val id1 = store1.getOrCreateIdentity()
            assertEquals("RSA", id1.keyPair.public.algorithm)
            id1.certificate.verify(id1.keyPair.public)

            val parts = id1.adbPublicKeyLine.split(' ')
            assertEquals(2, parts.size)
            assertEquals("macrox@test", parts[1])

            val rawStruct = Base64.getDecoder().decode(parts[0])
            assertEquals(524, rawStruct.size)
            val buf = ByteBuffer.wrap(rawStruct).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(64, buf.getInt(0)) // RSANUMWORDS for 2048-bit RSA
            val pubExponent = (id1.keyPair.public as RSAPublicKey).publicExponent.toInt()
            assertEquals(pubExponent, buf.getInt(520))

            store1.markPairedSuccessfully()
            assertTrue(store1.hasPairedSuccessfully())

            val store2 = AdbKeyStore(tempDir, keyLabel = "macrox@test")
            assertTrue(store2.hasPairedSuccessfully())
            val id2 = store2.getOrCreateIdentity()
            assertEquals(
                (id1.keyPair.public as RSAPublicKey).modulus,
                (id2.keyPair.public as RSAPublicKey).modulus
            )
            assertEquals(id1.adbPublicKeyLine, id2.adbPublicKeyLine)

            store2.clearPairedState()
            assertFalse(store2.hasPairedSuccessfully())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. Spake2Protocol: Edwards25519 key agreement & AES-128-GCM tag checks
    // -------------------------------------------------------------------------

    @Test
    fun spake2Protocol_matchingPinMatchesAndWrongPinFailsGcm() {
        val exportedSecret = ByteArray(64) { (it * 7 + 3).toByte() }
        val clientSecretInput = "482913".toByteArray(Charsets.UTF_8) + exportedSecret
        val serverSameInput = "482913".toByteArray(Charsets.UTF_8) + exportedSecret
        val serverWrongInput = "999999".toByteArray(Charsets.UTF_8) + exportedSecret

        val alice = Spake2Protocol.Spake2Session(Spake2Protocol.Role.CLIENT, clientSecretInput)
        val bob = Spake2Protocol.Spake2Session(Spake2Protocol.Role.SERVER, serverSameInput)

        val msgA = alice.generateMessage()
        val msgB = bob.generateMessage()
        assertEquals(32, msgA.size)
        assertEquals(32, msgB.size)

        val keyA = alice.processPeerMessage(msgB)
        val keyB = bob.processPeerMessage(msgA)
        assertArrayEquals(keyA, keyB)

        val cipherA = Spake2Protocol.Aes128GcmCipher(keyA)
        val cipherB = Spake2Protocol.Aes128GcmCipher(keyB)
        val peerInfo = Spake2Protocol.buildPeerInfo(
            Spake2Protocol.PEER_INFO_TYPE_ADB_RSA_PUB_KEY,
            "AAAA_PUB_KEY macrox@test"
        )
        assertEquals(Spake2Protocol.PEER_INFO_TOTAL_SIZE, peerInfo.size)
        assertEquals(
            Spake2Protocol.PEER_INFO_TYPE_ADB_RSA_PUB_KEY,
            Spake2Protocol.parsePeerInfoType(peerInfo)
        )

        val encrypted = cipherA.encrypt(peerInfo)
        val decrypted = cipherB.decrypt(encrypted)
        assertArrayEquals(peerInfo, decrypted)

        // Mismatched PIN MUST derive a different secret and fail AES-128-GCM authentication
        val wrongBob = Spake2Protocol.Spake2Session(Spake2Protocol.Role.SERVER, serverWrongInput)
        val alice2 = Spake2Protocol.Spake2Session(Spake2Protocol.Role.CLIENT, clientSecretInput)
        val wrongMsg = wrongBob.generateMessage()
        val okMsg = alice2.generateMessage()
        val wrongCipher = Spake2Protocol.Aes128GcmCipher(wrongBob.processPeerMessage(okMsg))
        val okCipher = Spake2Protocol.Aes128GcmCipher(alice2.processPeerMessage(wrongMsg))

        val ct = okCipher.encrypt(peerInfo)
        var tagRejected = false
        try {
            wrongCipher.decrypt(ct)
        } catch (_: AEADBadTagException) {
            tagRejected = true
        }
        assertTrue("Expected AEADBadTagException for mismatched 6-digit pairing PIN", tagRejected)
    }

    @Test
    fun aospPairingConstants_includeExpectedCStringNulTerminators() {
        val labelBytes = Spake2Protocol.EXPORTED_KEY_LABEL.toByteArray(Charsets.US_ASCII)
        val clientNameBytes = Spake2Protocol.CLIENT_NAME.toByteArray(Charsets.UTF_8)
        val serverNameBytes = Spake2Protocol.SERVER_NAME.toByteArray(Charsets.UTF_8)

        assertEquals(10, labelBytes.size)
        assertEquals(0.toByte(), labelBytes.last())
        assertEquals(16, clientNameBytes.size)
        assertEquals(0.toByte(), clientNameBytes.last())
        assertEquals(16, serverNameBytes.size)
        assertEquals(0.toByte(), serverNameBytes.last())

        // Must match BoringSSL crypto/curve25519/spake25519.c kM & kN (NOT RFC 9382)
        val actualMHex = Spake2Protocol.M_POINT.encode().joinToString("") { "%02x".format(it) }
        val actualNHex = Spake2Protocol.N_POINT.encode().joinToString("") { "%02x".format(it) }
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", actualMHex)
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", actualNHex)
    }

    // -------------------------------------------------------------------------
    // 3. AdbTlsClient.pair: Real TLS 1.3 loopback pairing server (valid + wrong PIN)
    // -------------------------------------------------------------------------

    @Test
    fun adbTlsClient_pairOverLoopbackTls13_succeedsForValidCodeAndRejectsWrongCode() {
        val tempDir = Files.createTempDirectory("macrox_pair_tls_test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val clientStore = AdbKeyStore(File(tempDir, "client"), "macrox@client")
            val serverStore = AdbKeyStore(File(tempDir, "server"), "adbd@server")
            val clientIdentity = clientStore.getOrCreateIdentity()
            val serverIdentity = serverStore.getOrCreateIdentity()

            val sharedTlsKeyMaterial = ByteArray(64) { (0xA5 xor it).toByte() }
            val adbTlsClient = AdbTlsClient { _, _, _ -> sharedTlsKeyMaterial }

            val serverCtx = buildServerSslContext(serverIdentity)
            val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                soTimeout = 5_000
            }

            // Round 1: Valid PIN -> Paired
            val expectedPin = "654321"
            val f1 = executor.submit<ByteArray?> {
                acceptAndRunPairingServer(serverSocket, serverCtx, expectedPin, sharedTlsKeyMaterial)
            }
            val pairOk = adbTlsClient.pair(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                pairingCode = expectedPin,
                identity = clientIdentity,
                timeoutMs = 5_000
            )
            val receivedPeerInfo = f1.get(5, TimeUnit.SECONDS)
            assertTrue("Expected Paired, got $pairOk", pairOk is AdbPairResult.Paired)
            assertNotNull(receivedPeerInfo)
            val receivedText = String(receivedPeerInfo!!, 1, clientIdentity.adbPublicKeyLine.length, Charsets.UTF_8)
            assertEquals(clientIdentity.adbPublicKeyLine, receivedText)

            // Round 2: Wrong PIN -> Failed(isBadCode = true)
            val f2 = executor.submit<ByteArray?> {
                acceptAndRunPairingServer(serverSocket, serverCtx, expectedPin, sharedTlsKeyMaterial)
            }
            val pairBad = adbTlsClient.pair(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                pairingCode = "111222",
                identity = clientIdentity,
                timeoutMs = 5_000
            )
            f2.get(5, TimeUnit.SECONDS)
            serverSocket.close()

            assertTrue("Expected AdbPairResult.Failed, got $pairBad", pairBad is AdbPairResult.Failed)
            assertTrue((pairBad as AdbPairResult.Failed).isBadCode)

            // Local validation check before opening socket
            val invalidCodeRes = adbTlsClient.pair("127.0.0.1", 5555, "123", clientIdentity)
            assertTrue(invalidCodeRes is AdbPairResult.Failed)
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adbTlsClient_pairRequestsNulTerminatedAdbLabelAndLaunchScriptUsesSafePkill() {
        val observedLabels = CopyOnWriteArrayList<String>()
        val client = AdbTlsClient { _, label, _ ->
            observedLabels.add(label)
            ByteArray(64) { 0x42 }
        }
        val tempDir = Files.createTempDirectory("macrox_label_test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val clientIdentity = AdbKeyStore(File(tempDir, "c"), "macrox@c").getOrCreateIdentity()
            val serverIdentity = AdbKeyStore(File(tempDir, "s"), "adbd@s").getOrCreateIdentity()
            val ctx = buildServerSslContext(serverIdentity)
            val srv = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                soTimeout = 5_000
            }
            val fut = executor.submit<ByteArray?> {
                acceptAndRunPairingServer(srv, ctx, "246810", ByteArray(64) { 0x42 })
            }
            val res = client.pair("127.0.0.1", srv.localPort, "246810", clientIdentity, 5_000)
            fut.get(5, TimeUnit.SECONDS)
            srv.close()

            assertTrue("Expected Paired, got $res", res is AdbPairResult.Paired)
            assertEquals(listOf("adb-label\u0000"), observedLabels)

            val script = AdbTlsClient.buildHelperLaunchScript(
                appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                processTag = "macrox_direct_helper",
                ipcPort = 47821,
                channel = "SHIZUKU",
                fallbackApkPath = "/data/app/base.apk"
            )
            // Must split processTag so pkill -f inside `sh -c` NEVER kills its own parent shell
            assertFalse(
                "Literal processTag must NOT appear in sh -c command alongside pkill -f",
                script.contains("macrox_direct_helper")
            )
            assertTrue(script.contains("P_A='macrox_dir'"))
            assertTrue(script.contains("P_B='ect_helper'"))
            assertTrue(script.contains("pkill -f \"\$P_PK\""))
            assertTrue(script.contains("--channel SHIZUKU"))
            assertTrue(script.contains("/data/app/base.apk"))

            // Execute inside real POSIX `sh -c` when running on Linux/Android host to prove no pkill self-kill
            val shBin = File("/bin/sh")
            if (shBin.canExecute()) {
                val outMarkerFile = File(tempDir, "helper_args.txt")
                val mockBin = File(tempDir, "bin").apply { mkdirs() }
                File(mockBin, "pm").apply {
                    writeText("#!/bin/sh\necho \"package:/data/app/base.apk\"\n")
                    setExecutable(true)
                }
                File(mockBin, "app_process").apply {
                    writeText(
                        "#!/bin/sh\n" +
                            "echo \"\$*\" > \"${outMarkerFile.absolutePath}\"\n" +
                            "cat >> \"${outMarkerFile.absolutePath}\"\n"
                    )
                    setExecutable(true)
                }
                val pb = ProcessBuilder(shBin.absolutePath, "-c", script).redirectErrorStream(true)
                pb.environment()["PATH"] = "${mockBin.absolutePath}:${System.getenv("PATH") ?: "/usr/bin:/bin"}"
                val proc = pb.start()
                proc.outputStream.use {
                    it.write("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\n".toByteArray())
                }
                val completed = proc.waitFor(5, TimeUnit.SECONDS)
                assertTrue("sh -c launch script timed out", completed)
                val stdout = proc.inputStream.bufferedReader().readText()
                assertEquals("sh -c must exit cleanly with 0, not SIGTERM", 0, proc.exitValue())
                assertTrue("Expected MACROX_HELPER_LAUNCHED on stdout, got: $stdout", stdout.contains(AdbTlsClient.LAUNCH_OK_MARKER))
                // Poll briefly for background subshell write completion
                val deadline = System.currentTimeMillis() + 2_000L
                while ((!outMarkerFile.exists() || outMarkerFile.readText().isBlank()) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25L)
                }
                val recorded = outMarkerFile.readText()
                assertTrue("Expected reconstructed --nice-name=macrox_direct_helper, got: $recorded", recorded.contains("--nice-name=macrox_direct_helper"))
                assertTrue("Expected stdin token passed to app_process, got: $recorded", recorded.contains("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"))
            }
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 4. AdbTlsClient.launchDirectHelper: Loopback mock adbd (STLS + shell,v2 STDIN token)
    // -------------------------------------------------------------------------

    @Test
    fun adbTlsClient_launchDirectHelper_passesTokenViaStdinNeverOnCommandLine() {
        val tempDir = Files.createTempDirectory("macrox_launch_adb_test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val clientStore = AdbKeyStore(File(tempDir, "client"), "macrox@client")
            val serverStore = AdbKeyStore(File(tempDir, "server"), "adbd@server")
            val clientIdentity = clientStore.getOrCreateIdentity()
            val serverIdentity = serverStore.getOrCreateIdentity()
            val sessionToken = DirectIpcProtocol.generateSessionToken()

            val mockAdbd = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                soTimeout = 5_000
            }

            val observedOpenCmd = CopyOnWriteArrayList<String>()
            val observedStdinToken = CopyOnWriteArrayList<String>()
            val sawValidAuthSig = CopyOnWriteArrayList<Boolean>()

            val serverFuture = executor.submit {
                mockAdbd.accept().use { raw ->
                    raw.soTimeout = 5_000
                    var inStream: java.io.InputStream = raw.inputStream
                    var outStream = raw.outputStream

                    val cnxn = AdbTlsClient.readAdbPacket(inStream)
                    assertEquals(AdbTlsClient.CMD_CNXN, cnxn.command)

                    // Ask client for STLS TLS 1.3 upgrade
                    AdbTlsClient.writeAdbPacket(
                        outStream,
                        AdbTlsClient.AdbPacket(AdbTlsClient.CMD_STLS, AdbTlsClient.A_VERSION, 0, ByteArray(0))
                    )
                    val stlsAck = AdbTlsClient.readAdbPacket(inStream)
                    assertEquals(AdbTlsClient.CMD_STLS, stlsAck.command)

                    val serverCtx = buildServerSslContext(serverIdentity)
                    val tlsSock = (serverCtx.socketFactory.createSocket(
                        raw,
                        raw.inetAddress.hostAddress,
                        raw.port,
                        true
                    ) as SSLSocket).apply {
                        useClientMode = false
                        wantClientAuth = true
                        enabledProtocols = arrayOf("TLSv1.3")
                        startHandshake()
                    }
                    inStream = BufferedInputStream(tlsSock.inputStream)
                    outStream = tlsSock.outputStream

                    // Also exercise AUTH RSA challenge -> client signs pre-hashed 20-byte token with DigestInfo + NONEwithRSA
                    val challenge = ByteArray(20) { (it + 11).toByte() }
                    AdbTlsClient.writeAdbPacket(
                        outStream,
                        AdbTlsClient.AdbPacket(AdbTlsClient.CMD_AUTH, AdbTlsClient.AUTH_TOKEN, 0, challenge)
                    )
                    val authSigPkt = AdbTlsClient.readAdbPacket(inStream)
                    assertEquals(AdbTlsClient.CMD_AUTH, authSigPkt.command)
                    assertEquals(AdbTlsClient.AUTH_SIGNATURE, authSigPkt.arg0)

                    val sha1DigestInfoPrefix = byteArrayOf(
                        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
                        0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
                    )
                    val verifier = Signature.getInstance("NONEwithRSA").apply {
                        initVerify(clientIdentity.keyPair.public)
                        update(sha1DigestInfoPrefix + challenge)
                    }
                    sawValidAuthSig.add(verifier.verify(authSigPkt.data))

                    AdbTlsClient.writeAdbPacket(
                        outStream,
                        AdbTlsClient.AdbPacket(
                            AdbTlsClient.CMD_CNXN,
                            AdbTlsClient.A_VERSION,
                            AdbTlsClient.MAX_PAYLOAD,
                            "device::ro.product.name=test\u0000".toByteArray(Charsets.UTF_8)
                        )
                    )

                    // Receive shell,v2 OPEN
                    val openPkt = AdbTlsClient.readAdbPacket(inStream)
                    assertEquals(AdbTlsClient.CMD_OPEN, openPkt.command)
                    val openDest = String(openPkt.data, Charsets.UTF_8).trimEnd('\u0000')
                    observedOpenCmd.add(openDest)
                    val clientLocalId = openPkt.arg0
                    val serverRemoteId = 77

                    AdbTlsClient.writeAdbPacket(
                        outStream,
                        AdbTlsClient.AdbPacket(AdbTlsClient.CMD_OKAY, serverRemoteId, clientLocalId, ByteArray(0))
                    )

                    // Read shell,v2 STDIN packet carrying the 256-bit token
                    val stdinPkt = AdbTlsClient.readAdbPacket(inStream)
                    assertEquals(AdbTlsClient.CMD_WRTE, stdinPkt.command)
                    assertEquals(0.toByte(), stdinPkt.data[0]) // SHELL_V2_ID_STDIN
                    val stdinLen = ByteBuffer.wrap(stdinPkt.data, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val tokenStr = String(stdinPkt.data, 5, stdinLen, Charsets.UTF_8).trim()
                    observedStdinToken.add(tokenStr)

                    // Send stdout launch confirmation + exit 0
                    val stdoutPayload = AdbTlsClient.encodeShellV2Frame(
                        1,
                        "${AdbTlsClient.LAUNCH_OK_MARKER}\n".toByteArray(Charsets.UTF_8)
                    )
                    AdbTlsClient.writeAdbPacket(
                        outStream,
                        AdbTlsClient.AdbPacket(AdbTlsClient.CMD_WRTE, serverRemoteId, clientLocalId, stdoutPayload)
                    )
                    val okAck = AdbTlsClient.readAdbPacket(inStream)
                    assertEquals(AdbTlsClient.CMD_OKAY, okAck.command)

                    val exitPayload = AdbTlsClient.encodeShellV2Frame(3, byteArrayOf(0))
                    try {
                        AdbTlsClient.writeAdbPacket(
                            outStream,
                            AdbTlsClient.AdbPacket(AdbTlsClient.CMD_WRTE, serverRemoteId, clientLocalId, exitPayload)
                        )
                    } catch (_: SocketException) {
                        // Client legitimately closes the socket immediately after receiving
                        // LAUNCH_OK_MARKER and sending CMD_OKAY/CMD_CLSE; tolerate peer close
                        // during post-launch exit-frame teardown without masking auth/protocol errors.
                    } catch (teardownErr: SSLException) {
                        val msg = teardownErr.message.orEmpty().lowercase()
                        val isPeerClose = teardownErr.cause is SocketException ||
                            msg.contains("closed") ||
                            msg.contains("broken pipe") ||
                            msg.contains("reset")
                        if (!isPeerClose) throw teardownErr
                    }
                }
            }

            val adbTlsClient = AdbTlsClient()
            val launchRes = adbTlsClient.launchDirectHelper(
                host = "127.0.0.1",
                port = mockAdbd.localPort,
                identity = clientIdentity,
                appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
                ipcPort = 47821,
                sessionToken = sessionToken,
                timeoutMs = 5_000
            )
            serverFuture.get(5, TimeUnit.SECONDS)
            mockAdbd.close()

            assertTrue("Expected AdbLaunchResult.Launched, got $launchRes", launchRes is AdbLaunchResult.Launched)
            assertEquals(listOf(true), sawValidAuthSig)
            assertEquals(1, observedOpenCmd.size)
            assertTrue("Expected raw shell,v2 mode to disable PTY echo/SIGHUP, got: ${observedOpenCmd[0]}", observedOpenCmd[0].startsWith("shell,v2,TERM=dumb,raw:"))
            assertTrue(observedOpenCmd[0].contains("--stdin-auth --channel WIRELESS_ADB"))
            assertFalse("Token MUST NOT appear on command line", observedOpenCmd[0].contains(sessionToken))
            assertEquals(listOf(sessionToken), observedStdinToken)
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adbTlsClient_launchScript_reportsBoundPortAndDetectsEarlyCrashWithoutLeakingToken() {
        val shBin = File("/bin/sh")
        if (!shBin.canExecute()) return

        val tempDir = Files.createTempDirectory("macrox_launch_diag_test").toFile()
        val isolatedTmp = File(tempDir, "tmp").apply { mkdirs() }
        val secretToken = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        try {
            val script = AdbTlsClient.buildHelperLaunchScript(
                appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                processTag = "macrox_direct_helper",
                ipcPort = 47821,
                channel = "WIRELESS_ADB",
                fallbackApkPath = "/data/app/fallback/base.apk"
            )

            // Case 1: Helper binds ephemeral port 51234 -> script emits MACROX_HELPER_BOUND:51234 + LAUNCH_OK_MARKER
            // and leaves zero temporary token/log files behind.
            val boundTokenFile = File(tempDir, "received_token.txt")
            val okBin = File(tempDir, "bin_ok").apply { mkdirs() }
            File(okBin, "pm").apply {
                writeText("#!/bin/sh\nexit 1\n") // Forces fallbackApkPath to be used
                setExecutable(true)
            }
            File(okBin, "app_process").apply {
                writeText(
                    "#!/bin/sh\n" +
                        "IFS= read -r tok\n" +
                        "printf '%s|%s\\n' \"\$CLASSPATH\" \"\$tok\" > \"${boundTokenFile.absolutePath}\"\n" +
                        "echo 'MACROX_HELPER_BOUND:51234'\n" +
                        "sleep 0.3\n"
                )
                setExecutable(true)
            }
            val pbOk = ProcessBuilder(shBin.absolutePath, "-c", script).redirectErrorStream(true)
            pbOk.environment()["PATH"] = "${okBin.absolutePath}:${System.getenv("PATH") ?: "/usr/bin:/bin"}"
            pbOk.environment()["TMPDIR"] = isolatedTmp.absolutePath
            val procOk = pbOk.start()
            procOk.outputStream.use { it.write("$secretToken\r\n".toByteArray(Charsets.UTF_8)) }
            assertTrue("Bound-port launch script timed out", procOk.waitFor(5, TimeUnit.SECONDS))
            val okStdout = procOk.inputStream.bufferedReader().readText()
            assertEquals("Expected exit 0 when helper binds, got stdout=$okStdout", 0, procOk.exitValue())
            assertTrue("Expected LAUNCH_OK_MARKER, got: $okStdout", okStdout.contains(AdbTlsClient.LAUNCH_OK_MARKER))
            assertEquals(51234, AdbTlsClient.parseBoundPort(okStdout))
            assertFalse("Token must NEVER appear in launch stdout", okStdout.contains(secretToken))
            assertEquals("/data/app/fallback/base.apk|$secretToken", boundTokenFile.readText().trim())
            val leftoverFiles = isolatedTmp.listFiles()?.map { it.name }.orEmpty()
            assertTrue("Expected zero leftover temp files in TMPDIR, found: $leftoverFiles", leftoverFiles.isEmpty())

            // Case 2: Helper crashes immediately with stderr -> script returns exit 6 with MACROX_HELPER_FAILED:<err>
            val failBin = File(tempDir, "bin_fail").apply { mkdirs() }
            File(failBin, "pm").apply {
                writeText("#!/bin/sh\necho 'package:/data/app/base.apk'\n")
                setExecutable(true)
            }
            File(failBin, "app_process").apply {
                writeText("#!/bin/sh\necho 'java.lang.ClassNotFoundException: DirectHelperMain' >&2\nexit 1\n")
                setExecutable(true)
            }
            val pbFail = ProcessBuilder(shBin.absolutePath, "-c", script).redirectErrorStream(true)
            pbFail.environment()["PATH"] = "${failBin.absolutePath}:${System.getenv("PATH") ?: "/usr/bin:/bin"}"
            pbFail.environment()["TMPDIR"] = isolatedTmp.absolutePath
            val procFail = pbFail.start()
            procFail.outputStream.use { it.write("$secretToken\n".toByteArray(Charsets.UTF_8)) }
            assertTrue("Crash-detection launch script timed out", procFail.waitFor(5, TimeUnit.SECONDS))
            val failStdout = procFail.inputStream.bufferedReader().readText()
            assertEquals("Expected exit 6 on immediate app_process crash, got stdout=$failStdout", 6, procFail.exitValue())
            val parsedErr = AdbTlsClient.parseLaunchFailure(failStdout, secretToken)
            assertNotNull("Expected MACROX_HELPER_FAILED error line, got: $failStdout", parsedErr)
            assertTrue("Expected real crash detail, got: $parsedErr", parsedErr!!.contains("ClassNotFoundException"))

            // Case 3: Helper exits non-zero with empty stderr (e.g. native crash/signal) -> still caught as exit=139!
            val silentCrashBin = File(tempDir, "bin_silent").apply { mkdirs() }
            File(silentCrashBin, "pm").apply {
                writeText("#!/bin/sh\necho 'package:/data/app/base.apk'\n")
                setExecutable(true)
            }
            File(silentCrashBin, "app_process").apply {
                writeText("#!/bin/sh\nexit 139\n")
                setExecutable(true)
            }
            val pbSilent = ProcessBuilder(shBin.absolutePath, "-c", script).redirectErrorStream(true)
            pbSilent.environment()["PATH"] = "${silentCrashBin.absolutePath}:${System.getenv("PATH") ?: "/usr/bin:/bin"}"
            pbSilent.environment()["TMPDIR"] = isolatedTmp.absolutePath
            val procSilent = pbSilent.start()
            procSilent.outputStream.use { it.write("$secretToken\n".toByteArray(Charsets.UTF_8)) }
            assertTrue("Silent-crash launch script timed out", procSilent.waitFor(5, TimeUnit.SECONDS))
            val silentStdout = procSilent.inputStream.bufferedReader().readText()
            assertEquals("Expected exit 6 on silent non-zero crash, got stdout=$silentStdout", 6, procSilent.exitValue())
            val silentErr = AdbTlsClient.parseLaunchFailure(silentStdout, secretToken)
            assertNotNull("Expected MACROX_HELPER_FAILED on silent non-zero exit, got: $silentStdout", silentErr)
            assertTrue("Expected exit=139 in failure detail, got: $silentErr", silentErr!!.contains("exit=139"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adbTlsClient_parseHelpersAndTimeoutMessage_distinguishWirelessPortFromInternalIpcPort() {
        val secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        assertEquals(49123, AdbTlsClient.parseBoundPort("noise\nMACROX_HELPER_BOUND:49123\nMACROX_HELPER_LAUNCHED\n"))
        assertNull(AdbTlsClient.parseBoundPort("MACROX_HELPER_BOUND:80\n"))
        assertEquals(
            "failed with [REDACTED]",
            AdbTlsClient.parseLaunchFailure("MACROX_HELPER_FAILED:failed with $secret\n", secret)
        )
        assertEquals(
            "diag [REDACTED]",
            AdbTlsClient.parseLaunchDiagnostic("MACROX_HELPER_DIAG:diag $secret\nMACROX_HELPER_LAUNCHED\n", secret)
        )

        val msg = WirelessAdbActivationManager.formatHelperIpcTimeoutMessage(
            connectHost = "192.168.1.25",
            connectPort = 38911,
            helperIpcPort = 47821,
            rawEngineReason = "Direct Helper did not respond on 127.0.0.1:47821 (ConnectException: Connection refused).",
            launchDiagnostic = "no_bound_marker(alive=0,det=setsid nohup )"
        )
        assertTrue("Expected actual Wireless Debugging endpoint in message: $msg", msg.contains("192.168.1.25:38911"))
        assertTrue("Expected internal loopback IPC endpoint in message: $msg", msg.contains("127.0.0.1:47821"))
        assertTrue("Expected helper launch diagnostic in message: $msg", msg.contains("no_bound_marker"))
        assertTrue("Expected socket error detail in message: $msg", msg.contains("ConnectException"))
        assertTrue(
            "Expected explicit clarification that 47821 is MacroX's internal port: $msg",
            msg.contains("internal helper IPC port (not Android's Wireless Debugging port)")
        )
    }

    // -------------------------------------------------------------------------
    // 5. WirelessAdbDiscoveryManager.parseHostPort edge cases
    // -------------------------------------------------------------------------

    @Test
    fun wirelessDiscovery_parseHostPort_handlesIpv4Ipv6AndInvalidInputs() {
        assertEquals("192.168.1.42" to 37123, WirelessAdbDiscoveryManager.parseHostPort(" 192.168.1.42:37123 "))
        assertEquals("fe80::1a2b" to 44444, WirelessAdbDiscoveryManager.parseHostPort("[fe80::1a2b]:44444"))
        assertNull(WirelessAdbDiscoveryManager.parseHostPort(null))
        assertNull(WirelessAdbDiscoveryManager.parseHostPort(""))
        assertNull(WirelessAdbDiscoveryManager.parseHostPort("192.168.1.42"))
        assertNull(WirelessAdbDiscoveryManager.parseHostPort("192.168.1.42:0"))
        assertNull(WirelessAdbDiscoveryManager.parseHostPort("192.168.1.42:70000"))
        assertNull(WirelessAdbDiscoveryManager.parseHostPort("[fe80::1:44444"))
    }

    // -------------------------------------------------------------------------
    // 6. ShizukuActivationManager: timeout cleanup + automatic non-daemon retry
    // -------------------------------------------------------------------------

    @Test
    fun shizukuActivation_recoversFromDaemonTimeoutWithUnbindAndNonDaemonRetry() = runBlocking {
        val fakeSink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FakeTestSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean = true
        }
        val directEngine = DirectEngineClient(bootIdProvider = { "boot-test-1" })

        val boundDaemonFlags = CopyOnWriteArrayList<Boolean>()
        val boundTags = CopyOnWriteArrayList<String>()
        val unboundRemovals = CopyOnWriteArrayList<Pair<String, Boolean>>()
        var runningServer: DirectHelperServer? = null

        data class FakeArgs(val daemon: Boolean, val tag: String)
        val dummyBinder = object : IBinder {
            override fun getInterfaceDescriptor(): String = "fake.shizuku.Service"
            override fun pingBinder(): Boolean = true
            override fun isBinderAlive(): Boolean = true
            override fun queryLocalInterface(descriptor: String): IInterface? = null
            override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
            override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
            override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = true
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit
            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
        }

        val gateway = object : ShizukuBindGateway {
            override fun buildUserServiceArgs(
                packageName: String,
                className: String,
                daemon: Boolean,
                tag: String,
                processSuffix: String,
                versionCode: Int
            ): Any = FakeArgs(daemon, tag)

            override fun bindUserService(args: Any, conn: ServiceConnection) {
                val fa = args as FakeArgs
                boundDaemonFlags.add(fa.daemon)
                boundTags.add(fa.tag)
                if (!fa.daemon) {
                    // Attempt 2 (non-daemon retry) connects immediately; Attempt 1 intentionally times out
                    conn.onServiceConnected(null as ComponentName?, dummyBinder)
                }
            }

            override fun unbindUserService(args: Any, conn: ServiceConnection, remove: Boolean) {
                val fa = args as FakeArgs
                unboundRemovals.add(fa.tag to remove)
            }

            override fun isBinderAlive(binder: IBinder): Boolean = true

            override fun startHelperOverBinder(binder: IBinder, requestedPort: Int, token: String): Pair<Int, String> {
                val srv = DirectHelperServer(
                    port = 0, // ephemeral loopback port so it never collides
                    sessionToken = token,
                    capabilitiesProvider = {
                        DirectCapabilities(
                            canCaptureRawTouch = true,
                            canInjectDirectTouch = true,
                            touchDevicePath = "/dev/input/event1",
                            axisMinX = 0,
                            axisMaxX = 1080,
                            axisMinY = 0,
                            axisMaxY = 2400,
                            helperUid = 2000,
                            helperPid = 12345,
                            bootId = "boot-test-1"
                        )
                    },
                    touchInjector = DirectTouchInjector(fakeSink)
                )
                val actualPort = srv.start()
                runningServer = srv
                return actualPort to "boot-test-1"
            }

            override fun stopHelperOverBinder(binder: IBinder) {
                runningServer?.stop()
                runningServer = null
            }
        }

        val manager = ShizukuActivationManager(
            packageName = UsbAdbActivationHelper.APP_PACKAGE,
            apkPath = "/data/app/mock/base.apk",
            versionCode = 5,
            directEngine = directEngine,
            gateway = gateway,
            statusProbe = {
                ShizukuStatusSnapshot(
                    isInstalled = true,
                    isBinderRunning = true,
                    isPermissionGranted = true,
                    shizukuUid = 2000,
                    statusDetail = "Ready"
                )
            },
            bindTimeoutMs = 150L,
            registerSystemListeners = false
        )

        try {
            val result = manager.activateDirectHelper()
            assertTrue("Expected Connected after non-daemon retry, got $result", result is DirectConnectResult.Connected)
            assertEquals(listOf(true, false), boundDaemonFlags)
            assertTrue("Attempt 1 daemon timeout must trigger unbind with remove=true", unboundRemovals.any { it.second })
            assertEquals(DirectActivationChannel.SHIZUKU, directEngine.status.value.channel)
            assertEquals(2000, directEngine.status.value.capabilities.helperUid)
            assertFalse(manager.shizukuStatus.value.isActivating)
            assertNull(manager.shizukuStatus.value.lastError)
        } finally {
            manager.close()
            runningServer?.stop()
            directEngine.close()
        }
    }

    @Test
    fun shizukuActivation_fallsBackToNewProcessWhenBothUserServiceAttemptsTimeOut() = runBlocking {
        val fakeSink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FakeTestSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean = true
        }
        val directEngine = DirectEngineClient(bootIdProvider = { "boot-test-2" })
        var runningServer: DirectHelperServer? = null
        var newProcessCalls = 0

        val gateway = object : ShizukuBindGateway {
            override fun buildUserServiceArgs(
                packageName: String,
                className: String,
                daemon: Boolean,
                tag: String,
                processSuffix: String,
                versionCode: Int
            ): Any = daemon to tag

            // Simulate an OEM ROM where UserService never calls onServiceConnected
            override fun bindUserService(args: Any, conn: ServiceConnection) = Unit
            override fun unbindUserService(args: Any, conn: ServiceConnection, remove: Boolean) = Unit
            override fun isBinderAlive(binder: IBinder): Boolean = false
            override fun startHelperOverBinder(binder: IBinder, requestedPort: Int, token: String) = 0 to "unused"
            override fun stopHelperOverBinder(binder: IBinder) = Unit

            override fun launchViaNewProcess(
                packageName: String,
                apkPath: String?,
                helperClass: String,
                processTag: String,
                ipcPort: Int,
                token: String
            ): String? {
                newProcessCalls++
                val srv = DirectHelperServer(
                    port = 0,
                    sessionToken = token,
                    capabilitiesProvider = {
                        DirectCapabilities(
                            canCaptureRawTouch = true,
                            canInjectDirectTouch = true,
                            touchDevicePath = "/dev/input/event2",
                            axisMinX = 0,
                            axisMaxX = 1080,
                            axisMinY = 0,
                            axisMaxY = 2400,
                            helperUid = 2000,
                            helperPid = 54321,
                            bootId = "boot-test-2"
                        )
                    },
                    touchInjector = DirectTouchInjector(fakeSink)
                )
                val boundPort = srv.start()
                runningServer = srv
                com.example.direct.DirectSessionRegistry.register(
                    com.example.direct.RegisteredDirectSession(
                        port = boundPort,
                        token = token,
                        pid = 54321,
                        uid = 2000,
                        bootId = "boot-test-2",
                        channel = DirectActivationChannel.SHIZUKU
                    )
                )
                return null
            }
        }

        val manager = ShizukuActivationManager(
            packageName = UsbAdbActivationHelper.APP_PACKAGE,
            apkPath = "/data/app/mock/base.apk",
            versionCode = 5,
            directEngine = directEngine,
            gateway = gateway,
            statusProbe = {
                ShizukuStatusSnapshot(
                    isInstalled = true,
                    isBinderRunning = true,
                    isPermissionGranted = true,
                    shizukuUid = 2000,
                    statusDetail = "Ready"
                )
            },
            bindTimeoutMs = 100L,
            registerSystemListeners = false
        )

        try {
            val result = manager.activateDirectHelper()
            assertTrue("Expected Connected via Shizuku newProcess fallback, got $result", result is DirectConnectResult.Connected)
            assertEquals(1, newProcessCalls)
            assertEquals(DirectActivationChannel.SHIZUKU, directEngine.status.value.channel)
            assertFalse(manager.shizukuStatus.value.isActivating)
            assertNull(manager.shizukuStatus.value.lastError)
        } finally {
            com.example.direct.DirectSessionRegistry.clear()
            manager.close()
            runningServer?.stop()
            directEngine.close()
        }
    }

    @Test
    fun shizukuActivation_failsCleanlyWhenServerIsPreV11WithoutBinding() = runBlocking {
        val directEngine = DirectEngineClient(bootIdProvider = { "boot-test-prev11" })
        var bindCalls = 0
        var permissionPrompts = 0

        val gateway = object : ShizukuBindGateway {
            override fun buildUserServiceArgs(
                packageName: String,
                className: String,
                daemon: Boolean,
                tag: String,
                processSuffix: String,
                versionCode: Int
            ): Any = daemon to tag

            override fun bindUserService(args: Any, conn: ServiceConnection) {
                bindCalls++
            }

            override fun unbindUserService(args: Any, conn: ServiceConnection, remove: Boolean) = Unit
            override fun isBinderAlive(binder: IBinder): Boolean = false
            override fun startHelperOverBinder(binder: IBinder, requestedPort: Int, token: String) = 0 to "unused"
            override fun stopHelperOverBinder(binder: IBinder) = Unit
        }

        val manager = ShizukuActivationManager(
            packageName = UsbAdbActivationHelper.APP_PACKAGE,
            apkPath = "/data/app/mock/base.apk",
            versionCode = 9,
            directEngine = directEngine,
            gateway = gateway,
            statusProbe = {
                ShizukuStatusSnapshot(
                    isInstalled = true,
                    isBinderRunning = true,
                    isPermissionGranted = false,
                    isPreV11 = true,
                    shizukuUid = 2000,
                    statusDetail = "Pre-v11"
                )
            },
            requestPermissionAction = {
                permissionPrompts++
                true
            },
            bindTimeoutMs = 100L,
            registerSystemListeners = false
        )

        try {
            assertFalse(manager.shizukuStatus.value.isReadyToActivate)
            assertFalse(manager.requestPermission())
            val res = manager.activateDirectHelper()
            assertTrue("Expected Failed for pre-v11 Shizuku, got $res", res is DirectConnectResult.Failed)
            assertTrue((res as DirectConnectResult.Failed).reason.contains("pre-v11"))
            assertEquals(0, bindCalls)
            assertEquals(0, permissionPrompts)
        } finally {
            manager.close()
            directEngine.close()
        }
    }

    @Test
    fun shizukuActivation_whenPermissionRationaleRequired_guidesToAuthorizedAppsWithoutPromptLoop() = runBlocking {
        val directEngine = DirectEngineClient(bootIdProvider = { "boot-test-rationale" })
        var permissionPrompts = 0

        val gateway = object : ShizukuBindGateway {
            override fun buildUserServiceArgs(
                packageName: String,
                className: String,
                daemon: Boolean,
                tag: String,
                processSuffix: String,
                versionCode: Int
            ): Any = daemon to tag

            override fun bindUserService(args: Any, conn: ServiceConnection) = Unit
            override fun unbindUserService(args: Any, conn: ServiceConnection, remove: Boolean) = Unit
            override fun isBinderAlive(binder: IBinder): Boolean = false
            override fun startHelperOverBinder(binder: IBinder, requestedPort: Int, token: String) = 0 to "unused"
            override fun stopHelperOverBinder(binder: IBinder) = Unit
        }

        val manager = ShizukuActivationManager(
            packageName = UsbAdbActivationHelper.APP_PACKAGE,
            apkPath = "/data/app/mock/base.apk",
            versionCode = 9,
            directEngine = directEngine,
            gateway = gateway,
            statusProbe = {
                ShizukuStatusSnapshot(
                    isInstalled = true,
                    isBinderRunning = true,
                    isPermissionGranted = false,
                    shouldShowPermissionRationale = true,
                    shizukuUid = 2000,
                    statusDetail = "Denied"
                )
            },
            requestPermissionAction = {
                permissionPrompts++
                true
            },
            bindTimeoutMs = 100L,
            registerSystemListeners = false
        )

        try {
            assertFalse(manager.requestPermission())
            assertTrue(manager.shizukuStatus.value.lastError.orEmpty().contains("Authorized applications"))

            val res = manager.activateDirectHelper()
            assertTrue("Expected Failed when rationale is set, got $res", res is DirectConnectResult.Failed)
            assertTrue((res as DirectConnectResult.Failed).reason.contains("Authorized applications"))
            assertEquals(0, permissionPrompts)
        } finally {
            manager.close()
            directEngine.close()
        }
    }

    @Test
    fun shizukuActivation_newProcessFallback_ignoresStaleTokenRegistryEntryAndUsesMatchingTokenPort() = runBlocking {
        val fakeSink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FakeTestSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean = true
        }
        val directEngine = DirectEngineClient(bootIdProvider = { "boot-test-stale-token" })
        var staleServer: DirectHelperServer? = null
        var freshServer: DirectHelperServer? = null

        val staleToken = "a".repeat(64)
        staleServer = DirectHelperServer(
            port = 0,
            sessionToken = staleToken,
            capabilitiesProvider = {
                DirectCapabilities(
                    canCaptureRawTouch = true,
                    canInjectDirectTouch = true,
                    touchDevicePath = "/dev/input/event0",
                    axisMinX = 0,
                    axisMaxX = 1080,
                    axisMinY = 0,
                    axisMaxY = 2400,
                    helperUid = 2000,
                    helperPid = 1111,
                    bootId = "boot-test-stale-token"
                )
            },
            touchInjector = DirectTouchInjector(fakeSink)
        )
        val stalePort = staleServer.start()
        com.example.direct.DirectSessionRegistry.register(
            com.example.direct.RegisteredDirectSession(
                port = stalePort,
                token = staleToken,
                pid = 1111,
                uid = 2000,
                bootId = "boot-test-stale-token",
                channel = DirectActivationChannel.SHIZUKU
            )
        )

        val gateway = object : ShizukuBindGateway {
            override fun buildUserServiceArgs(
                packageName: String,
                className: String,
                daemon: Boolean,
                tag: String,
                processSuffix: String,
                versionCode: Int
            ): Any = daemon to tag

            override fun bindUserService(args: Any, conn: ServiceConnection) = Unit
            override fun unbindUserService(args: Any, conn: ServiceConnection, remove: Boolean) = Unit
            override fun isBinderAlive(binder: IBinder): Boolean = false
            override fun startHelperOverBinder(binder: IBinder, requestedPort: Int, token: String) = 0 to "unused"
            override fun stopHelperOverBinder(binder: IBinder) = Unit

            override fun launchViaNewProcess(
                packageName: String,
                apkPath: String?,
                helperClass: String,
                processTag: String,
                ipcPort: Int,
                token: String
            ): String? {
                val srv = DirectHelperServer(
                    port = 0,
                    sessionToken = token,
                    capabilitiesProvider = {
                        DirectCapabilities(
                            canCaptureRawTouch = true,
                            canInjectDirectTouch = true,
                            touchDevicePath = "/dev/input/event3",
                            axisMinX = 0,
                            axisMaxX = 1080,
                            axisMinY = 0,
                            axisMaxY = 2400,
                            helperUid = 2000,
                            helperPid = 2222,
                            bootId = "boot-test-stale-token"
                        )
                    },
                    touchInjector = DirectTouchInjector(fakeSink)
                )
                val boundPort = srv.start()
                freshServer = srv
                // Register fresh ephemeral port for the matching token
                com.example.direct.DirectSessionRegistry.register(
                    com.example.direct.RegisteredDirectSession(
                        port = boundPort,
                        token = token,
                        pid = 2222,
                        uid = 2000,
                        bootId = "boot-test-stale-token",
                        channel = DirectActivationChannel.SHIZUKU
                    )
                )
                return null
            }
        }

        val manager = ShizukuActivationManager(
            packageName = UsbAdbActivationHelper.APP_PACKAGE,
            apkPath = "/data/app/mock/base.apk",
            versionCode = 9,
            directEngine = directEngine,
            gateway = gateway,
            statusProbe = {
                ShizukuStatusSnapshot(
                    isInstalled = true,
                    isBinderRunning = true,
                    isPermissionGranted = true,
                    shizukuUid = 2000,
                    statusDetail = "Ready"
                )
            },
            bindTimeoutMs = 80L,
            registerSystemListeners = false
        )

        try {
            val result = manager.activateDirectHelper()
            assertTrue("Expected Connected to matching token server, got $result", result is DirectConnectResult.Connected)
            assertEquals(2222, directEngine.status.value.capabilities.helperPid)
            assertEquals("/dev/input/event3", directEngine.status.value.capabilities.touchDevicePath)
        } finally {
            com.example.direct.DirectSessionRegistry.clear()
            manager.close()
            freshServer?.stop()
            staleServer.stop()
            directEngine.close()
        }
    }

    @Test
    fun adbTlsClient_pairSucceedsEvenWhenConscryptProviderIsInsertedAtPositionOne() {
        val tempDir = Files.createTempDirectory("macrox_conscrypt_pair_test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        val conscryptProvider = runCatching {
            val cls = Class.forName("org.conscrypt.Conscrypt")
            cls.getMethod("newProvider").invoke(null) as java.security.Provider
        }.getOrNull()
        val insertedName = if (conscryptProvider != null && java.security.Security.getProvider(conscryptProvider.name) == null) {
            java.security.Security.insertProviderAt(conscryptProvider, 1)
            conscryptProvider.name
        } else {
            null
        }
        try {
            val clientIdentity = AdbKeyStore(File(tempDir, "c"), "macrox@c").getOrCreateIdentity()
            val serverIdentity = AdbKeyStore(File(tempDir, "s"), "adbd@s").getOrCreateIdentity()
            val sharedMaterial = ByteArray(64) { (0x5A xor it).toByte() }
            val adbTlsClient = AdbTlsClient { _, _, _ -> sharedMaterial }

            val serverCtx = buildServerSslContext(serverIdentity)
            val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                soTimeout = 5_000
            }
            val fut = executor.submit<ByteArray?> {
                acceptAndRunPairingServer(serverSocket, serverCtx, "135790", sharedMaterial)
            }
            val res = adbTlsClient.pair("127.0.0.1", serverSocket.localPort, "135790", clientIdentity, 5_000)
            val receivedPeer = fut.get(5, TimeUnit.SECONDS)
            serverSocket.close()

            assertTrue("Expected Paired under Conscrypt provider, got $res", res is AdbPairResult.Paired)
            assertNotNull(receivedPeer)
        } finally {
            if (insertedName != null) {
                java.security.Security.removeProvider(insertedName)
            }
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adbKeyStore_keyManagerAlwaysPresentsClientCertRegardlessOfServerIssuers() {
        val tempDir = Files.createTempDirectory("macrox_km_test").toFile()
        try {
            val identity = AdbKeyStore(tempDir, "macrox@test").getOrCreateIdentity()
            val managers = identity.buildKeyManagers()
            assertEquals(1, managers.size)
            val km = managers[0] as? X509ExtendedKeyManager
            assertNotNull("Expected explicit X509ExtendedKeyManager", km)
            km!!

            val unrelatedIssuers = arrayOf(X500Principal("CN=Android ADB CA"))
            assertEquals(
                AdbKeyStore.ADB_KEY_ALIAS,
                km.chooseClientAlias(arrayOf("RSA"), unrelatedIssuers, null)
            )
            assertEquals(
                AdbKeyStore.ADB_KEY_ALIAS,
                km.chooseClientAlias(arrayOf("EC", "RSA"), unrelatedIssuers, null)
            )
            assertEquals(
                AdbKeyStore.ADB_KEY_ALIAS,
                km.chooseEngineClientAlias(arrayOf("RSA"), unrelatedIssuers, null)
            )
            assertEquals(
                AdbKeyStore.ADB_KEY_ALIAS,
                km.chooseClientAlias(null, unrelatedIssuers, null)
            )
            assertNull(km.chooseClientAlias(arrayOf("EC"), unrelatedIssuers, null))
            assertArrayEquals(arrayOf(AdbKeyStore.ADB_KEY_ALIAS), km.getClientAliases("RSA", unrelatedIssuers))
            assertArrayEquals(arrayOf(identity.certificate), km.getCertificateChain(AdbKeyStore.ADB_KEY_ALIAS))
            assertEquals(identity.keyPair.private, km.getPrivateKey(AdbKeyStore.ADB_KEY_ALIAS))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adbTlsClient_launchDirectHelperOverStrictMtlsTls13_presentsClientCertificateEvenWithUnrelatedIssuers() {
        val tempDir = Files.createTempDirectory("macrox_strict_mtls_test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val clientIdentity = AdbKeyStore(File(tempDir, "client"), "macrox@client").getOrCreateIdentity()
            val serverIdentity = AdbKeyStore(File(tempDir, "server"), "adbd@server").getOrCreateIdentity()
            val unrelatedCaIdentity = AdbKeyStore(File(tempDir, "ca"), "other@ca").getOrCreateIdentity()

            val serverCtx = buildServerSslContextWithIssuers(
                identity = serverIdentity,
                acceptedIssuersList = arrayOf(unrelatedCaIdentity.certificate),
                rejectClientCert = false
            )
            val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                soTimeout = 5_000
            }

            val receivedClientCertFuture = executor.submit<X509Certificate?> {
                serverSocket.accept().use { raw ->
                    val rawIn = raw.inputStream
                    val rawOut = raw.outputStream

                    val cnxn = AdbTlsClient.readAdbPacket(rawIn)
                    assertEquals(AdbTlsClient.CMD_CNXN, cnxn.command)

                    AdbTlsClient.writeAdbPacket(rawOut, AdbTlsClient.AdbPacket(AdbTlsClient.CMD_STLS, 1, 0, ByteArray(0)))
                    val stlsAck = AdbTlsClient.readAdbPacket(rawIn)
                    assertEquals(AdbTlsClient.CMD_STLS, stlsAck.command)

                    val tls = (serverCtx.socketFactory.createSocket(
                        raw,
                        raw.inetAddress.hostAddress,
                        raw.port,
                        true
                    ) as SSLSocket).apply {
                        useClientMode = false
                        needClientAuth = true
                        enabledProtocols = arrayOf("TLSv1.3")
                        soTimeout = 5_000
                        startHandshake()
                    }
                    tls.use { tlsSock ->
                        val peerCert = tlsSock.session.peerCertificates.firstOrNull() as? X509Certificate
                        val tlsIn = BufferedInputStream(tlsSock.inputStream)
                        val tlsOut = tlsSock.outputStream
                        AdbTlsClient.writeAdbPacket(
                            tlsOut,
                            AdbTlsClient.AdbPacket(
                                AdbTlsClient.CMD_CNXN,
                                AdbTlsClient.A_VERSION,
                                AdbTlsClient.MAX_PAYLOAD,
                                "device::ro.product.name=test\u0000".toByteArray(Charsets.UTF_8)
                            )
                        )
                        val openPkt = AdbTlsClient.readAdbPacket(tlsIn)
                        assertEquals(AdbTlsClient.CMD_OPEN, openPkt.command)
                        val remoteId = 9
                        AdbTlsClient.writeAdbPacket(tlsOut, AdbTlsClient.AdbPacket(AdbTlsClient.CMD_OKAY, remoteId, openPkt.arg0, ByteArray(0)))
                        // Read stdin token write
                        val wrte = AdbTlsClient.readAdbPacket(tlsIn)
                        assertEquals(AdbTlsClient.CMD_WRTE, wrte.command)
                        val outPayload = "${AdbTlsClient.HELPER_BOUND_PREFIX}47821\n${AdbTlsClient.LAUNCH_OK_MARKER}\n"
                            .toByteArray(Charsets.UTF_8)
                        AdbTlsClient.writeAdbPacket(
                            tlsOut,
                            AdbTlsClient.AdbPacket(
                                AdbTlsClient.CMD_WRTE,
                                remoteId,
                                openPkt.arg0,
                                AdbTlsClient.encodeShellV2Frame(1, outPayload)
                            )
                        )
                        peerCert
                    }
                }
            }

            val client = AdbTlsClient()
            val res = client.launchDirectHelper(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                identity = clientIdentity,
                appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
                ipcPort = 47821,
                sessionToken = "strict-mtls-token-123",
                timeoutMs = 5_000
            )
            val peerCert = receivedClientCertFuture.get(5, TimeUnit.SECONDS)
            serverSocket.close()

            assertTrue("Expected Launched over strict mTLS, got $res", res is AdbLaunchResult.Launched)
            assertEquals(47821, (res as AdbLaunchResult.Launched).boundPort)
            assertNotNull("Server must receive client X.509 certificate", peerCert)
            assertArrayEquals(clientIdentity.certificate.encoded, peerCert!!.encoded)
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adbTlsClient_tlsCertificateRejectionMarksAuthRejectedAndSanitizesBoringSslError() {
        val boringSslEx = SSLException(
            "Read error: ssl=0xb400006f9fe14a18: Failure in SSL library, usually a protocol error " +
                "error:1000045c:SSL routines:OPENSSL_internal:TLSV1_ALERT_CERTIFICATE_REQUIRED " +
                "(external/boringssl/src/ssl/tls_record.cc:491 0xb400006f4fe75ae0:0x00000003)"
        )
        assertTrue(AdbTlsClient.isTlsCertificateAuthAlert(boringSslEx))
        assertTrue(AdbTlsClient.isTlsCertificateAuthAlert(SSLException("TLSV1_ALERT_BAD_CERTIFICATE")))
        assertTrue(AdbTlsClient.isTlsCertificateAuthAlert(SSLHandshakeException("Remote host terminated the handshake")))
        assertFalse(AdbTlsClient.isTlsCertificateAuthAlert(SSLException("Broken pipe")))

        val sanitized = AdbTlsClient.sanitizeSslMessage(boringSslEx)
        assertFalse("Sanitized message should strip pointer addresses", sanitized.contains("0xb40000"))
        assertFalse("Sanitized message should strip source path", sanitized.contains("external/boringssl"))

        // End-to-end loopback check: when server rejects the client cert, launchDirectHelper sets authRejected = true
        val tempDir = Files.createTempDirectory("macrox_reject_cert_test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val clientIdentity = AdbKeyStore(File(tempDir, "client"), "macrox@client").getOrCreateIdentity()
            val serverIdentity = AdbKeyStore(File(tempDir, "server"), "adbd@server").getOrCreateIdentity()
            val serverCtx = buildServerSslContextWithIssuers(
                identity = serverIdentity,
                acceptedIssuersList = emptyArray(),
                rejectClientCert = true
            )
            val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                soTimeout = 5_000
            }
            val serverFut = executor.submit {
                runCatching {
                    serverSocket.accept().use { raw ->
                        val rawIn = raw.inputStream
                        val rawOut = raw.outputStream
                        AdbTlsClient.readAdbPacket(rawIn)
                        AdbTlsClient.writeAdbPacket(rawOut, AdbTlsClient.AdbPacket(AdbTlsClient.CMD_STLS, 1, 0, ByteArray(0)))
                        AdbTlsClient.readAdbPacket(rawIn)
                        val tls = (serverCtx.socketFactory.createSocket(
                            raw,
                            raw.inetAddress.hostAddress,
                            raw.port,
                            true
                        ) as SSLSocket).apply {
                            useClientMode = false
                            needClientAuth = true
                            enabledProtocols = arrayOf("TLSv1.3")
                            soTimeout = 5_000
                        }
                        tls.use { it.startHandshake() }
                    }
                }
            }

            val res = AdbTlsClient().launchDirectHelper(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                identity = clientIdentity,
                appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
                ipcPort = 47821,
                sessionToken = "rejected-cert-token",
                timeoutMs = 5_000
            )
            serverFut.get(5, TimeUnit.SECONDS)
            serverSocket.close()

            assertTrue("Expected Failed result when server rejects cert, got $res", res is AdbLaunchResult.Failed)
            val failed = res as AdbLaunchResult.Failed
            assertTrue("Expected authRejected=true so stale PAIRED KEY READY clears, got $failed", failed.authRejected)
            assertFalse("User-facing error must not dump BoringSSL hex pointer", failed.reason.contains("ssl=0x"))
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adbTlsClient_socketCloseDuringTls13AuthHandshakeMarksAuthRejected() {
        assertTrue(AdbTlsClient.isTransportClosureDuringAuth(java.net.SocketException("Broken pipe")))
        assertTrue(AdbTlsClient.isTransportClosureDuringAuth(SSLException("Connection reset")))
        assertFalse(AdbTlsClient.isTransportClosureDuringAuth(SSLException("Unrelated protocol error")))

        val tempDir = Files.createTempDirectory("macrox_tls_rst_auth_test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val clientIdentity = AdbKeyStore(File(tempDir, "client"), "macrox@client").getOrCreateIdentity()
            repeat(6) {
                val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                    soTimeout = 5_000
                }
                val serverFut = executor.submit {
                    runCatching {
                        serverSocket.accept().use { raw ->
                            val rawIn = raw.inputStream
                            val rawOut = raw.outputStream
                            AdbTlsClient.readAdbPacket(rawIn)
                            AdbTlsClient.writeAdbPacket(rawOut, AdbTlsClient.AdbPacket(AdbTlsClient.CMD_STLS, 1, 0, ByteArray(0)))
                            AdbTlsClient.readAdbPacket(rawIn)
                            // Force TCP RST immediately as client enters TLS 1.3 auth handshake
                            runCatching { raw.setSoLinger(true, 0) }
                            raw.close()
                        }
                    }
                }

                val res = AdbTlsClient().launchDirectHelper(
                    host = "127.0.0.1",
                    port = serverSocket.localPort,
                    identity = clientIdentity,
                    appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                    helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                    processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
                    ipcPort = 47821,
                    sessionToken = "tls-reset-auth-token",
                    timeoutMs = 5_000
                )
                serverFut.get(5, TimeUnit.SECONDS)
                serverSocket.close()

                assertTrue("Expected Failed on handshake socket close, got $res", res is AdbLaunchResult.Failed)
                val failed = res as AdbLaunchResult.Failed
                assertTrue(
                    "Socket closure during TLS handshake must mark authRejected=true so stale PAIRED KEY READY clears, got $failed",
                    failed.authRejected
                )
            }
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun adbTlsClient_immediateServerCloseAfterLaunchOkMarkerStillReturnsLaunched() {
        val tempDir = Files.createTempDirectory("macrox_post_launch_close_test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val clientIdentity = AdbKeyStore(File(tempDir, "client"), "macrox@client").getOrCreateIdentity()
            val serverIdentity = AdbKeyStore(File(tempDir, "server"), "adbd@server").getOrCreateIdentity()
            val serverCtx = buildServerSslContext(serverIdentity)

            repeat(10) {
                val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                    soTimeout = 5_000
                }
                val serverFut = executor.submit {
                    serverSocket.accept().use { raw ->
                        val rawIn = raw.inputStream
                        val rawOut = raw.outputStream
                        AdbTlsClient.readAdbPacket(rawIn)
                        AdbTlsClient.writeAdbPacket(rawOut, AdbTlsClient.AdbPacket(AdbTlsClient.CMD_STLS, 1, 0, ByteArray(0)))
                        AdbTlsClient.readAdbPacket(rawIn)
                        val tls = (serverCtx.socketFactory.createSocket(
                            raw,
                            raw.inetAddress.hostAddress,
                            raw.port,
                            true
                        ) as SSLSocket).apply {
                            useClientMode = false
                            needClientAuth = true
                            enabledProtocols = arrayOf("TLSv1.3")
                            soTimeout = 5_000
                            startHandshake()
                        }
                        val tlsIn = BufferedInputStream(tls.inputStream)
                        val tlsOut = tls.outputStream
                        AdbTlsClient.writeAdbPacket(
                            tlsOut,
                            AdbTlsClient.AdbPacket(
                                AdbTlsClient.CMD_CNXN,
                                AdbTlsClient.A_VERSION,
                                AdbTlsClient.MAX_PAYLOAD,
                                "device::ro.product.name=test\u0000".toByteArray(Charsets.UTF_8)
                            )
                        )
                        val openPkt = AdbTlsClient.readAdbPacket(tlsIn)
                        val remoteId = 17
                        AdbTlsClient.writeAdbPacket(tlsOut, AdbTlsClient.AdbPacket(AdbTlsClient.CMD_OKAY, remoteId, openPkt.arg0, ByteArray(0)))
                        AdbTlsClient.readAdbPacket(tlsIn) // stdin token
                        val outPayload = "${AdbTlsClient.HELPER_BOUND_PREFIX}47821\n${AdbTlsClient.LAUNCH_OK_MARKER}\n"
                            .toByteArray(Charsets.UTF_8)
                        AdbTlsClient.writeAdbPacket(
                            tlsOut,
                            AdbTlsClient.AdbPacket(
                                AdbTlsClient.CMD_WRTE,
                                remoteId,
                                openPkt.arg0,
                                AdbTlsClient.encodeShellV2Frame(1, outPayload)
                            )
                        )
                        // Immediately close TLS & TCP sockets before client writes CMD_OKAY / CMD_CLSE
                        runCatching { tls.close() }
                        runCatching { raw.close() }
                    }
                }

                val res = AdbTlsClient().launchDirectHelper(
                    host = "127.0.0.1",
                    port = serverSocket.localPort,
                    identity = clientIdentity,
                    appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                    helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                    processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
                    ipcPort = 47821,
                    sessionToken = "post-launch-close-token",
                    timeoutMs = 5_000
                )
                serverFut.get(5, TimeUnit.SECONDS)
                serverSocket.close()

                assertTrue(
                    "Best-effort CMD_OKAY/CMD_CLSE teardown after LAUNCH_OK_MARKER must not fail launch, got $res",
                    res is AdbLaunchResult.Launched
                )
                assertEquals(47821, (res as AdbLaunchResult.Launched).boundPort)
            }
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers for loopback TLS 1.3 pairing server
    // -------------------------------------------------------------------------

    private fun buildServerSslContext(identity: AdbKeyStore.AdbIdentity): SSLContext =
        buildServerSslContextWithIssuers(identity, acceptedIssuersList = emptyArray(), rejectClientCert = false)

    private fun buildServerSslContextWithIssuers(
        identity: AdbKeyStore.AdbIdentity,
        acceptedIssuersList: Array<X509Certificate>,
        rejectClientCert: Boolean
    ): SSLContext {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", identity.keyPair.private, charArrayOf(), arrayOf(identity.certificate))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val trustManager = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (rejectClientCert) {
                    throw java.security.cert.CertificateException("Client certificate not authorized in adb_keys")
                }
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = acceptedIssuersList
        })
        return SSLContext.getInstance("TLSv1.3").apply {
            init(kmf.keyManagers, trustManager, SecureRandom())
        }
    }

    private fun acceptAndRunPairingServer(
        serverSocket: ServerSocket,
        serverCtx: SSLContext,
        expectedPin: String,
        exportedKey: ByteArray
    ): ByteArray? {
        return serverSocket.accept().use { raw ->
            val ssl = (serverCtx.socketFactory.createSocket(
                raw,
                raw.inetAddress.hostAddress,
                raw.port,
                true
            ) as SSLSocket).apply {
                useClientMode = false
                wantClientAuth = true
                enabledProtocols = arrayOf("TLSv1.3")
                soTimeout = 5_000
                startHandshake()
            }

            ssl.use { tls ->
                val input = BufferedInputStream(tls.inputStream)
                val output = tls.outputStream

                val pw = expectedPin.toByteArray(Charsets.UTF_8) + exportedKey
                val bob = Spake2Protocol.Spake2Session(Spake2Protocol.Role.SERVER, pw)

                val clientSpake = AdbTlsClient.readPairingPacket(input, maxPayload = 1024)
                val bobMsg = bob.generateMessage()
                output.write(Spake2Protocol.encodePairingPacket(Spake2Protocol.PACKET_TYPE_SPAKE2_MSG, bobMsg))
                output.flush()

                val shared = bob.processPeerMessage(clientSpake.payload)
                val cipher = Spake2Protocol.Aes128GcmCipher(shared)

                val clientPeerPkt = AdbTlsClient.readPairingPacket(input, maxPayload = 16_384)
                return@use try {
                    val plainPeer = cipher.decrypt(clientPeerPkt.payload)
                    val ackPeer = Spake2Protocol.buildPeerInfo(
                        Spake2Protocol.PEER_INFO_TYPE_ADB_DEVICE_GUID,
                        "device-guid-test"
                    )
                    val encAck = cipher.encrypt(ackPeer)
                    output.write(Spake2Protocol.encodePairingPacket(Spake2Protocol.PACKET_TYPE_PEER_INFO, encAck))
                    output.flush()
                    plainPeer
                } catch (_: AEADBadTagException) {
                    // Simulate adbd closing stream on bad PIN / GCM auth tag failure
                    null
                }
            }
        }
    }
}
