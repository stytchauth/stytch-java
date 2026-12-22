package com.stytch.java.common

import com.stytch.java.b2b.StytchB2BClient
import com.stytch.java.common.MLDSAFixtures.claims
import com.stytch.java.common.MLDSAFixtures.sessionClaims
import com.stytch.java.common.MLDSAFixtures.sign
import com.stytch.java.common.MLDSAFixtures.token
import com.stytch.java.consumer.StytchClient
import com.stytch.java.consumer.models.m2m.AuthenticateTokenRequest
import com.stytch.java.consumer.models.m2m.AuthenticateTokenResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.jose4j.base64url.Base64Url
import org.jose4j.jwk.HttpsJwks
import org.jose4j.jwt.consumer.ErrorCodes
import org.jose4j.jwt.consumer.InvalidJwtException
import org.jose4j.jwt.consumer.InvalidJwtSignatureException
import org.jose4j.lang.InvalidAlgorithmException
import org.jose4j.lang.JoseException
import org.jose4j.lang.UnresolvableKeyException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.Security
import java.time.Instant

internal class MLDSAJwtTest {
    private val algorithms = listOf("RS256", "ML-DSA-44")
    private val projectId = MLDSAFixtures.projectId
    private val server = JwksServer()
    private val client = StytchClient(projectId, "secret", OptionalClientConfig(apiBaseUrl = server.url))
    private val b2bClient = StytchB2BClient(projectId, "secret", OptionalClientConfig(apiBaseUrl = server.url))
    private val cacheScope = CoroutineScope(SupervisorJob())

    @After
    fun after() {
        client.close()
        b2bClient.close()
        cacheScope.cancel()
        server.close()
    }

    private fun authenticateToken(
        jwt: String,
        requiredScopes: List<String> = emptyList(),
        maxTokenAgeSeconds: Int? = null,
    ): StytchResult<AuthenticateTokenResponse> =
        runBlocking { client.m2m.authenticateToken(AuthenticateTokenRequest(jwt, requiredScopes, maxTokenAgeSeconds)) }

    private fun assertAccepted(jwt: String) {
        val result = authenticateToken(jwt)
        assertTrue("$result", result is StytchResult.Success)
    }

    private fun rejection(result: StytchResult<*>): Any? {
        assertTrue("$result", result is StytchResult.Error)
        val reason = (result as StytchResult.Error).exception.reason
        return if (reason is JWTException.JwtError) reason.exception else reason
    }

    private fun assertInvalidSignature(jwt: String) {
        val error = rejection(authenticateToken(jwt))
        assertTrue("$error", error is InvalidJwtSignatureException)
    }

    private fun assertNoKeyFound(jwt: String) {
        val error = rejection(authenticateToken(jwt))
        assertTrue("$error", error is InvalidJwtException && error.cause is UnresolvableKeyException)
    }

    private fun assertClaimError(
        errorCode: Int,
        jwt: String,
    ) {
        val error = rejection(authenticateToken(jwt))
        assertTrue("$error", error is InvalidJwtException && error.hasErrorCode(errorCode))
    }

    // Tokens from an independent signer

    @Test
    fun `accepts valid fixture tokens`() {
        assertAccepted(token("valid_mldsa"))
        assertAccepted(token("valid_rs256"))
    }

    @Test
    fun `rejects fixture tokens with bad claims`() {
        assertClaimError(ErrorCodes.EXPIRED, token("expired_mldsa"))
        assertClaimError(ErrorCodes.AUDIENCE_INVALID, token("wrong_aud_mldsa"))
        assertClaimError(ErrorCodes.ISSUER_INVALID, token("wrong_iss_mldsa"))
    }

    @Test
    fun `rejects a fixture token with a tampered signature`() {
        assertInvalidSignature(token("tampered_mldsa"))
    }

    @Test
    fun `rejects fixture tokens whose kid has no usable key`() {
        assertNoKeyFound(token("unknown_kid_mldsa"))
        assertNoKeyFound(token("empty_pub_kid_mldsa"))
    }

    @Test
    fun `rejects fixture tokens whose alg does not match the key type`() {
        assertNoKeyFound(token("mldsa_alg_with_rsa_kid"))
        assertNoKeyFound(token("rs256_alg_with_akp_kid"))
    }

    // Signature checks

    @Test
    fun `rejects a tampered payload`() {
        algorithms.forEach { alg ->
            val (header, _, signature) = sign(claims(), alg).split(".")
            val payload = MLDSAFixtures.encode(claims(mapOf("scope" to "admin")))
            assertInvalidSignature("$header.$payload.$signature")
        }
    }

    @Test
    fun `rejects signatures that are empty or have the wrong length`() {
        val (header, payload, signature) = token("valid_mldsa").split(".")
        val bytes = Base64Url.decode(signature)
        listOf(ByteArray(0), bytes.copyOf(bytes.size - 1), bytes + 0).forEach {
            assertInvalidSignature("$header.$payload.${Base64Url.encode(it)}")
        }
    }

    @Test
    fun `does not report claim problems for a token whose signature is invalid`() {
        val (header, _, signature) = sign(claims(), "ML-DSA-44").split(".")
        val payload = MLDSAFixtures.encode(claims(mapOf("exp" to 1)))
        val error = rejection(authenticateToken("$header.$payload.$signature"))
        assertTrue("$error", error is InvalidJwtSignatureException && !error.hasExpired())
    }

    @Test
    fun `rejects algorithms other than RS256 and ML-DSA-44`() {
        val error = rejection(authenticateToken(sign(claims(), "RS384")))
        assertTrue("$error", error is InvalidJwtException && error.cause is InvalidAlgorithmException)
        val none = MLDSAFixtures.encode(mapOf("alg" to "none", "kid" to MLDSAFixtures.rsaJwk["kid"]))
        assertNoKeyFound("$none.${MLDSAFixtures.encode(claims())}.")
    }

    @Test
    fun `rejects an ML-DSA-44 token without a kid`() {
        assertNoKeyFound(sign(claims(), "ML-DSA-44", mapOf("kid" to null)))
    }

    @Test
    fun `rejects a token with a critical header that is not understood`() {
        algorithms.forEach { alg ->
            val jwt = sign(claims(), alg, mapOf("crit" to listOf("example"), "example" to true))
            val error = rejection(authenticateToken(jwt))
            assertTrue("$error", error is InvalidJwtException && "critical" in "${error.cause?.message}".lowercase())
        }
    }

    @Test
    fun `rejects malformed tokens`() {
        val (header, payload, _) = token("valid_mldsa").split(".")
        listOf("", "a", "a.b.c", header, "$header.$payload", "$header.$payload.a.b.c").forEach {
            val error = rejection(authenticateToken(it))
            assertTrue("$error", error is InvalidJwtException)
        }
    }

    // Claim checks, which are the same for both algorithms

    @Test
    fun `accepts either issuer`() {
        algorithms.forEach { alg ->
            assertAccepted(sign(claims(), alg))
            assertAccepted(sign(claims(mapOf("iss" to server.url)), alg))
        }
    }

    @Test
    fun `rejects bad claims`() {
        val now = Instant.now().epochSecond
        algorithms.forEach { alg ->
            assertClaimError(ErrorCodes.EXPIRED, sign(claims(mapOf("exp" to now - 10)), alg))
            assertClaimError(ErrorCodes.EXPIRATION_MISSING, sign(claims() - "exp", alg))
            assertClaimError(ErrorCodes.NOT_YET_VALID, sign(claims(mapOf("nbf" to now + 60)), alg))
            assertClaimError(ErrorCodes.ISSUER_INVALID, sign(claims(mapOf("iss" to "stytch.com/other")), alg))
            assertClaimError(ErrorCodes.AUDIENCE_INVALID, sign(claims(mapOf("aud" to listOf("other"))), alg))
            assertClaimError(ErrorCodes.SUBJECT_MISSING, sign(claims() - "sub", alg))
        }
    }

    @Test
    fun `applies the maximum token age`() {
        algorithms.forEach { alg ->
            val jwt = sign(claims(mapOf("iat" to Instant.now().epochSecond - 120)), alg)
            assertTrue(authenticateToken(jwt, maxTokenAgeSeconds = 600) is StytchResult.Success)
            assertTrue(rejection(authenticateToken(jwt, maxTokenAgeSeconds = 60)) is JWTException.JwtTooOld)
        }
    }

    @Test
    fun `returns scopes and custom claims and checks required scopes`() {
        algorithms.forEach { alg ->
            val jwt = sign(claims(mapOf("custom" to "value")), alg)
            val result = authenticateToken(jwt, requiredScopes = listOf("read:users"))
            assertTrue("$result", result is StytchResult.Success)
            val response = (result as StytchResult.Success).value
            assertEquals("m2m-client-test", response.clientId)
            assertEquals(listOf("read:users"), response.scopes)
            assertEquals(mapOf("scope" to "read:users", "custom" to "value"), response.customClaims)
            assertTrue(rejection(authenticateToken(jwt, listOf("write:users"))) is JWTException.JwtMissingAction)
        }
    }

    // Every public method that verifies a JWT locally

    @Test
    fun `B2B authenticateToken verifies both algorithms`() {
        algorithms.forEach { alg ->
            val result = runBlocking { b2bClient.m2m.authenticateToken(AuthenticateTokenRequest(sign(claims(), alg))) }
            assertTrue("$result", result is StytchResult.Success)
        }
    }

    @Test
    fun `consumer session methods verify both algorithms without calling the API`() {
        algorithms.forEach { alg ->
            val jwt = sign(sessionClaims(), alg)
            val local = runBlocking { client.sessions.authenticateJwtLocal(jwt, 60) }
            assertTrue("$local", local is StytchResult.Success)
            assertEquals("m2m-client-test", (local as StytchResult.Success).value?.userId)
            val result = runBlocking { client.sessions.authenticateJwt(jwt, 60) }
            assertTrue("$result", result is StytchResult.Success && result.value is JWTSessionResponse)
        }
        assertEquals(1, server.fetches)
    }

    @Test
    fun `B2B session methods verify both algorithms without calling the API`() {
        val organization = mapOf("organization_id" to "organization-id", "slug" to "acme")
        algorithms.forEach { alg ->
            val jwt = sign(sessionClaims(mapOf("https://stytch.com/organization" to organization)), alg)
            val local = runBlocking { b2bClient.sessions.authenticateJwtLocal(jwt, 60) }
            assertTrue("$local", local is StytchResult.Success)
            assertEquals("organization-id", (local as StytchResult.Success).value?.organizationId)
            assertTrue(runBlocking { b2bClient.sessions.authenticateJwt(jwt, 60) } is StytchResult.Success)
        }
        assertEquals(1, server.fetches)
    }

    @Test
    fun `session methods apply leeway to both algorithms`() {
        algorithms.forEach { alg ->
            val jwt = sign(sessionClaims(mapOf("nbf" to Instant.now().epochSecond + 20)), alg)
            rejection(runBlocking { client.sessions.authenticateJwtLocal(jwt, null, leeway = 0) })
            val result = runBlocking { client.sessions.authenticateJwtLocal(jwt, null, leeway = 60) }
            assertTrue("$result", result is StytchResult.Success)
        }
    }

    // JWKS handling

    private fun verify(
        jwks: HttpsJwks,
        jwt: String,
    ) = parseJWTClaims(jwt, JwtOptions(projectId, listOf("stytch.com/$projectId"), "JWT"), jwks, ParseJWTClaimsOptions(leeway = 0))

    private fun jwks(refreshReprieveMillis: Long): HttpsJwks =
        JwksCache("${server.url}/jwks", cacheScope).getHttpsJwks().apply { setRefreshReprieveThreshold(refreshReprieveMillis) }

    @Test
    fun `malformed AKP keys do not affect the other keys`() {
        val kid = "malformed"
        server.keys =
            listOf(
                mapOf("kty" to "AKP"),
                mapOf("kty" to "AKP", "alg" to "ML-DSA-44", "kid" to 5, "pub" to "AAAA"),
                mapOf("kty" to "AKP", "alg" to "ML-DSA-44", "kid" to kid, "pub" to 5),
                mapOf("kty" to "AKP", "alg" to "ML-DSA-44", "kid" to kid, "pub" to "AAAA"),
                mapOf("kty" to "AKP", "alg" to "ML-DSA-44", "kid" to kid, "pub" to "!!!!"),
                mapOf("kty" to "AKP", "alg" to "ML-DSA-65", "kid" to kid, "pub" to MLDSAFixtures.akpJwk.getValue("pub")),
            ) + MLDSAFixtures.jwks
        assertAccepted(token("valid_rs256"))
        assertAccepted(token("valid_mldsa"))
        assertNoKeyFound(sign(claims(), "ML-DSA-44", mapOf("kid" to kid)))
    }

    @Test
    fun `the first call can be for an ML-DSA-44 token`() {
        verify(jwks(refreshReprieveMillis = 60_000), token("valid_mldsa"))
        assertEquals(1, server.fetches)
    }

    @Test
    fun `an invalid JWKS response keeps the current keys`() {
        val jwks = jwks(refreshReprieveMillis = 0)
        verify(jwks, token("valid_rs256"))
        server.body = """{"error":"x"}"""
        assertThrows(JoseException::class.java) { jwks.refresh() }
        verify(jwks, token("valid_rs256"))
        verify(jwks, token("valid_mldsa"))
    }

    @Test
    fun `an unknown kid does not refetch the JWKS while it is fresh`() {
        val jwks = jwks(refreshReprieveMillis = 60_000)
        algorithms.forEach { alg ->
            repeat(3) {
                val error = runCatching { verify(jwks, sign(claims(), alg, mapOf("kid" to "unknown"))) }.exceptionOrNull()
                assertTrue("$error", error is InvalidJwtException && error.cause is UnresolvableKeyException)
            }
        }
        assertEquals(1, server.fetches)
    }

    @Test
    fun `an unknown kid refetches the JWKS once and finds a newly published key`() {
        listOf("RS256" to "RSA", "ML-DSA-44" to "AKP").forEach { (alg, kty) ->
            val jwks = jwks(refreshReprieveMillis = 0)
            server.keys = MLDSAFixtures.jwks.filter { it["kty"] != kty }
            jwks.jsonWebKeys
            val before = server.fetches
            server.keys = MLDSAFixtures.jwks
            verify(jwks, sign(claims(), alg))
            verify(jwks, sign(claims(), alg))
            assertEquals(1, server.fetches - before)
        }
    }

    @Test
    fun `a key that is no longer published stops verifying after a refresh`() {
        val jwks = jwks(refreshReprieveMillis = 0)
        verify(jwks, sign(claims(), "ML-DSA-44"))
        server.keys = listOf(MLDSAFixtures.rsaJwk)
        jwks.refresh()
        val error = runCatching { verify(jwks, sign(claims(), "ML-DSA-44")) }.exceptionOrNull()
        assertTrue("$error", error is InvalidJwtException && error.cause is UnresolvableKeyException)
    }

    @Test
    fun `uses Bouncy Castle only when Java has no ML-DSA`() {
        val key = MLDSA44.publicKey(Base64Url.decode(MLDSAFixtures.akpJwk["pub"] as String))
        val isBouncyCastle = key.javaClass.name.startsWith("org.bouncycastle.")
        assertEquals(Runtime.version().feature() < 24, isBouncyCastle)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `RS256 does not need Bouncy Castle, and ML-DSA-44 explains when it is missing`() {
        val authenticateToken =
            WithoutBouncyCastle()
                .loadClass(AuthenticateToken::class.java.name)
                .getDeclaredConstructor()
                .newInstance() as (String, String, String) -> String

        val rs256 = authenticateToken(projectId, server.url, token("valid_rs256"))
        assertTrue(rs256, rs256.startsWith("Success"))
        val mldsa = authenticateToken(projectId, server.url, token("valid_mldsa"))
        if (Runtime.version().feature() < 24) {
            assertTrue(mldsa, mldsa.startsWith("Error") && "bcprov-jdk18on" in mldsa)
        } else {
            assertTrue(mldsa, mldsa.startsWith("Success"))
        }
    }

    @Test
    fun `does not register Bouncy Castle with the JVM`() {
        assertAccepted(token("valid_mldsa"))
        assertEquals(null, Security.getProvider("BC"))
    }
}
