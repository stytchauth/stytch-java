package com.stytch.java.common

import org.jose4j.base64url.Base64Url
import org.jose4j.http.Get
import org.jose4j.http.SimpleGet
import org.jose4j.json.JsonUtil
import org.jose4j.jwk.HttpsJwks
import org.jose4j.jwk.JsonWebKey

/**
 * A project's JWKS, including its ML-DSA-44 keys.
 *
 * jose4j ignores AKP keys because it does not support them, so this class reads them from each
 * response that jose4j fetches. Caching and refreshing work the same way for every key type.
 */
internal class StytchJwks(
    location: String,
) : HttpsJwks(location) {
    @Volatile
    private var mldsaKeys: List<MLDSAJsonWebKey> = emptyList()

    init {
        val httpGet = Get()
        setSimpleHttpGet(
            SimpleGet { url ->
                httpGet.get(url).also { mldsaKeys = parseMLDSAKeys(it.body) }
            },
        )
    }

    override fun getJsonWebKeys(): List<JsonWebKey> {
        // This call can fetch the JWKS, which updates mldsaKeys.
        val supportedByJose4j = super.getJsonWebKeys()
        return supportedByJose4j + mldsaKeys
    }

    private fun parseMLDSAKeys(jwks: String): List<MLDSAJsonWebKey> {
        val keys = JsonUtil.parseJson(jwks)["keys"] as? List<*> ?: return emptyList()
        return keys.filterIsInstance<Map<String, Any?>>().mapNotNull {
            try {
                if (it["kty"] == MLDSAJsonWebKey.KEY_TYPE && it["alg"] == MLDSA44.ALGORITHM) MLDSAJsonWebKey(it) else null
            } catch (_: Exception) {
                // One unusable key must not affect the others. The API serves an empty "pub" to projects
                // that do not use post-quantum signing.
                null
            }
        }
    }
}

/** An ML-DSA-44 public key in the AKP ("Algorithm Key Pair") format from RFC 9964. */
internal class MLDSAJsonWebKey(
    params: Map<String, Any?>,
) : JsonWebKey(params) {
    companion object {
        const val KEY_TYPE = "AKP"
    }

    init {
        key = MLDSA44.publicKey(Base64Url.decode(getStringRequired(params, "pub")))
    }

    override fun getKeyType(): String = KEY_TYPE

    // "pub" is already in otherParameters, which JsonWebKey writes out itself.
    override fun fillTypeSpecificParams(
        params: MutableMap<String, Any>,
        outputLevel: OutputControlLevel,
    ) = Unit

    override fun produceThumbprintHashInput(): String =
        """{"alg":"$algorithm","kty":"$KEY_TYPE","pub":"${getOtherParameterValue("pub", String::class.java)}"}"""
}
