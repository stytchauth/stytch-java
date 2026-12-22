package com.stytch.java.common

import org.jose4j.base64url.Base64Url
import org.jose4j.http.Get
import org.jose4j.http.SimpleGet
import org.jose4j.json.JsonUtil
import org.jose4j.jwk.HttpsJwks
import org.jose4j.jwk.JsonWebKeySet

/**
 * A project's JWKS, including its ML-DSA-44 keys.
 *
 * jose4j ignores AKP keys because it does not support them, so this class reads them from each
 * response that jose4j fetches. They are cached and refreshed together with jose4j's own keys, but
 * jose4j only limits how often it refreshes while it has at least one key of a type it supports.
 */
internal class StytchJwks(
    location: String,
) : HttpsJwks(location) {
    // Raw public keys by kid. They are only decoded further to verify an ML-DSA-44 JWT, so that RS256
    // verification never needs an ML-DSA implementation.
    @Volatile
    private var mldsaKeys: Map<String, ByteArray> = emptyMap()

    init {
        val httpGet = Get()
        setSimpleHttpGet(
            SimpleGet { url ->
                httpGet.get(url).also {
                    // Throws for a response that jose4j is about to reject, which keeps the current keys.
                    JsonWebKeySet(it.body)
                    mldsaKeys = parseMLDSAKeys(it.body)
                }
            },
        )
    }

    fun mldsaKey(kid: String): ByteArray? {
        // Fetches the JWKS if it is not cached or has expired, which updates mldsaKeys.
        getJsonWebKeys()
        return mldsaKeys[kid]
    }

    /** Leaves out malformed keys, so that one of them does not affect the others. */
    private fun parseMLDSAKeys(jwks: String): Map<String, ByteArray> =
        (JsonUtil.parseJson(jwks)["keys"] as List<*>)
            .filterIsInstance<Map<*, *>>()
            .filter { it["kty"] == "AKP" && it["alg"] == MLDSA44.ALGORITHM }
            .mapNotNull { jwk ->
                val kid = jwk["kid"] as? String ?: return@mapNotNull null
                val pub = jwk["pub"] as? String ?: return@mapNotNull null
                kid to Base64Url.decode(pub)
            }.filter { (_, publicKey) -> publicKey.size == MLDSA44.PUBLIC_KEY_BYTES }
            .toMap()
}
