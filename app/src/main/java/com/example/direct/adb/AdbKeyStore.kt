package com.example.direct.adb

import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory

/**
 * Persists MacroX's device-local 2048-bit RSA identity for Android 11+ Wireless Debugging
 * in app-private storage (zero external storage permissions, zero third-party crypto JARs).
 *
 * Generates:
 * - PKCS#8 private key + X.509 public key
 * - Self-signed X.509 v3 certificate for TLS 1.3 mutual authentication (mTLS)
 * - AOSP 524-byte `RSAPublicKey` struct Base64 representation for ADB `PeerInfo` & `AUTH`
 */
class AdbKeyStore(
    private val storageDir: File,
    private val keyLabel: String = "macrox@android"
) {
    private val privateKeyFile = File(storageDir, "adb_identity.pk8")
    private val publicKeyFile = File(storageDir, "adb_identity.pub")
    private val certFile = File(storageDir, "adb_identity.cer")
    private val pairedFlagFile = File(storageDir, "adb_paired.flag")

    @Synchronized
    fun hasPairedSuccessfully(): Boolean = pairedFlagFile.exists() && privateKeyFile.exists() && certFile.exists()

    @Synchronized
    fun markPairedSuccessfully() {
        storageDir.mkdirs()
        pairedFlagFile.writeText("paired", Charsets.UTF_8)
    }

    @Synchronized
    fun clearPairedState() {
        runCatching { pairedFlagFile.delete() }
    }

    @Synchronized
    fun getOrCreateIdentity(): AdbIdentity {
        if (privateKeyFile.exists() && publicKeyFile.exists() && certFile.exists()) {
            val loaded = runCatching { loadExistingIdentity() }.getOrNull()
            if (loaded != null) return loaded
        }
        return generateAndPersistIdentity()
    }

    private fun loadExistingIdentity(): AdbIdentity {
        val kf = KeyFactory.getInstance("RSA")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privateKeyFile.readBytes()))
        val pub = kf.generatePublic(X509EncodedKeySpec(publicKeyFile.readBytes())) as RSAPublicKey
        val cf = CertificateFactory.getInstance("X.509")
        val cert = ByteArrayInputStream(certFile.readBytes()).use {
            cf.generateCertificate(it) as X509Certificate
        }
        return AdbIdentity(KeyPair(pub, priv), cert, encodeAdbPublicKeyString(pub, keyLabel))
    }

    private fun generateAndPersistIdentity(): AdbIdentity {
        storageDir.mkdirs()
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val pair = kpg.generateKeyPair()
        val certDer = buildSelfSignedX509Der(pair, commonName = "MacroX ADB")
        val cf = CertificateFactory.getInstance("X.509")
        val cert = ByteArrayInputStream(certDer).use { cf.generateCertificate(it) as X509Certificate }

        privateKeyFile.writeBytes(pair.private.encoded)
        publicKeyFile.writeBytes(pair.public.encoded)
        certFile.writeBytes(certDer)
        // A freshly generated identity is not yet paired with adbd
        runCatching { pairedFlagFile.delete() }

        val adbPub = encodeAdbPublicKeyString(pair.public as RSAPublicKey, keyLabel)
        return AdbIdentity(pair, cert, adbPub)
    }

    data class AdbIdentity(
        val keyPair: KeyPair,
        val certificate: X509Certificate,
        val adbPublicKeyLine: String
    ) {
        fun buildKeyManagers(): Array<KeyManager> {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("adbkey", keyPair.private, charArrayOf(), arrayOf(certificate))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, charArrayOf())
            return kmf.keyManagers
        }

        fun signAdbAuthToken(tokenBytes: ByteArray): ByteArray {
            // AOSP adbd calls RSA_verify(NID_sha1, token, 20, ...) treating the 20-byte challenge
            // as an already-computed SHA-1 digest rather than hashing it a second time.
            val payload = SHA1_DIGEST_INFO_PREFIX + tokenBytes
            val sig = Signature.getInstance("NONEwithRSA")
            sig.initSign(keyPair.private)
            sig.update(payload)
            return sig.sign()
        }
    }

    companion object {
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )
        private const val ANDROID_PUBKEY_MODULUS_SIZE = 256 // 2048 bits
        private const val ANDROID_PUBKEY_MODULUS_WORDS = ANDROID_PUBKEY_MODULUS_SIZE / 4

        /**
         * Encodes an RSA-2048 public key into AOSP's 524-byte `RSAPublicKey` Base64 string:
         * `base64(struct RSAPublicKey) + " " + name`
         */
        fun encodeAdbPublicKeyString(
            publicKey: RSAPublicKey,
            name: String = "macrox@android"
        ): String {
            val rawStruct = encodeAdbPublicKeyStruct(publicKey)
            val b64 = try {
                Base64.encodeToString(rawStruct, Base64.NO_WRAP)
            } catch (_: Throwable) {
                java.util.Base64.getEncoder().encodeToString(rawStruct)
            }
            return "$b64 $name"
        }

        fun encodeAdbPublicKeyStruct(publicKey: RSAPublicKey): ByteArray {
            val n = publicKey.modulus
            val e = publicKey.publicExponent.toInt()
            val wordMask = BigInteger.ONE.shiftLeft(32)

            // n0inv = -(n^-1) mod 2^32
            val n0 = n.mod(wordMask)
            val n0inv = n0.modInverse(wordMask).negate().mod(wordMask).toLong().toInt()

            // rr = R^2 mod n, where R = 2^2048
            val r = BigInteger.ONE.shiftLeft(ANDROID_PUBKEY_MODULUS_SIZE * 8)
            val rr = r.multiply(r).mod(n)

            val buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(ANDROID_PUBKEY_MODULUS_WORDS)
            buf.putInt(n0inv)
            writeLittleEndianWords(buf, n, ANDROID_PUBKEY_MODULUS_WORDS)
            writeLittleEndianWords(buf, rr, ANDROID_PUBKEY_MODULUS_WORDS)
            buf.putInt(e)
            return buf.array()
        }

        private fun writeLittleEndianWords(buf: ByteBuffer, value: BigInteger, words: Int) {
            var rem = value
            val mask = BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE)
            for (i in 0 until words) {
                val word = rem.and(mask).toLong().toInt()
                buf.putInt(word)
                rem = rem.shiftRight(32)
            }
        }

        /**
         * Builds a minimal standards-compliant self-signed X.509 v3 DER certificate using
         * SHA256withRSA without BouncyCastle dependencies.
         */
        fun buildSelfSignedX509Der(
            keyPair: KeyPair,
            commonName: String = "MacroX ADB"
        ): ByteArray {
            val serial = BigInteger(62, SecureRandom()).add(BigInteger.ONE)
            val sigAlgSeq = derSeq(
                // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption)
                byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B),
                byteArrayOf(0x05, 0x00) // NULL
            )
            val nameDer = derSeq(
                derTag(
                    0x31, // SET
                    derSeq(
                        // OID 2.5.4.3 (commonName)
                        byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03),
                        derUtf8String(commonName)
                    )
                )
            )
            val validity = derSeq(
                derUtcTime("240101000000Z"),
                derUtcTime("491231235959Z")
            )
            val spki = keyPair.public.encoded
            val versionTag = derTag(0xA0, derInteger(BigInteger.valueOf(2)))

            val tbsCert = derSeq(
                versionTag,
                derInteger(serial),
                sigAlgSeq,
                nameDer,
                validity,
                nameDer,
                spki
            )

            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(keyPair.private)
            signer.update(tbsCert)
            val sigBytes = signer.sign()

            val bitString = ByteArrayOutputStream().apply {
                write(0x00) // 0 unused bits
                write(sigBytes)
            }.toByteArray()

            return derSeq(
                tbsCert,
                sigAlgSeq,
                derTag(0x03, bitString)
            )
        }

        private fun derSeq(vararg items: ByteArray): ByteArray {
            val body = ByteArrayOutputStream()
            for (item in items) body.write(item)
            return derTag(0x30, body.toByteArray())
        }

        private fun derInteger(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())

        private fun derUtf8String(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))

        private fun derUtcTime(utc: String): ByteArray = derTag(0x17, utc.toByteArray(Charsets.US_ASCII))

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len <= 0xFF -> {
                    out.write(0x81)
                    out.write(len)
                }
                len <= 0xFFFF -> {
                    out.write(0x82)
                    out.write((len shr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(0x83)
                    out.write((len shr 16) and 0xFF)
                    out.write((len shr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}
