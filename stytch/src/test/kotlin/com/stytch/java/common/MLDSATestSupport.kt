package com.stytch.java.common

import com.stytch.java.consumer.StytchClient
import com.stytch.java.consumer.models.m2m.AuthenticateTokenRequest
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.jose4j.base64url.Base64Url
import org.jose4j.json.JsonUtil
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/** Keys and tokens signed by filippo.io/mldsa, an implementation that the SDK does not use. */
@Suppress("UNCHECKED_CAST")
internal object MLDSAFixtures {
    private val json: Map<String, Any> =
        JsonUtil.parseJson(MLDSAFixtures::class.java.getResource("/mldsa44_fixtures.json")!!.readText())
    private val privateKeys = json["private_keys"] as Map<String, String>
    private val bouncyCastle = BouncyCastleProvider()

    val projectId = json["project_id"] as String
    val jwks = (json["jwks"] as Map<String, Any>)["keys"] as List<Map<String, Any>>
    val rsaJwk = jwks.first { it["kty"] == "RSA" }
    val akpJwk = jwks.first { it["kty"] == "AKP" && it["pub"] != "" }

    // PKCS#8 wrapper for a 32-byte ML-DSA-44 seed.
    private val pkcs8SeedPrefix =
        byteArrayOf(
            0x30,
            0x34,
            0x02,
            0x01,
            0x00,
            0x30,
            0x0b,
            0x06,
            0x09,
            0x60,
            0x86.toByte(),
            0x48,
            0x01,
            0x65,
            0x03,
            0x04,
            0x03,
            0x11,
            0x04,
            0x22,
            0x80.toByte(),
            0x20,
        )

    private val rsaPrivateKey: PrivateKey =
        KeyFactory.getInstance("RSA").generatePrivate(
            PKCS8EncodedKeySpec(
                Base64.getMimeDecoder().decode(privateKeys.getValue("rsa_pkcs8_pem").replace(Regex("-----[A-Z ]+-----"), "")),
            ),
        )
    private val mldsaPrivateKey: PrivateKey =
        KeyFactory.getInstance("ML-DSA-44", bouncyCastle).generatePrivate(
            PKCS8EncodedKeySpec(pkcs8SeedPrefix + Base64Url.decode(privateKeys.getValue("mldsa44_seed_b64url"))),
        )

    fun token(name: String): String = ((json["tokens"] as Map<String, Any>)[name] as Map<String, String>).getValue("token")

    fun claims(overrides: Map<String, Any?> = emptyMap()): Map<String, Any?> {
        val now = Instant.now().epochSecond
        return mapOf(
            "sub" to "m2m-client-test",
            "scope" to "read:users",
            "iat" to now,
            "nbf" to now,
            "exp" to now + 300,
            "iss" to "stytch.com/$projectId",
            "aud" to listOf(projectId),
        ) + overrides
    }

    fun sessionClaims(overrides: Map<String, Any?> = emptyMap()): Map<String, Any?> {
        val now = Instant.now()
        val session =
            mapOf(
                "id" to "session-id",
                "started_at" to now.toString(),
                "last_accessed_at" to now.toString(),
                "expires_at" to now.plusSeconds(300).toString(),
                "attributes" to mapOf("user_agent" to "", "ip_address" to ""),
                "authentication_factors" to emptyList<Any>(),
            )
        return claims(mapOf("https://stytch.com/session" to session) + overrides)
    }

    fun sign(
        claims: Map<String, Any?>,
        alg: String,
        header: Map<String, Any?> = emptyMap(),
    ): String {
        val jwk = if (alg == "ML-DSA-44") akpJwk else rsaJwk
        val fullHeader = mapOf("alg" to alg, "kid" to jwk["kid"], "typ" to "JWT") + header
        val signingInput = "${encode(fullHeader)}.${encode(claims)}"
        val (signer, key) =
            when (alg) {
                "ML-DSA-44" -> Signature.getInstance("ML-DSA-44", bouncyCastle) to mldsaPrivateKey
                "RS256" -> Signature.getInstance("SHA256withRSA") to rsaPrivateKey
                "RS384" -> Signature.getInstance("SHA384withRSA") to rsaPrivateKey
                else -> error("no test signer for $alg")
            }
        signer.initSign(key)
        signer.update(signingInput.toByteArray())
        return "$signingInput.${Base64Url.encode(signer.sign())}"
    }

    fun encode(json: Map<String, Any?>): String = Base64Url.encode(JsonUtil.toJson(json).toByteArray())
}

/** Serves a JWKS on every path, and counts how often it is fetched. */
internal class JwksServer(
    @Volatile var keys: List<Map<String, Any>> = MLDSAFixtures.jwks,
) : AutoCloseable {
    /** Replaces the whole response body when it is set. */
    @Volatile var body: String? = null
    private val requests = AtomicInteger()
    private val server =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requests.incrementAndGet()
                        return MockResponse()
                            .setHeader("cache-control", "public, max-age=900")
                            .setBody(body ?: JsonUtil.toJson(mapOf("keys" to keys)))
                    }
                }
            start()
        }

    val url: String = server.url("").toString().trimEnd('/')
    val fetches: Int get() = requests.get()

    override fun close() {
        server.shutdown()
    }
}

/** Calls a public method and returns its result as text, so that it can run in another class loader. */
internal class AuthenticateToken : (String, String, String) -> String {
    override fun invoke(
        projectId: String,
        apiBaseUrl: String,
        jwt: String,
    ): String =
        StytchClient(projectId, "secret", OptionalClientConfig(apiBaseUrl = apiBaseUrl)).use {
            runBlocking { it.m2m.authenticateToken(AuthenticateTokenRequest(jwt)) }.toString()
        }
}

/** Loads its own copy of the SDK, which cannot find Bouncy Castle. */
internal class WithoutBouncyCastle : ClassLoader(WithoutBouncyCastle::class.java.classLoader) {
    override fun loadClass(
        name: String,
        resolve: Boolean,
    ): Class<*> {
        if (name.startsWith("org.bouncycastle.")) throw ClassNotFoundException(name)
        if (!name.startsWith("com.stytch.")) return super.loadClass(name, resolve)
        return synchronized(getClassLoadingLock(name)) {
            findLoadedClass(name) ?: run {
                val stream = parent.getResourceAsStream(name.replace('.', '/') + ".class") ?: throw ClassNotFoundException(name)
                val bytes = stream.use { it.readBytes() }
                defineClass(name, bytes, 0, bytes.size)
            }
        }
    }
}
