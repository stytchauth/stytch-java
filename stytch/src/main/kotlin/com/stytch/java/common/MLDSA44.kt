package com.stytch.java.common

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.NoSuchAlgorithmException
import java.security.Provider
import java.security.PublicKey
import java.security.Security
import java.security.Signature
import java.security.SignatureException
import java.security.spec.X509EncodedKeySpec

/** ML-DSA-44 signature verification (pure mode, empty context), as used by JWS in RFC 9964. */
internal object MLDSA44 {
    const val ALGORITHM = "ML-DSA-44"
    const val PUBLIC_KEY_BYTES = 1312

    // SubjectPublicKeyInfo header for an ML-DSA-44 key (OID 2.16.840.1.101.3.4.3.17) with a 1312-byte BIT STRING.
    private val spkiPrefix =
        intArrayOf(
            0x30,
            0x82,
            0x05,
            0x32,
            0x30,
            0x0b,
            0x06,
            0x09,
            0x60,
            0x86,
            0x48,
            0x01,
            0x65,
            0x03,
            0x04,
            0x03,
            0x11,
            0x03,
            0x82,
            0x05,
            0x21,
            0x00,
        ).map { it.toByte() }.toByteArray()

    // Java 24 and later include ML-DSA. Older versions use Bouncy Castle, which is passed to each call
    // instead of being registered, so that the SDK does not change the application's list of providers.
    private val provider: Provider by lazy {
        Security.getProviders(mapOf("KeyFactory.$ALGORITHM" to "", "Signature.$ALGORITHM" to ""))?.firstOrNull()
            ?: BouncyCastle.newProvider()
    }

    // Kept apart so that a missing Bouncy Castle only fails when it is needed, and not when MLDSA44 is loaded.
    private object BouncyCastle {
        fun newProvider(): Provider = BouncyCastleProvider()
    }

    fun publicKey(rawKey: ByteArray): PublicKey {
        val keyFactory = requireMLDSA { KeyFactory.getInstance(ALGORITHM, provider) }
        return keyFactory.generatePublic(X509EncodedKeySpec(spkiPrefix + rawKey))
    }

    fun verify(
        rawPublicKey: ByteArray,
        data: ByteArray,
        signature: ByteArray,
    ): Boolean {
        val verifier = requireMLDSA { Signature.getInstance(ALGORITHM, provider) }
        verifier.initVerify(publicKey(rawPublicKey))
        verifier.update(data)
        return try {
            verifier.verify(signature)
        } catch (_: SignatureException) {
            // Some providers throw for a signature of the wrong length, and others return false.
            false
        }
    }

    /** Explains what to fix when Bouncy Castle is needed but is missing, or is too old to support ML-DSA. */
    private fun <T> requireMLDSA(getInstance: () -> T): T =
        try {
            getInstance()
        } catch (e: LinkageError) {
            throw missingMLDSA(e)
        } catch (e: NoSuchAlgorithmException) {
            throw missingMLDSA(e)
        }

    private fun missingMLDSA(cause: Throwable) =
        GeneralSecurityException(
            "$ALGORITHM needs Java 24 or later, or Bouncy Castle (org.bouncycastle:bcprov-jdk18on) 1.87 or later",
            cause,
        )
}
