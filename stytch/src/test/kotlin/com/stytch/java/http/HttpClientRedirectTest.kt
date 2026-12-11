package com.stytch.java.http

import com.stytch.java.common.StytchResult
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class HttpClientRedirectTest {
    private lateinit var stytchServer: MockWebServer
    private lateinit var otherServer: MockWebServer
    private lateinit var httpClient: HttpClient

    private val credentials = Credentials.basic("project-test-123", "secret-test-456")
    private val memberHeaders =
        mapOf(
            "X-Stytch-Member-Session" to "session-token",
            "X-Stytch-Member-SessionJWT" to "session-jwt",
        )

    @Before
    fun before() {
        stytchServer = MockWebServer().apply { start() }
        otherServer = MockWebServer().apply { start() }
        httpClient =
            HttpClient(
                baseUrl = stytchServer.url("").toString().trimEnd('/'),
                projectId = "project-test-123",
                secret = "secret-test-456",
            )
    }

    @After
    fun after() {
        httpClient.close()
        stytchServer.shutdown()
        otherServer.shutdown()
    }

    private fun redirectTo(location: String) = MockResponse().setResponseCode(307).setHeader("Location", location)

    private fun ok() = MockResponse().setResponseCode(200).setBody("{}")

    @Test
    fun `sends credentials to the configured host`() {
        stytchServer.enqueue(ok())

        val result = runBlocking { httpClient.post<Any>("/v1/test", "{}", memberHeaders) }

        assertTrue(result is StytchResult.Success)
        val request = stytchServer.takeRequest()
        assertEquals(credentials, request.getHeader("Authorization"))
        assertEquals("session-token", request.getHeader("X-Stytch-Member-Session"))
        assertEquals("session-jwt", request.getHeader("X-Stytch-Member-SessionJWT"))
        assertEquals("application/json", request.getHeader("Content-Type"))
    }

    @Test
    fun `keeps credentials on a redirect to the same host`() {
        stytchServer.enqueue(redirectTo(stytchServer.url("/v1/moved").toString()))
        stytchServer.enqueue(ok())

        val result = runBlocking { httpClient.post<Any>("/v1/test", "{}", memberHeaders) }

        assertTrue(result is StytchResult.Success)
        stytchServer.takeRequest()
        val redirected = stytchServer.takeRequest()
        assertEquals("/v1/moved", redirected.path)
        assertEquals(credentials, redirected.getHeader("Authorization"))
        assertEquals("session-jwt", redirected.getHeader("X-Stytch-Member-SessionJWT"))
    }

    @Test
    fun `does not send credentials on a redirect to another host`() {
        stytchServer.enqueue(redirectTo(otherServer.url("/elsewhere").toString()))
        otherServer.enqueue(ok())

        val result = runBlocking { httpClient.post<Any>("/v1/test", "{}", memberHeaders) }

        assertTrue(result is StytchResult.Success)
        assertEquals(credentials, stytchServer.takeRequest().getHeader("Authorization"))
        val redirected = otherServer.takeRequest()
        assertEquals("/elsewhere", redirected.path)
        assertNull(redirected.getHeader("Authorization"))
        assertNull(redirected.getHeader("X-Stytch-Member-Session"))
        assertNull(redirected.getHeader("X-Stytch-Member-SessionJWT"))
    }

    @Test
    fun `does not send credentials on a GET redirect to another host`() {
        stytchServer.enqueue(redirectTo(otherServer.url("/elsewhere").toString()))
        otherServer.enqueue(ok())

        val result = runBlocking { httpClient.get<Any>("/v1/test", headers = memberHeaders) }

        assertTrue(result is StytchResult.Success)
        val redirected = otherServer.takeRequest()
        assertNull(redirected.getHeader("Authorization"))
        assertNull(redirected.getHeader("X-Stytch-Member-SessionJWT"))
    }
}
