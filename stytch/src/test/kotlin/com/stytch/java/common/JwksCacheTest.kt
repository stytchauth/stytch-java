package com.stytch.java.common

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.jose4j.jwk.HttpsJwks
import org.jose4j.jwk.JsonWebKeySet
import org.jose4j.jwk.RsaJwkGenerator
import org.jose4j.jws.AlgorithmIdentifiers
import org.jose4j.jws.JsonWebSignature
import org.jose4j.keys.resolvers.HttpsJwksVerificationKeyResolver
import org.jose4j.lang.UnresolvableKeyException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class JwksCacheTest {
    private val testCaches = mutableListOf<JwksCache>()
    private val testScopes = mutableListOf<CoroutineScope>()
    private val rsaKey by lazy { RsaJwkGenerator.generateJwk(2048).apply { keyId = "k1" } }
    private val server =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse()
                            .setHeader("cache-control", "public, max-age=900")
                            .setBody(JsonWebKeySet(rsaKey).toJson())
                }
        }

    @After
    fun cleanup() {
        testCaches.forEach { it.cancelBackgroundRefresh() }
        testScopes.forEach { it.cancel() }
        server.shutdown()
    }

    @Test
    fun `creates HttpsJwks instance with correct location`() {
        val location = "https://test.stytch.com/v1/sessions/jwks/project-test-123"
        val scope = CoroutineScope(SupervisorJob())
        testScopes.add(scope)

        val cache = JwksCache(location, scope)
        testCaches.add(cache)
        val httpsJwks = cache.getHttpsJwks()

        assertNotNull(httpsJwks)
        // Verify the location is set correctly
        assertEquals(location, httpsJwks.location)
    }

    @Test
    fun `creates HttpsJwks instance for consumer endpoints`() {
        val location = "https://test.stytch.com/v1/sessions/jwks/project-test-123"
        val scope = CoroutineScope(SupervisorJob())
        testScopes.add(scope)

        val cache = JwksCache(location, scope)
        testCaches.add(cache)
        val httpsJwks = cache.getHttpsJwks()

        assertNotNull(httpsJwks)
        assertEquals(location, httpsJwks.location)
    }

    @Test
    fun `creates HttpsJwks instance for B2B endpoints`() {
        val location = "https://test.stytch.com/v1/b2b/sessions/jwks/project-test-456"
        val scope = CoroutineScope(SupervisorJob())
        testScopes.add(scope)

        val cache = JwksCache(location, scope)
        testCaches.add(cache)
        val httpsJwks = cache.getHttpsJwks()

        assertNotNull(httpsJwks)
        assertEquals(location, httpsJwks.location)
    }

    @Test
    fun `creates separate instances for different locations`() {
        val location1 = "https://test.stytch.com/v1/sessions/jwks/project-test-123"
        val location2 = "https://test.stytch.com/v1/b2b/sessions/jwks/project-test-456"
        val scope = CoroutineScope(SupervisorJob())
        testScopes.add(scope)

        val cache1 = JwksCache(location1, scope)
        val cache2 = JwksCache(location2, scope)
        testCaches.add(cache1)
        testCaches.add(cache2)

        val httpsJwks1 = cache1.getHttpsJwks()
        val httpsJwks2 = cache2.getHttpsJwks()

        assertNotNull(httpsJwks1)
        assertNotNull(httpsJwks2)
        assertNotSame(httpsJwks1, httpsJwks2)
        assertEquals(location1, httpsJwks1.location)
        assertEquals(location2, httpsJwks2.location)
    }

    @Test
    fun `getHttpsJwks returns same instance on multiple calls`() {
        val location = "https://test.stytch.com/v1/sessions/jwks/project-test-123"
        val scope = CoroutineScope(SupervisorJob())
        testScopes.add(scope)

        val cache = JwksCache(location, scope)
        testCaches.add(cache)

        val httpsJwks1 = cache.getHttpsJwks()
        val httpsJwks2 = cache.getHttpsJwks()

        // Should return the same instance
        assertEquals(httpsJwks1, httpsJwks2)
    }

    @Test
    fun `an unknown kid refetches the JWKS at most once every 30 seconds`() {
        val scope = CoroutineScope(SupervisorJob())
        testScopes.add(scope)
        val httpsJwks = JwksCache(server.url("/jwks").toString(), scope).also { testCaches.add(it) }.getHttpsJwks()

        repeat(3) { resolveUnknownKid(httpsJwks) }
        assertEquals(1, server.requestCount)

        setCacheAge(httpsJwks, seconds = 25)
        repeat(3) { resolveUnknownKid(httpsJwks) }
        assertEquals(1, server.requestCount)

        setCacheAge(httpsJwks, seconds = 31)
        repeat(3) { resolveUnknownKid(httpsJwks) }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `the background refresh refetches the JWKS every 10 minutes`() =
        runTest {
            val cache = JwksCache(server.url("/jwks").toString(), backgroundScope).also { testCaches.add(it) }
            val httpsJwks = cache.getHttpsJwks()
            httpsJwks.jsonWebKeys
            assertEquals(1, server.requestCount)

            repeat(2) { refreshes ->
                setCacheAge(httpsJwks, seconds = 600)
                advanceTimeBy(599_999)
                assertEquals(refreshes + 1, server.requestCount)
                advanceTimeBy(2)
                assertEquals(refreshes + 2, server.requestCount)
            }
        }

    private fun resolveUnknownKid(httpsJwks: HttpsJwks) {
        val jws =
            JsonWebSignature().apply {
                algorithmHeaderValue = AlgorithmIdentifiers.RSA_USING_SHA256
                keyIdHeaderValue = "unknown"
            }
        assertThrows(UnresolvableKeyException::class.java) {
            HttpsJwksVerificationKeyResolver(httpsJwks).resolveKey(jws, emptyList())
        }
    }

    // jose4j reads the system clock directly, so tests change the time of the last fetch instead of waiting.
    private fun setCacheAge(
        httpsJwks: HttpsJwks,
        seconds: Long,
    ) {
        val cache = HttpsJwks::class.java.getDeclaredField("cache").apply { isAccessible = true }.get(httpsJwks)
        cache.javaClass
            .getDeclaredField("created")
            .apply { isAccessible = true }
            .setLong(cache, System.currentTimeMillis() - seconds * 1000)
    }
}
