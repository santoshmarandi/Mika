package com.wangzan101.mika.core.model

import com.wangzan101.mika.core.model.oauth.AccountSession
import com.wangzan101.mika.core.model.oauth.AccountSignInException
import com.wangzan101.mika.core.model.oauth.AccountSignInFailure
import com.wangzan101.mika.core.model.oauth.AntigravityAuth
import com.wangzan101.mika.core.model.oauth.OauthTokenResult
import com.wangzan101.mika.core.model.oauth.signInWithAntigravity
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AntigravityAuthAndModelTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { server.shutdown() }

    private fun jsonBody(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Test fun signInExchangesCodeLoadsProjectAndRefreshesToken() = runBlocking {
        val requests = mutableListOf<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return when (request.path) {
                    "/token" -> jsonBody("""{"access_token":"ag-access-1","refresh_token":"ag-refresh-1","expires_in":3600,"scope":"https://www.googleapis.com/auth/cloud-platform"}""")
                    "/userinfo" -> jsonBody("""{"email":"user@example.com"}""")
                    "/v1internal:loadCodeAssist" -> jsonBody("""{"cloudaicompanionProject":{"id":"proj-xyz"}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val base = server.url("/").toString().trimEnd('/')
        val auth = AntigravityAuth(
            http = http,
            authUrl = "$base/auth",
            tokenUrl = "$base/token",
            userInfoUrl = "$base/userinfo",
            apiBase = base,
            now = { 1_000_000L },
        )
        val pages = mutableListOf<AccountSignInException?>()
        var openedUrl = ""
        val session = signInWithAntigravity(
            auth = auth,
            openBrowser = { url ->
                openedUrl = url
                val parsed = url.toHttpUrl()
                val cb = parsed.queryParameter("redirect_uri")!!.toHttpUrl().newBuilder().host("127.0.0.1")
                    .addQueryParameter("code", "auth-code-123")
                    .addQueryParameter("state", parsed.queryParameter("state"))
                    .build()
                Thread { http.newCall(Request.Builder().url(cb).build()).execute().close() }.start()
            },
            page = { err -> pages += err; "<html>ok</html>" },
        )

        assertTrue(openedUrl.contains("code_challenge_method=S256"))
        assertTrue(openedUrl.contains("redirect_uri="))
        assertEquals(listOf<AccountSignInException?>(null), pages)
        assertEquals(AntigravityAuth.PROVIDER, session.provider)
        assertEquals("proj-xyz", session.accountId)
        assertEquals("user@example.com", session.label)
        assertEquals("ag-access-1", session.accessToken)
        assertEquals("ag-refresh-1", session.refreshToken)
        assertEquals(1_000_000L + 3_600_000L, session.expiresAtMs)

        // Verify refresh flow
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/token" -> jsonBody("""{"access_token":"ag-access-2","expires_in":1800}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val refreshed = auth.refresh(session)
        assertTrue(refreshed is OauthTokenResult.Ok)
        val tokens = (refreshed as OauthTokenResult.Ok).tokens
        assertEquals("ag-access-2", tokens.accessToken)
        assertEquals(1800L, tokens.expiresInSec)
    }

    @Test fun deniedCallbackThrowsAccountSignInDenied() = runBlocking {
        val base = server.url("/").toString().trimEnd('/')
        val auth = AntigravityAuth(http, authUrl = "$base/auth", tokenUrl = "$base/token", userInfoUrl = "$base/userinfo", apiBase = base)
        var failure: AccountSignInFailure? = null
        try {
            signInWithAntigravity(
                auth = auth,
                openBrowser = { url ->
                    val parsed = url.toHttpUrl()
                    val cb = parsed.queryParameter("redirect_uri")!!.toHttpUrl().newBuilder().host("127.0.0.1")
                        .addQueryParameter("error", "access_denied")
                        .build()
                    Thread { http.newCall(Request.Builder().url(cb).build()).execute().close() }.start()
                },
                page = { err -> err?.reason?.name ?: "ok" },
            )
        } catch (e: AccountSignInException) {
            failure = e.reason
        }
        assertEquals(AccountSignInFailure.Denied, failure)
    }

    @Test fun catalogParsesAvailableModelsAndOrdersByAgentSorts() = runTest {
        server.enqueue(jsonBody("""
            {
              "models": {
                "gemini-3-flash": {"displayName": "Gemini 3 Flash", "maxTokens": 1048576, "supportsImages": true, "supportsThinking": true},
                "claude-sonnet-4-6": {"displayName": "Claude Sonnet 4.6", "maxTokens": 200000, "supportsImages": true, "supportsThinking": false},
                "disabled-model": {"displayName": "Disabled", "disabled": true},
                "gemini-3-pro-image": {"displayName": "Imagen", "supportsImages": true}
              },
              "agentModelSorts": [
                {"groups": [{"modelIds": ["claude-sonnet-4-6", "gemini-3-flash"]}]}
              ]
            }
        """.trimIndent()))
        val catalog = ModelCatalog(http)
        val result = catalog.antigravity(server.url("/").toString().trimEnd('/'), "tok-1", "proj-1")
        assertTrue(result is ModelListResult.Ok)
        val models = (result as ModelListResult.Ok).models
        assertEquals(listOf("claude-sonnet-4-6", "gemini-3-flash", "gemini-3-pro-image"), models.map { it.id })
        assertEquals(true, models[0].toolCalls)
        assertEquals(true, models[0].vision)
        assertEquals(200000, models[0].contextTokens)
        assertEquals(false, models[2].toolCalls)
        assertEquals(false, models[2].chat)
        val req = server.takeRequest()
        assertEquals("/v1internal:fetchAvailableModels", req.path)
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
        assertTrue(req.getHeader("User-Agent")!!.startsWith("antigravity/hub/"))
        assertTrue(req.body.readUtf8().contains("\"project\":\"proj-1\""))
    }

    @Test fun antigravityModelWrapsRequestUnwrapsResponseAndRetriesOn401() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"expired"}}"""))
        server.enqueue(jsonBody("""
            {
              "response": {
                "candidates": [{
                  "content": {
                    "role": "model",
                    "parts": [
                      {"thought": true, "text": "thinking..."},
                      {"functionCall": {"id": "toolu_1", "name": "ping", "args": {"_placeholder": true}}, "thoughtSignature": "sig-abc"}
                    ]
                  },
                  "finishReason": "OTHER"
                }],
                "usageMetadata": {"promptTokenCount": 12, "candidatesTokenCount": 8, "thoughtsTokenCount": 3}
              }
            }
        """.trimIndent()))

        var freshCalls = 0
        val token = object : BearerToken {
            override val refreshable: Boolean = true
            override suspend fun get(fresh: Boolean): String {
                if (fresh) freshCalls++
                return if (fresh) "tok-fresh" else "tok-stale"
            }
        }
        val model = AntigravityModel(
            baseUrl = server.url("/").toString().trimEnd('/'),
            token = token,
            projectId = "proj-1",
            model = "claude-sonnet-4-6",
            capabilities = Capabilities(toolCalls = true, vision = true, contextTokens = 200_000, reasoning = false),
            http = http,
        )
        val reply = model.complete(
            system = "Be helpful",
            messages = listOf(Message(Role.User, listOf(Part.Text("hi")), Author.Mika)),
            tools = listOf(ToolSpec("ping", "Ping", """{"type":"object","properties":{}}""")),
        )
        assertEquals(1, freshCalls)
        assertEquals(StopReason.ToolUse, reply.stopReason)
        assertEquals(listOf(Part.Thinking("thinking..."), Part.ToolCall("toolu_1", "ping", """{"_placeholder":true}""", "sig-abc")), reply.parts)
        assertEquals(12, reply.usage?.inputTokens)
        assertEquals(11, reply.usage?.outputTokens)

        val firstReq = server.takeRequest()
        assertEquals("Bearer tok-stale", firstReq.getHeader("Authorization"))
        val secondReq = server.takeRequest()
        assertEquals("Bearer tok-fresh", secondReq.getHeader("Authorization"))
        assertEquals("/v1internal:generateContent", secondReq.path)
        val sent = Json.parseToJsonElement(secondReq.body.readUtf8()).jsonObject
        assertEquals("proj-1", sent["project"]!!.jsonPrimitive.content)
        assertEquals("claude-sonnet-4-6", sent["model"]!!.jsonPrimitive.content)
        assertEquals("antigravity", sent["userAgent"]!!.jsonPrimitive.content)
        assertEquals("agent", sent["requestType"]!!.jsonPrimitive.content)
        val inner = sent["request"]!!.jsonObject
        assertEquals(
            "VALIDATED",
            inner["toolConfig"]!!.jsonObject["functionCallingConfig"]!!.jsonObject["mode"]!!.jsonPrimitive.content,
        )
        val params = inner["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray[0].jsonObject["parameters"]!!.jsonObject
        assertTrue(params["properties"]!!.jsonObject.containsKey("_placeholder"))
    }

    @Test fun antigravityStreamingUnwrapsSseFrames() = runTest {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                """
                data: {"response":{"candidates":[{"content":{"role":"model","parts":[{"text":"Hello "}]}}]}}

                data: {"response":{"candidates":[{"content":{"role":"model","parts":[{"text":"world"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":2}}}

                """.trimIndent(),
            ),
        )
        val model = AntigravityModel(
            baseUrl = server.url("/").toString().trimEnd('/'),
            token = BearerToken.fixed("tok-ok"),
            projectId = "proj-1",
            model = "gemini-3-flash",
            capabilities = Capabilities(toolCalls = true, vision = true, contextTokens = 1_000_000, reasoning = true),
            http = http,
        )
        val deltas = mutableListOf<String>()
        val reply = model.completeStreaming(
            system = "sys",
            messages = listOf(Message(Role.User, listOf(Part.Text("hi")), Author.Mika)),
            tools = emptyList(),
            onText = { deltas += it },
        )
        assertEquals(listOf("Hello ", "Hello world"), deltas)
        assertEquals(listOf(Part.Text("Hello world")), reply.parts)
        assertEquals(StopReason.EndTurn, reply.stopReason)
        assertEquals("/v1internal:streamGenerateContent?alt=sse", server.takeRequest().path)
    }
}
