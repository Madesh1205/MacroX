package com.example.direct.adb

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin implementation of AOSP's Android 11+ ADB Wireless Pairing cryptography:
 * 1. BoringSSL-compatible **SPAKE2 over Edwards25519** (`M`, `N`, `"adb pair client"` / `"adb pair server"`, SHA-512 transcript)
 * 2. **HKDF-SHA256** (`info = "adb pairing_auth aes-128-gcm key"`, 16-byte key)
 * 3. **AES-128-GCM** stateful sequence cipher (`12-byte` LE counter nonce, `16-byte` auth tag)
 * 4. **PairingPacketHeader** (`version=1`, `type=0|1`, big-endian `payload` length) & 8192-byte **PeerInfo** framing
 *
 * Zero external dependencies and deterministic JVM testability.
 */
object Spake2Protocol {
    const val PACKET_VERSION: Byte = 1
    const val PACKET_TYPE_SPAKE2_MSG: Byte = 0
    const val PACKET_TYPE_PEER_INFO: Byte = 1

    const val PEER_INFO_TYPE_ADB_RSA_PUB_KEY: Byte = 0
    const val PEER_INFO_TYPE_ADB_DEVICE_GUID: Byte = 1
    const val PEER_INFO_MAX_DATA_SIZE = 8191
    const val PEER_INFO_TOTAL_SIZE = 8192

    // AOSP `pairing_auth.cpp` passes `sizeof(kClientName)` / `sizeof(kServerName)` (16 bytes each)
    // and `tls_connection.cpp` passes `sizeof(kExportedKeyLabel)` (10 bytes), including the trailing NUL.
    // `aes_128_gcm.cpp` uses `sizeof(info) - 1` (31 bytes, no NUL) for HKDF_INFO.
    const val CLIENT_NAME = "adb pair client\u0000"
    const val SERVER_NAME = "adb pair server\u0000"
    const val EXPORTED_KEY_LABEL = "adb-label\u0000"
    const val EXPORTED_KEY_SIZE = 64
    private const val HKDF_INFO = "adb pairing_auth aes-128-gcm key"

    // Edwards25519 field prime p = 2^255 - 19 and subgroup order L
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val SQRT_M1: BigInteger = BigInteger.valueOf(2)
        .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    // RFC 8032 Edwards25519 base point B: y = 4/5 mod p, positive x
    private val BASE_POINT: EdwardsPoint by lazy {
        val bytes = ByteArray(32)
        val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        encodeYSign(y, 0).let { decodePoint(it) }
    }

    // BoringSSL crypto/curve25519/spake25519.c kM & kN (SHA-256 of "edwards25519 point generation seed (M/N)")
    private val M_HEX = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"
    private val N_HEX = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"

    val M_POINT: EdwardsPoint by lazy { decodePoint(hexToBytes(M_HEX)) }
    val N_POINT: EdwardsPoint by lazy { decodePoint(hexToBytes(N_HEX)) }

    enum class Role {
        CLIENT, // Alice ("adb pair client")
        SERVER  // Bob   ("adb pair server")
    }

    data class EdwardsPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger
    ) {
        companion object {
            val IDENTITY = EdwardsPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

            fun fromAffine(x: BigInteger, y: BigInteger): EdwardsPoint {
                val xm = x.mod(P)
                val ym = y.mod(P)
                return EdwardsPoint(xm, ym, BigInteger.ONE, xm.multiply(ym).mod(P))
            }
        }

        fun toAffine(): Pair<BigInteger, BigInteger> {
            val zInv = z.modInverse(P)
            return x.multiply(zInv).mod(P) to y.multiply(zInv).mod(P)
        }

        fun negate(): EdwardsPoint {
            return EdwardsPoint(x.negate().mod(P), y, z, t.negate().mod(P))
        }

        fun add(other: EdwardsPoint): EdwardsPoint {
            val a = y.subtract(x).multiply(other.y.subtract(other.x)).mod(P)
            val b = y.add(x).multiply(other.y.add(other.x)).mod(P)
            val c = t.multiply(BigInteger.valueOf(2)).multiply(D).multiply(other.t).mod(P)
            val dTerm = z.multiply(BigInteger.valueOf(2)).multiply(other.z).mod(P)
            val e = b.subtract(a).mod(P)
            val f = dTerm.subtract(c).mod(P)
            val g = dTerm.add(c).mod(P)
            val h = b.add(a).mod(P)
            return EdwardsPoint(
                x = e.multiply(f).mod(P),
                y = g.multiply(h).mod(P),
                z = f.multiply(g).mod(P),
                t = e.multiply(h).mod(P)
            )
        }

        fun doublePoint(): EdwardsPoint = add(this)

        fun scalarMul(scalar: BigInteger): EdwardsPoint {
            var s = scalar
            var result = IDENTITY
            var base = this
            while (s.signum() > 0) {
                if (s.testBit(0)) {
                    result = result.add(base)
                }
                base = base.doublePoint()
                s = s.shiftRight(1)
            }
            return result
        }

        fun encode(): ByteArray {
            val (ax, ay) = toAffine()
            val sign = if (ax.testBit(0)) 1 else 0
            return encodeYSign(ay, sign)
        }
    }

    /**
     * Stateful BoringSSL-compatible SPAKE2 exchange session.
     */
    class Spake2Session(
        val role: Role,
        password: ByteArray,
        private val myName: ByteArray = if (role == Role.CLIENT) CLIENT_NAME.toByteArray(Charsets.UTF_8) else SERVER_NAME.toByteArray(Charsets.UTF_8),
        private val peerName: ByteArray = if (role == Role.CLIENT) SERVER_NAME.toByteArray(Charsets.UTF_8) else CLIENT_NAME.toByteArray(Charsets.UTF_8),
        random: SecureRandom = SecureRandom()
    ) {
        private val passwordHash: ByteArray
        private val passwordScalar: BigInteger
        private val privateScalarBytes: ByteArray
        private val privateScalar: BigInteger
        private var myMessage: ByteArray? = null

        init {
            // BoringSSL SPAKE2_CTX_new: store full 64-byte SHA-512(password) in ctx->password_hash
            // and reduce it mod L via x25519_sc_reduce into ctx->password_scalar.
            val digest = MessageDigest.getInstance("SHA-512").digest(password)
            passwordHash = digest
            passwordScalar = fromLittleEndian(digest).mod(L)

            // BoringSSL SPAKE2_generate_msg: 32 random bytes clamped (x[0] &= 248, x[31] &= 63, x[31] |= 64)
            // Note: Clamping guarantees x is a multiple of cofactor 8 in the prime-order subgroup.
            val priv = ByteArray(32)
            random.nextBytes(priv)
            priv[0] = (priv[0].toInt() and 248).toByte()
            priv[31] = (priv[31].toInt() and 63).toByte()
            priv[31] = (priv[31].toInt() or 64).toByte()
            privateScalarBytes = priv
            privateScalar = fromLittleEndian(priv)
        }

        fun generateMessage(): ByteArray {
            myMessage?.let { return it }
            val blindBase = if (role == Role.CLIENT) M_POINT else N_POINT
            val msgPoint = BASE_POINT.scalarMul(privateScalar)
                .add(blindBase.scalarMul(passwordScalar))
            val encoded = msgPoint.encode()
            myMessage = encoded
            return encoded
        }

        fun processPeerMessage(theirMsg: ByteArray): ByteArray {
            require(theirMsg.size == 32) { "Expected 32-byte SPAKE2 message, got ${theirMsg.size}." }
            val myMsg = generateMessage()
            val peerPoint = decodePoint(theirMsg)
            val unblindBase = if (role == Role.CLIENT) N_POINT else M_POINT

            // dh = privateScalar * (theirPoint - passwordScalar * unblindBase)
            val unblinded = peerPoint.add(unblindBase.scalarMul(passwordScalar).negate())
            val sharedPoint = unblinded.scalarMul(privateScalar)
            require(!sharedPoint.toAffine().let { it.first == BigInteger.ZERO && it.second == BigInteger.ONE }) {
                "SPAKE2 derived identity element."
            }
            val dhBytes = sharedPoint.encode()

            val (aliceName, bobName, aliceMsg, bobMsg) = if (role == Role.CLIENT) {
                Quad(myName, peerName, myMsg, theirMsg)
            } else {
                Quad(peerName, myName, theirMsg, myMsg)
            }

            // BoringSSL transcript: SHA512(len||alice || len||bob || len||X || len||Y || len||Z || len||password_hash)
            val sha = MessageDigest.getInstance("SHA-512")
            updateLenPrefixed(sha, aliceName)
            updateLenPrefixed(sha, bobName)
            updateLenPrefixed(sha, aliceMsg)
            updateLenPrefixed(sha, bobMsg)
            updateLenPrefixed(sha, dhBytes)
            updateLenPrefixed(sha, passwordHash)
            return sha.digest()
        }

        private data class Quad(
            val a: ByteArray,
            val b: ByteArray,
            val x: ByteArray,
            val y: ByteArray
        )

        private fun updateLenPrefixed(md: MessageDigest, data: ByteArray) {
            val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            lenBuf.putLong(data.size.toLong())
            md.update(lenBuf.array())
            md.update(data)
        }
    }

    /**
     * Stateful AES-128-GCM codec matching AOSP `adb/pairing_auth/aes_128_gcm.cpp`.
     */
    class Aes128GcmCipher(keyMaterial64: ByteArray) {
        private val aesKey: SecretKeySpec
        private var encSeq: Long = 0L
        private var decSeq: Long = 0L

        init {
            val keyBytes = hkdfSha256(
                ikm = keyMaterial64,
                salt = ByteArray(0),
                info = HKDF_INFO.toByteArray(Charsets.UTF_8),
                length = 16
            )
            aesKey = SecretKeySpec(keyBytes, "AES")
        }

        fun encrypt(plaintext: ByteArray): ByteArray {
            val nonce = sequenceToNonce(encSeq++)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, nonce))
            return cipher.doFinal(plaintext)
        }

        fun decrypt(ciphertextAndTag: ByteArray): ByteArray {
            val nonce = sequenceToNonce(decSeq++)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, nonce))
            return cipher.doFinal(ciphertextAndTag)
        }

        private fun sequenceToNonce(seq: Long): ByteArray {
            val buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            buf.putLong(seq)
            buf.putInt(0)
            return buf.array()
        }
    }

    fun encodePairingPacket(type: Byte, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(6 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(PACKET_VERSION)
        buf.put(type)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    fun buildPeerInfo(type: Byte, dataString: String): ByteArray {
        val raw = ByteArray(PEER_INFO_TOTAL_SIZE)
        raw[0] = type
        val strBytes = dataString.toByteArray(Charsets.UTF_8)
        val copyLen = minOf(strBytes.size, PEER_INFO_MAX_DATA_SIZE - 1)
        System.arraycopy(strBytes, 0, raw, 1, copyLen)
        raw[1 + copyLen] = 0 // explicit NUL terminator
        return raw
    }

    fun parsePeerInfoType(peerInfoBytes: ByteArray): Byte {
        require(peerInfoBytes.size == PEER_INFO_TOTAL_SIZE) { "Unexpected PeerInfo size: ${peerInfoBytes.size}" }
        return peerInfoBytes[0]
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prkMac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(actualSalt, "HmacSHA256"))
        }
        val prk = prkMac.doFinal(ikm)

        val out = ByteArrayOutputStream()
        var previous = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            val expandMac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(prk, "HmacSHA256"))
            }
            expandMac.update(previous)
            expandMac.update(info)
            expandMac.update(counter.toByte())
            previous = expandMac.doFinal()
            val needed = minOf(previous.size, length - out.size())
            out.write(previous, 0, needed)
            counter++
        }
        return out.toByteArray()
    }

    internal fun decodePoint(bytes: ByteArray): EdwardsPoint {
        require(bytes.size == 32) { "Point must be 32 bytes." }
        val copy = bytes.copyOf()
        val sign = (copy[31].toInt() ushr 7) and 1
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(copy)
        require(y < P) { "Point y coordinate out of field range." }

        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)

        val v3 = v.modPow(BigInteger.valueOf(3), P)
        val v7 = v.modPow(BigInteger.valueOf(7), P)
        val uv7 = u.multiply(v7).mod(P)
        var x = u.multiply(v3).multiply(uv7.modPow(P.subtract(BigInteger.valueOf(5)).shiftRight(3), P)).mod(P)

        val vx2 = v.multiply(x).multiply(x).mod(P)
        if (vx2 != u) {
            if (vx2 == u.negate().mod(P)) {
                x = x.multiply(SQRT_M1).mod(P)
            } else {
                throw IllegalArgumentException("Invalid Edwards25519 point encoding.")
            }
        }
        if (x == BigInteger.ZERO && sign == 1) {
            throw IllegalArgumentException("Invalid Edwards25519 zero-x negative sign.")
        }
        if ((if (x.testBit(0)) 1 else 0) != sign) {
            x = P.subtract(x)
        }
        return EdwardsPoint.fromAffine(x, y)
    }

    private fun encodeYSign(y: BigInteger, sign: Int): ByteArray {
        val out = toLittleEndian32(y.mod(P))
        if (sign != 0) {
            out[31] = (out[31].toInt() or 0x80).toByte()
        }
        return out
    }

    private fun fromLittleEndian(le: ByteArray): BigInteger {
        val be = ByteArray(le.size + 1)
        for (i in le.indices) {
            be[le.size - i] = le[i]
        }
        return BigInteger(1, be)
    }

    private fun toLittleEndian32(value: BigInteger): ByteArray {
        val out = ByteArray(32)
        val be = value.toByteArray()
        for (i in 0 until minOf(32, be.size)) {
            out[i] = be[be.size - 1 - i]
        }
        return out
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
