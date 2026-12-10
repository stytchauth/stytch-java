package com.stytch.java.http

import com.stytch.java.b2b.api.organizationsmembers.MembersImpl
import com.stytch.java.common.JwksCache
import com.stytch.java.consumer.api.users.UsersImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ExecutionException
import com.stytch.java.b2b.models.organizationsmembers.DeleteRequest as MemberDeleteRequest
import com.stytch.java.consumer.models.users.DeleteRequest as UserDeleteRequest
import com.stytch.java.consumer.models.users.GetRequest as UserGetRequest

internal class RequestPathTest {
    private lateinit var server: MockWebServer
    private lateinit var httpClient: HttpClient
    private val scope = CoroutineScope(SupervisorJob())

    private val rejected =
        listOf(
            "../x",
            "..",
            ".",
            "a/../b",
            "a/./b",
            "%2e%2e/x",
            "%2E%2E",
            "%2e",
            "a%2Fb",
            "a?b=1",
            "a#b",
            "a\\b",
            "a%5Cb",
            "a%3Fb",
            "a%23b",
            "%252e%252e/x",
            "%25252e%25252e/x",
            "%25%32%65%25%32%65/x",
            "a%252Fb",
            "%2525252525252e",
        )

    private val allowed =
        listOf(
            "user-test-123",
            "organization-test-1/members/member-test-2",
            "a.b",
            "...",
            "a%20b",
            "a+b",
            "a@b",
            "a%2Bb",
            "%zz",
            "100%",
        )

    @Before
    fun before() {
        server = MockWebServer().apply { start() }
        httpClient =
            HttpClient(
                baseUrl = server.url("").toString().trimEnd('/'),
                projectId = "project-id",
                secret = "secret",
            )
    }

    @After
    fun after() {
        httpClient.close()
        server.shutdown()
    }

    @Test
    fun `rejects malformed paths`() {
        rejected.forEach { id ->
            assertThrows(id, IllegalArgumentException::class.java) {
                httpClient.buildUrl("/v1/b2b/organizations/$id")
            }
            assertThrows(id, IllegalArgumentException::class.java) {
                httpClient.buildUrl("/v1/b2b/organizations/$id/members", mapOf("a" to "b"))
            }
        }
    }

    @Test
    fun `allows well-formed paths`() {
        allowed.forEach { id ->
            httpClient.buildUrl("/v1/b2b/organizations/$id")
        }
    }

    @Test
    fun `query parameters are not validated as path`() {
        val url = httpClient.buildUrl("/v1/users/user-test-123", mapOf("a" to "../b?c#d"))
        assertEquals("/v1/users/user-test-123", url.encodedPath)
        assertEquals("../b?c#d", url.queryParameter("a"))
    }

    @Test
    fun `generated endpoints send nothing for malformed IDs`() {
        val users = UsersImpl(httpClient, scope)
        val members = MembersImpl(httpClient, scope)
        listOf("..", "../../b2b/organizations/victim", "%2e%2e", "a?b").forEach { id ->
            assertThrows(id, IllegalArgumentException::class.java) {
                runBlocking { users.delete(UserDeleteRequest(userId = id)) }
            }
            assertThrows(id, IllegalArgumentException::class.java) {
                runBlocking { users.get(UserGetRequest(userId = id)) }
            }
            assertThrows(id, IllegalArgumentException::class.java) {
                runBlocking {
                    members.delete(MemberDeleteRequest(organizationId = "organization-test-1", memberId = id), null)
                }
            }
        }
        val future = users.deleteCompletable(UserDeleteRequest(userId = ".."))
        val error = assertThrows(ExecutionException::class.java) { future.get() }
        assertTrue(error.cause is IllegalArgumentException)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `generated endpoints send well-formed IDs`() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            UsersImpl(httpClient, scope).delete(UserDeleteRequest(userId = "user-test-a.b"))
            assertEquals("/v1/users/user-test-a.b", server.takeRequest().path)
        }

    @Test
    fun `generated endpoints percent-encode path parameters`() =
        runTest {
            val users = UsersImpl(httpClient, scope)
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            users.delete(UserDeleteRequest(userId = "a b+c@d\"e'f<g>h&i~j"))
            assertEquals("/v1/users/a%20b%2Bc%40d%22e%27f%3Cg%3Eh%26i~j", server.takeRequest().path)

            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            users.get(UserGetRequest(userId = "ü-test"))
            assertEquals("/v1/users/%C3%BC-test", server.takeRequest().requestUrl?.encodedPath)
        }

    @Test
    fun `generated endpoints reject path parameters that span segments`() {
        val members = MembersImpl(httpClient, scope)
        listOf("organization-test-1/members/member-test-2", "", "a\\b").forEach { id ->
            assertThrows(id, IllegalArgumentException::class.java) {
                runBlocking {
                    members.delete(MemberDeleteRequest(organizationId = id, memberId = "member-test-2"), null)
                }
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `jwks location is validated`() {
        JwksCache("https://test.stytch.com/v1/sessions/jwks/project-test-123", scope)
        assertThrows(IllegalArgumentException::class.java) {
            JwksCache("https://test.stytch.com/v1/sessions/jwks/..", scope)
        }
    }
}
