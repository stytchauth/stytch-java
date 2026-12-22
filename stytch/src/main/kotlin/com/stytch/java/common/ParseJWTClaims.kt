package com.stytch.java.common

import org.jose4j.base64url.Base64Url
import org.jose4j.jwa.AlgorithmConstraints.ConstraintType
import org.jose4j.jwk.HttpsJwks
import org.jose4j.jws.AlgorithmIdentifiers
import org.jose4j.jws.JsonWebSignature
import org.jose4j.jwt.JwtClaims
import org.jose4j.jwt.consumer.ErrorCodeValidator
import org.jose4j.jwt.consumer.ErrorCodes
import org.jose4j.jwt.consumer.InvalidJwtException
import org.jose4j.jwt.consumer.InvalidJwtSignatureException
import org.jose4j.jwt.consumer.JwtConsumerBuilder
import org.jose4j.jwt.consumer.JwtContext
import org.jose4j.jwx.HeaderParameterNames
import org.jose4j.jwx.JsonWebStructure
import org.jose4j.keys.resolvers.HttpsJwksVerificationKeyResolver
import org.jose4j.lang.JoseException
import org.jose4j.lang.UnresolvableKeyException
import java.security.PublicKey
import java.util.Date

internal data class ParsedJWTClaims(
    val payload: JwtClaims,
    val customClaims: Map<String, Any?> = emptyMap(),
)

internal val IGNORED_CLAIMS = listOf("aud", "exp", "iat", "iss", "jti", "nbf", "sub")

internal fun parseJWTClaims(
    jwt: String,
    jwtOptions: JwtOptions,
    jwksClient: HttpsJwks,
    options: ParseJWTClaimsOptions,
): ParsedJWTClaims {
    val now = Date().time
    val claimChecks = claimChecks(jwtOptions, options)
    val jwtClaims =
        if (isMLDSA(jwt)) {
            // The claims come from a payload whose signature is already verified, so the consumer only checks claims.
            val verifiedClaims = verifyMLDSASignature(jwt, jwksClient)
            claimChecks
                .setDisableRequireSignature()
                .build()
                .processContext(JwtContext(jwt, verifiedClaims, emptyList()))
            verifiedClaims
        } else {
            claimChecks
                .setJwsAlgorithmConstraints(ConstraintType.PERMIT, AlgorithmIdentifiers.RSA_USING_SHA256)
                .setVerificationKeyResolver(HttpsJwksVerificationKeyResolver(jwksClient))
                .build()
                .processToClaims(jwt)
        }
    if (options.maxTokenAgeSeconds != null) {
        val iat = jwtClaims.issuedAt
        if ((now - iat.valueInMillis) / 1000 >= options.maxTokenAgeSeconds) {
            throw JWTException.JwtTooOld(
                iat = iat.valueInMillis / 1000,
                maxTokenAgeSeconds = options.maxTokenAgeSeconds,
            )
        }
    }
    val customClaims =
        jwtClaims.claimsMap.filterNot {
            IGNORED_CLAIMS.contains(it.key)
        }
    return ParsedJWTClaims(
        payload = jwtClaims,
        customClaims = customClaims,
    )
}

private fun claimChecks(
    jwtOptions: JwtOptions,
    options: ParseJWTClaimsOptions,
): JwtConsumerBuilder =
    JwtConsumerBuilder().apply {
        setRequireExpirationTime()
        setAllowedClockSkewInSeconds(options.leeway)
        setRequireSubject()
        setExpectedAudience(jwtOptions.audience)

        // Handle multiple issuers
        if (jwtOptions.issuers.size > 1) {
            setExpectedIssuers(true, *jwtOptions.issuers.toTypedArray())
        } else {
            setExpectedIssuer(jwtOptions.issuers.first())
        }
    }

/** Reads the unverified header. A token that cannot be read is not ML-DSA-44, and the RS256 path rejects it. */
private fun isMLDSA(jwt: String): Boolean =
    try {
        JsonWebStructure.fromCompactSerialization(jwt).algorithmHeaderValue == MLDSA44.ALGORITHM
    } catch (_: JoseException) {
        false
    }

/**
 * Verifies the signature of an ML-DSA-44 JWT, which jose4j does not support, and returns its claims.
 * The claims are only parsed after the signature is verified.
 */
private fun verifyMLDSASignature(
    jwt: String,
    jwksClient: HttpsJwks,
): JwtClaims {
    val context = JwtContext(jwt, null, emptyList())
    try {
        val jws = JsonWebSignature().apply { compactSerialization = jwt }
        // RFC 7515 requires rejecting critical headers that are not understood, and none are supported here.
        if (jws.headers.getObjectHeaderValue(HeaderParameterNames.CRITICAL) != null) {
            throw JoseException("Critical headers are not supported for ${MLDSA44.ALGORITHM} JWTs")
        }
        val publicKey = findMLDSAKey(jws.keyIdHeaderValue, jwksClient)
        val signingInput = jwt.substringBeforeLast('.').toByteArray(Charsets.US_ASCII)
        val signature = Base64Url.decode(jwt.substringAfterLast('.'))
        if (!MLDSA44.verify(publicKey, signingInput, signature)) {
            throw InvalidJwtSignatureException(jws, context)
        }
        return JwtClaims.parse(jws.unverifiedPayload, context)
    } catch (e: InvalidJwtException) {
        throw e
    } catch (e: Exception) {
        val error = ErrorCodeValidator.Error(ErrorCodes.MISCELLANEOUS, "Unable to verify ${MLDSA44.ALGORITHM} JWT (cause: $e)")
        throw InvalidJwtException("JWT processing failed.", error, e, context)
    }
}

/** Refreshes the JWKS once for an unknown kid, like [HttpsJwksVerificationKeyResolver] does. */
private fun findMLDSAKey(
    kid: String?,
    jwksClient: HttpsJwks,
): PublicKey {
    if (kid == null) {
        throw UnresolvableKeyException("${MLDSA44.ALGORITHM} JWT has no kid header")
    }

    fun find() = jwksClient.jsonWebKeys.firstOrNull { it is MLDSAJsonWebKey && it.keyId == kid }?.key as PublicKey?

    return find()
        ?: jwksClient.refresh().let { find() }
        ?: throw UnresolvableKeyException("Unable to find an ${MLDSA44.ALGORITHM} key for kid $kid in the JWKS at ${jwksClient.location}")
}
