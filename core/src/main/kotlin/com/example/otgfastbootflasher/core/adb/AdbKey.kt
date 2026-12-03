package com.example.otgfastbootflasher.core.adb

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Holds the host's ADB RSA key. The device shows its own "Allow USB debugging?" dialog for an unknown key. */
interface AdbKeyProvider {
    /** Signs the 20-byte AUTH token the way adbd expects (RSA PKCS#1 v1.5 over a SHA-1 DigestInfo, token as pre-hashed digest). */
    fun signToken(token: ByteArray): ByteArray

    /** Public key in Android's format, Base64 text followed by " label" and a NUL, ready to send as AUTH_RSAPUBLICKEY. */
    fun publicKeyPayload(): ByteArray
}

class RsaAdbKey(private val keyPair: KeyPair, private val label: String = "otg-fastboot-flasher@android") : AdbKeyProvider {
    init {
        val pub = keyPair.public as? RSAPublicKey ?: throw IllegalArgumentException("Not an RSA key")
        require(pub.modulus.bitLength() in 2041..2048) { "ADB requires a 2048-bit RSA key" }
    }

    override fun signToken(token: ByteArray): ByteArray {
        require(token.size == 20) { "ADB tokens are 20 bytes" }
        val sig = Signature.getInstance("NONEwithRSA")
        sig.initSign(keyPair.private)
        sig.update(SHA1_DIGEST_INFO_PREFIX)
        sig.update(token)
        return sig.sign()
    }

    override fun publicKeyPayload(): ByteArray {
        val blob = androidPublicKeyBlob(keyPair.public as RSAPublicKey)
        return (Base64.getEncoder().encodeToString(blob) + " " + label).toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
    }

    fun encodedPrivate(): ByteArray = keyPair.private.encoded
    fun encodedPublic(): ByteArray = keyPair.public.encoded

    companion object {
        /** DER prefix of DigestInfo for SHA-1. */
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )
        private const val WORDS = 64 // 2048 bits

        fun generate(label: String = "otg-fastboot-flasher@android"): RsaAdbKey {
            val g = KeyPairGenerator.getInstance("RSA")
            g.initialize(2048)
            return RsaAdbKey(g.generateKeyPair(), label)
        }

        fun fromEncoded(pkcs8: ByteArray, x509: ByteArray, label: String = "otg-fastboot-flasher@android"): RsaAdbKey {
            val kf = KeyFactory.getInstance("RSA")
            return RsaAdbKey(KeyPair(kf.generatePublic(X509EncodedKeySpec(x509)), kf.generatePrivate(PKCS8EncodedKeySpec(pkcs8))), label)
        }

        /** struct RSAPublicKey { u32 words; u32 n0inv; u32 n[64]; u32 rr[64]; u32 exponent; } little-endian (524 bytes). */
        fun androidPublicKeyBlob(pub: RSAPublicKey): ByteArray {
            val n = pub.modulus
            val two32 = BigInteger.ONE.shiftLeft(32)
            val n0inv = two32.subtract(n.mod(two32).modInverse(two32)).toLong() and 0xFFFF_FFFFL
            val rr = BigInteger.ONE.shiftLeft(WORDS * 32 * 2).mod(n)
            val out = java.io.ByteArrayOutputStream()
            fun u32(v: Long) { for (i in 0 until 4) out.write(((v ushr (8 * i)) and 0xFF).toInt()) }
            u32(WORDS.toLong())
            u32(n0inv)
            out.write(littleEndian(n, WORDS * 4))
            out.write(littleEndian(rr, WORDS * 4))
            u32(pub.publicExponent.toLong())
            return out.toByteArray()
        }

        private fun littleEndian(v: BigInteger, size: Int): ByteArray {
            val be = v.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
            require(be.size <= size) { "Value does not fit" }
            val out = ByteArray(size)
            for (i in be.indices) out[i] = be[be.size - 1 - i]
            return out
        }
    }
}
