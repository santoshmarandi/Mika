package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.oauth.AccountSession
import com.wangzan101.mika.core.model.oauth.AntigravityAuth
import com.wangzan101.mika.i18n.ChineseTexts
import com.wangzan101.mika.settings.ui.models.AccountProvider
import com.wangzan101.mika.settings.ui.models.ModelSetupViewModel
import com.wangzan101.mika.settings.ui.models.SignInBrowser
import com.wangzan101.mika.settings.ui.models.signInWithAccount
import com.wangzan101.mika.settings.ui.models.signOutAccount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

class AntigravityProviderTest {
    @get:Rule val texts = ChineseTexts()
    @get:Rule val tmp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val caps = Capabilities(toolCalls = true, vision = true, contextTokens = 1_000_000, reasoning = true)
    private val server = MockWebServer().also { it.start() }
    private val http = OkHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() {
        scope.cancel()
        server.shutdown()
    }

    private fun store(
        lister: suspend (ProviderConfig.Kind, String, String?, Map<String, String>) -> ModelListResult = { _, _, _, _ ->
            ModelListResult.Ok(emptyList())
        },
    ): ProviderStore {
        val base = server.url("/").toString().trimEnd('/')
        return ProviderStore(
            tmp.root,
            AesGcmKeyCipher { key },
            modelLister = lister,
            antigravityAuth = AntigravityAuth(http, authUrl = "$base/auth", tokenUrl = "$base/token", userInfoUrl = "$base/userinfo", apiBase = base),
        )
    }

    @Test fun antigravitySessionIsEncryptedAndListingUsesAccessToken() = runTest {
        val calls = mutableListOf<Triple<ProviderConfig.Kind, String, String?>>()
        val s = store { kind, url, token, _ ->
            calls += Triple(kind, url, token)
            ModelListResult.Ok(listOf(ListedModel("gemini-3-flash")))
        }
        val session = AccountSession(
            provider = AntigravityAuth.PROVIDER,
            accountId = "proj-123",
            label = "dev@example.com",
            accessToken = "agy-access-SECRET",
            refreshToken = "agy-refresh-SECRET",
            expiresAtMs = System.currentTimeMillis() + 3_600_000,
            apiBase = AntigravityAuth.API_BASE,
            clientId = AntigravityAuth.CLIENT_ID,
            issuer = AntigravityAuth.ISSUER,
        )
        val p = s.connectAccount(session, listOf(ListedModel("gemini-3-flash")))
        assertEquals(ProviderConfig.Kind.Antigravity, p.kind)
        assertEquals(ProviderStore.ANTIGRAVITY_NAME, p.name)
        assertEquals(AntigravityAuth.API_BASE, p.baseUrl)
        assertFalse(p.canEditBaseUrl)
        assertFalse(p.untested("gemini-3-flash"))
        assertEquals(session, s.accountSession(p.id))
        tmp.root.walk().filter(File::isFile).forEach { f ->
            assertFalse(f.name, f.readText().contains("SECRET"))
        }
        s.listModels(p)
        assertEquals(Triple(ProviderConfig.Kind.Antigravity, AntigravityAuth.API_BASE, "agy-access-SECRET"), calls.single())
        assertTrue(s.use(ModelRole.Main, p.id, "gemini-3-flash", caps))
        s.signOutAccount(p.id)
        assertFalse(s.accountSession(p.id)!!.signedIn)
        assertEquals("dev@example.com", s.accountSession(p.id)!!.label)
    }

    @Test fun signInWithAntigravityConnectsProviderAndPicksMainModel() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/token" -> MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("""{"access_token":"agy-access-SECRET","refresh_token":"agy-refresh-SECRET","expires_in":3600}""")
                "/userinfo" -> MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("""{"email":"agy@example.com"}""")
                "/v1internal:loadCodeAssist" -> MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("""{"cloudaicompanionProject":"proj-agy"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val listCalls = mutableListOf<Pair<String, String?>>()
        val s = store { _, url, token, _ ->
            synchronized(listCalls) { listCalls += url to token }
            ModelListResult.Ok(listOf(ListedModel("claude-sonnet-4-6"), ListedModel("gemini-3-flash")))
        }
        val browser = object : SignInBrowser {
            override fun open(url: String) {
                val u = url.toHttpUrl()
                val cb = u.queryParameter("redirect_uri")!!.toHttpUrl().newBuilder().host("127.0.0.1")
                    .addQueryParameter("code", "agy-code")
                    .addQueryParameter("state", u.queryParameter("state"))
                    .build()
                Thread { http.newCall(Request.Builder().url(cb).build()).execute().close() }.start()
            }
            override fun returnToApp() {}
            override fun page(failure: String?): String = failure ?: "ok"
        }
        val vm = ModelSetupViewModel(s, scope, io = Dispatchers.IO, browser = browser, signIns = ChatGptSignIns(scope))
        vm.signInWithAccount(AccountProvider.Antigravity)
        val ui = withTimeout(15_000) {
            vm.state.first { !it.accountSignIn.running && (it.signedInProvider != null || it.accountSignIn.failure != null) }
        }
        val p = s.antigravityProvider()!!
        assertEquals(p.id, ui.signedInProvider)
        assertTrue(ui.antigravityAccount!!.signedIn)
        assertEquals("agy@example.com", ui.antigravityAccount!!.label)
        assertNotNull(ui.roles.main)
        assertEquals(1, listCalls.size)

        vm.signOutAccount(p.id)
        withTimeout(5_000) { vm.state.first { it.antigravityAccount?.signedIn == false } }
        assertTrue(vm.state.value.signedOut(s.provider(p.id)!!))
    }
}
