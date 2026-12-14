package com.wangzan101.mika.core.model.oauth

import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.net.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** 一次 Antigravity OAuth 登录尝试的随机值与本机回调地址。 */
data class AntigravityAttempt(val state: String, val verifier: String, val redirectUri: String) {
    val challenge: String get() = Pkce.challenge(verifier)
}

/**
 * Antigravity (Google Cloud Code Assist) OAuth PKCE 登录与令牌刷新。
 * 浏览器里用 Google 账号授权后回到本机回调，换取访问令牌与刷新令牌，
 * 再调用 `loadCodeAssist` / `onboardUser` 解析或开通托管项目 ID，
 * 随后通过 [com.wangzan101.mika.core.model.AntigravityModel] 调用 Antigravity 统一网关接口。
 */
class AntigravityAuth(
    private val http: OkHttpClient,
    private val authUrl: String = AUTH_URL,
    private val tokenUrl: String = TOKEN_URL,
    private val userInfoUrl: String = USERINFO_URL,
    private val apiBase: String = API_BASE,
    private val clientId: String = CLIENT_ID,
    private val clientSecret: String = CLIENT_SECRET,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun newAttempt(redirectUri: String) = AntigravityAttempt(Pkce.state(), Pkce.verifier(), redirectUri)

    fun authorizeUrl(attempt: AntigravityAttempt): String = authUrl.toHttpUrl().newBuilder()
        .addQueryParameter("client_id", clientId)
        .addQueryParameter("response_type", "code")
        .addQueryParameter("redirect_uri", attempt.redirectUri)
        .addQueryParameter("scope", SCOPES)
        .addQueryParameter("code_challenge", attempt.challenge)
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("state", attempt.state)
        .addQueryParameter("access_type", "offline")
        .addQueryParameter("prompt", "consent")
        .build().toString()

    /** 本机回调校验: state 一致，或拒绝授权时带了 error 且无 code。 */
    fun accepts(params: Map<String, String>, attempt: AntigravityAttempt): Boolean {
        val state = params["state"]
        if (state != null) return state == attempt.state
        return params["code"].isNullOrEmpty() && !params["error"].isNullOrEmpty()
    }

    /** 读取回调里的授权码; state 不符或用户拒绝时抛 [AccountSignInException]。 */
    fun readCallback(params: Map<String, String>, attempt: AntigravityAttempt): String {
        val state = params["state"]
        if (state != null && state != attempt.state) throw AccountSignInException(AccountSignInFailure.Rejected, "state")
        params["error"]?.takeIf { it.isNotEmpty() }?.let { err ->
            throw AccountSignInException(AccountSignInFailure.Denied, err.take(40))
        }
        val code = params["code"]?.takeIf { it.isNotEmpty() }
            ?: throw AccountSignInException(AccountSignInFailure.Denied, "no_code")
        if (state == null) throw AccountSignInException(AccountSignInFailure.Rejected, "state")
        return code
    }

    /** 用授权码和 PKCE verifier 换取访问令牌、刷新令牌、账号邮箱与托管项目 ID。 */
    suspend fun exchange(code: String, attempt: AntigravityAttempt): AccountSession {
        val start = now()
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("client_secret", clientSecret)
            .add("code", code)
            .add("grant_type", "authorization_code")
            .add("redirect_uri", attempt.redirectUri)
            .add("code_verifier", attempt.verifier)
            .build()
        val raw = try {
            HttpSupport.execute(http, Request.Builder().url(tokenUrl).header("Accept", "application/json").post(form).build())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            throw AccountSignInException(AccountSignInFailure.Network, "http", e)
        }
        if (raw.status in 500..599 || raw.status == 429) {
            throw AccountSignInException(AccountSignInFailure.Network, "http_${raw.status}")
        }
        val root = jsonObject(raw.body)
        val err = root?.str("error")
        if (raw.status != 200 || err != null || root == null) {
            val codeName = err ?: "http_${raw.status}"
            val failure = if (codeName == "invalid_grant") AccountSignInFailure.Expired else AccountSignInFailure.Rejected
            throw AccountSignInException(failure, codeName)
        }
        val access = root.str("access_token")?.takeIf { it.isNotBlank() }
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_access_token")
        val refresh = root.str("refresh_token")?.takeIf { it.isNotBlank() }
            ?: throw AccountSignInException(AccountSignInFailure.Rejected, "no_refresh_token")
        val expiresInSec = (root["expires_in"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: 3600L
        val scopes = root.str("scope")?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
        val email = fetchEmail(access)
        val projectId = resolveProjectId(access).ifBlank { DEFAULT_PROJECT_ID }
        return AccountSession(
            provider = PROVIDER,
            accountId = projectId,
            label = email,
            accessToken = access,
            refreshToken = refresh,
            expiresAtMs = start + expiresInSec * 1000L,
            scopes = scopes,
            apiBase = apiBase.trimEnd('/'),
            clientId = clientId,
            issuer = ISSUER,
            tokenUrl = tokenUrl,
        )
    }

    /** 用刷新令牌换取新的访问令牌。 */
    suspend fun refresh(session: AccountSession): OauthTokenResult {
        if (session.refreshToken.isEmpty()) return OauthTokenResult.Rejected("no_refresh_token", terminal = true)
        val refreshUrl = session.tokenUrl.ifBlank { tokenUrl }
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", session.refreshToken)
            .add("client_id", session.clientId.ifBlank { clientId })
            .add("client_secret", clientSecret)
            .build()
        val raw = try {
            HttpSupport.execute(http, Request.Builder().url(refreshUrl).header("Accept", "application/json").post(form).build())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            return OauthTokenResult.Failed(e)
        }
        if (raw.status in 500..599) return OauthTokenResult.Failed(ModelError.Server(raw.status))
        val root = jsonObject(raw.body)
        val err = root?.str("error")
        if (raw.status != 200 || err != null || root == null) {
            val code = err ?: "http_${raw.status}"
            return OauthTokenResult.Rejected(code, terminal = code in TERMINAL_REFRESH || raw.status == 401)
        }
        val access = root.str("access_token")?.takeIf { it.isNotBlank() }
            ?: return OauthTokenResult.Rejected("no_access_token", terminal = false)
        return OauthTokenResult.Ok(
            OauthTokens(
                accessToken = access,
                refreshToken = root.str("refresh_token"),
                expiresInSec = (root["expires_in"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: 3600L,
                scopes = root.str("scope")?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
                apiBase = session.apiBase.ifBlank { apiBase.trimEnd('/') },
            ),
        )
    }

    private suspend fun fetchEmail(accessToken: String): String {
        val raw = try {
            HttpSupport.execute(
                http,
                Request.Builder().url(userInfoUrl)
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $accessToken")
                    .get().build(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return ""
        }
        if (raw.status !in 200..299) return ""
        return jsonObject(raw.body)?.str("email").orEmpty()
    }

    private suspend fun resolveProjectId(accessToken: String): String {
        val base = apiBase.trimEnd('/')
        val loadBody = buildJsonObject {
            putJsonObject("metadata") { put("ideType", "ANTIGRAVITY") }
        }.toString().toRequestBody(JSON_TYPE)
        val loadRaw = try {
            HttpSupport.execute(
                http,
                Request.Builder().url("$base/v1internal:loadCodeAssist")
                    .header("Authorization", "Bearer $accessToken")
                    .header("User-Agent", USER_AGENT)
                    .post(loadBody).build(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return ""
        }
        val loadObj = if (loadRaw.status in 200..299) jsonObject(loadRaw.body) else null
        extractProjectId(loadObj?.get("cloudaicompanionProject"))?.let { return it }

        val tierId = pickDefaultTier(loadObj)
        val onboardBody = buildJsonObject {
            put("tier_id", tierId)
            putJsonObject("metadata") {
                put("ide_type", "ANTIGRAVITY")
                put("ide_version", HUB_VERSION)
                put("ide_name", "antigravity")
            }
        }.toString().toRequestBody(JSON_TYPE)

        repeat(ONBOARD_ATTEMPTS) { attempt ->
            val onboardRaw = try {
                HttpSupport.execute(
                    http,
                    Request.Builder().url("$base/v1internal:onboardUser")
                        .header("Authorization", "Bearer $accessToken")
                        .header("User-Agent", ONBOARD_USER_AGENT)
                        .header("X-Goog-Api-Client", GOOG_API_CLIENT)
                        .post(onboardBody).build(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return ""
            }
            if (onboardRaw.status !in 200..299) return ""
            val payload = jsonObject(onboardRaw.body) ?: return ""
            val done = (payload["done"] as? JsonPrimitive)?.booleanOrNull == true
            if (done) {
                val resp = payload["response"] as? JsonObject
                return extractProjectId(resp?.get("cloudaicompanionProject")).orEmpty()
            }
            if (attempt < ONBOARD_ATTEMPTS - 1) delay(ONBOARD_DELAY_MS)
        }
        return ""
    }

    private fun extractProjectId(value: kotlinx.serialization.json.JsonElement?): String? {
        val raw = when (value) {
            is JsonPrimitive -> value.contentOrNull
            is JsonObject -> value.str("id")
            else -> null
        }
        return raw?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun pickDefaultTier(loadObj: JsonObject?): String {
        val allowed = loadObj?.get("allowedTiers") as? JsonArray
        allowed?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            if ((obj["isDefault"] as? JsonPrimitive)?.booleanOrNull == true) {
                obj.str("id")?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        val firstAllowed = (allowed?.firstOrNull() as? JsonObject)?.str("id")?.takeIf { it.isNotBlank() }
        val current = (loadObj?.get("currentTier") as? JsonObject)?.str("id")?.takeIf { it.isNotBlank() }
        return firstAllowed ?: current ?: DEFAULT_TIER_ID
    }

    private fun jsonObject(body: String): JsonObject? = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()

    companion object {
        const val PROVIDER = "antigravity"
        const val ISSUER = "https://accounts.google.com"
        const val AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
        const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        const val USERINFO_URL = "https://www.googleapis.com/oauth2/v1/userinfo?alt=json"
        const val API_BASE = "https://daily-cloudcode-pa.googleapis.com"
        const val DEFAULT_PROJECT_ID = "rising-fact-p41fc"
        const val ACCOUNT_MANAGE_URL = "https://myaccount.google.com/permissions"
        const val CLIENT_ID = "1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com"
        const val CLIENT_SECRET = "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"
        const val CALLBACK_HOST = "localhost"
        const val CALLBACK_PATH = "/oauth-callback"
        const val CALLBACK_PORT = 51121
        const val HUB_VERSION = "2.24.0"
        const val USER_AGENT = "antigravity/hub/$HUB_VERSION (aidev_client; os_type=darwin; arch=arm64; cl=1000335682)"
        const val ONBOARD_USER_AGENT = "$USER_AGENT google-api-nodejs-client/10.3.0"
        const val GOOG_API_CLIENT = "gl-node/22.21.1"
        val SCOPES: String = listOf(
            "https://www.googleapis.com/auth/cloud-platform",
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/userinfo.profile",
            "https://www.googleapis.com/auth/cclog",
            "https://www.googleapis.com/auth/experimentsandconfigs",
        ).joinToString(" ")

        private const val DEFAULT_TIER_ID = "free-tier"
        private const val ONBOARD_ATTEMPTS = 6
        private const val ONBOARD_DELAY_MS = 2_000L
        private val JSON_TYPE = "application/json".toMediaType()
    }
}

/**
 * 走一遍 Antigravity Google OAuth 登录: 开本机回调 -> 打开系统浏览器授权 -> 等回调 -> 换令牌并解析项目。
 */
suspend fun signInWithAntigravity(
    auth: AntigravityAuth,
    openBrowser: (String) -> Unit,
    page: (AccountSignInException?) -> String,
    timeoutMs: Long = 5 * 60_000L,
    finishTimeoutMs: Long = 30_000L,
): AccountSession {
    var outcome: Result<AccountSession>? = null
    val cb = try {
        LoopbackCallback.open(AntigravityAuth.CALLBACK_PORT, AntigravityAuth.CALLBACK_PATH)
    } catch (_: IOException) {
        LoopbackCallback.open(0, AntigravityAuth.CALLBACK_PATH)
    }
    cb.use { callback ->
        val attempt = auth.newAttempt(callback.redirectUri(AntigravityAuth.CALLBACK_HOST))
        openBrowser(auth.authorizeUrl(attempt))
        callback.await(timeoutMs, { auth.accepts(it, attempt) }) { params ->
            val r = try {
                Result.success(withTimeout(finishTimeoutMs) { auth.exchange(auth.readCallback(params, attempt), attempt) })
            } catch (e: TimeoutCancellationException) {
                Result.failure(AccountSignInException(AccountSignInFailure.Network, "timeout", e))
            } catch (e: CancellationException) {
                throw e
            } catch (e: AccountSignInException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(AccountSignInException(AccountSignInFailure.Network, cause = e))
            }
            outcome = r
            page(r.exceptionOrNull() as AccountSignInException?)
        } ?: throw AccountSignInException(AccountSignInFailure.TimedOut)
    }
    return outcome!!.getOrThrow()
}
