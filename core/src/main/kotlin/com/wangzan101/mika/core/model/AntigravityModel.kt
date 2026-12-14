package com.wangzan101.mika.core.model

import com.wangzan101.mika.core.model.oauth.AntigravityAuth
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID

/**
 * Antigravity Cloud Code 统一网关接口 (`/v1internal:generateContent` 与 `/v1internal:streamGenerateContent?alt=sse`)。
 * - 通过 Google OAuth Bearer 令牌鉴权，401 时经 [BearerToken.get] 刷新重试一次。
 * - 请求体包装在 `{"project": ..., "model": ..., "request": {...}, "userAgent": "antigravity", "requestType": "agent", "requestId": ...}`。
 * - 响应包装在 `{"response": {...}}` 中（兼容直接返回 `candidates` 的情况）。
 * - 针对 Claude 模型开启 `toolConfig.functionCallingConfig.mode = "VALIDATED"`、空参数占位属性以及带 `id` 的工具调用回传。
 */
class AntigravityModel(
    baseUrl: String = AntigravityAuth.API_BASE,
    private val token: BearerToken,
    private val projectId: String = AntigravityAuth.DEFAULT_PROJECT_ID,
    private val model: String,
    override val capabilities: Capabilities,
    private val http: OkHttpClient,
    private val headers: Map<String, String> = emptyMap(),
    maxOutputTokens: Int? = null,
    private val reasoningEffort: String? = null,
) : StreamingChatModel {
    override val name: String get() = model
    private val base = baseUrl.trim().trimEnd('/')
    private val endpoint = "$base/v1internal:generateContent"
    private val streamEndpoint = "$base/v1internal:streamGenerateContent?alt=sse"
    private val json = Json { ignoreUnknownKeys = true }
    private val maxOutputTokens = maxOutputTokens ?: OutputLimit.known(capabilities)
    private val isClaude = model.contains("claude", ignoreCase = true)
    private val effectiveProject = projectId.ifBlank { AntigravityAuth.DEFAULT_PROJECT_ID }

    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
        var fresh = false
        while (true) {
            val bearer = token.get(fresh)
            val reply = HttpSupport.execute(http, request(bearer, system, messages, tools, stream = false))
            if (reply.status in 200..299) return parse(reply.body)
            if (reply.status == 401 && token.refreshable && !fresh) {
                fresh = true
                continue
            }
            throw mapError(reply.status, reply.retryAfter, reply.body)
        }
    }

    override suspend fun completeStreaming(
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
        onText: (String) -> Unit,
    ): ModelReply {
        var fresh = false
        while (true) {
            val bearer = token.get(fresh)
            val stream = AntigravityStream(onText, ::parse, ::parseUsage)
            val reply = HttpSupport.stream(http, request(bearer, system, messages, tools, stream = true), stream::accept)
            if (reply.status in 200..299) {
                if (reply.body.isNotEmpty()) return parse(reply.body).also { parsed ->
                    parsed.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }.takeIf(String::isNotEmpty)?.let(onText)
                }
                return stream.finish()
            }
            if (reply.status == 401 && token.refreshable && !fresh) {
                fresh = true
                continue
            }
            throw mapError(reply.status, reply.retryAfter, reply.body)
        }
    }

    private suspend fun request(
        bearer: String?,
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
        stream: Boolean,
    ): Request {
        val systemText = (listOf(system) + messages.filter { it.role == Role.System }
            .map { m -> m.parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text } })
            .filter { it.isNotBlank() }.joinToString("\n\n")

        val inner = buildJsonObject {
            if (systemText.isNotBlank()) putJsonObject("systemInstruction") {
                putJsonArray("parts") { add(buildJsonObject { put("text", systemText) }) }
            }
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject {
                        put("functionDeclarations", buildJsonArray { tools.forEach { add(toolJson(it)) } })
                    })
                })
                if (isClaude) {
                    putJsonObject("toolConfig") {
                        putJsonObject("functionCallingConfig") {
                            put("mode", "VALIDATED")
                        }
                    }
                }
            }
            put("contents", buildContents(messages))
            if (maxOutputTokens != null || reasoningEffort != null) putJsonObject("generationConfig") {
                val effort = reasoningEffort
                val thinkingBudget = if (effort != null && isClaude) claudeBudget(effort) else null
                val resolvedMax = when {
                    maxOutputTokens != null && thinkingBudget != null && maxOutputTokens <= thinkingBudget -> CLAUDE_THINKING_MAX_OUTPUT
                    maxOutputTokens != null -> maxOutputTokens
                    thinkingBudget != null -> CLAUDE_THINKING_MAX_OUTPUT
                    else -> null
                }
                resolvedMax?.let { put("maxOutputTokens", it) }
                if (effort != null) {
                    if (isClaude) {
                        if (effort != "none") {
                            putJsonObject("thinkingConfig") {
                                put("include_thoughts", true)
                                thinkingBudget?.let { put("thinking_budget", it) }
                            }
                        }
                    } else {
                        putJsonObject("thinkingConfig") {
                            if (effort == "none") {
                                put("thinkingBudget", 0)
                            } else {
                                put("includeThoughts", true)
                                put("thinkingLevel", effort.uppercase())
                            }
                        }
                    }
                }
            }
        }

        val envelope = buildJsonObject {
            put("project", effectiveProject)
            put("model", model)
            put("request", inner)
            put("userAgent", "antigravity")
            put("requestType", "agent")
            put("requestId", "agent-${UUID.randomUUID()}")
        }

        return Request.Builder()
            .url(if (stream) streamEndpoint else endpoint)
            .withHeaders(headers)
            .header("User-Agent", AntigravityAuth.USER_AGENT)
            .apply { if (!bearer.isNullOrBlank()) headerOrReject("Authorization", "Bearer $bearer") }
            .postInference(InferenceProtocol.Gemini, envelope, provider = { "antigravity" })
            .build()
    }

    private fun claudeBudget(effort: String): Int? = when (effort.lowercase()) {
        "minimal", "low" -> 8192
        "medium" -> 16384
        "high", "xhigh", "max" -> 32768
        else -> null
    }

    private fun mapError(status: Int, retryAfter: String?, body: String): ModelError =
        ModelHttp.geminiError(status, retryAfter, body, model)

    private val rejectedKeys = setOf(
        "additionalProperties", "\$schema", "\$id", "\$defs", "definitions", "\$ref",
        "allOf", "not", "const", "examples", "\$comment",
        "\$vocabulary", "\$anchor", "\$dynamicRef", "\$dynamicAnchor",
        "dependentSchemas", "dependentRequired", "dependencies",
        "patternProperties", "propertyNames", "if", "then", "else",
        "unevaluatedProperties", "unevaluatedItems", "exclusiveMinimum", "exclusiveMaximum",
        "multipleOf", "contentEncoding", "contentMediaType",
        "readOnly", "writeOnly", "deprecated",
    )

    private fun sanitize(el: JsonElement, isRoot: Boolean = false): JsonElement = when (el) {
        is JsonObject -> {
            val out = linkedMapOf<String, JsonElement>()
            val rawType = el["type"]
            val constVal = el["const"]

            el.forEach { (k, v) ->
                when {
                    k in rejectedKeys -> Unit
                    k == "properties" && v is JsonObject ->
                        out[k] = JsonObject(v.mapValues { sanitize(it.value, isRoot = false) })
                    k == "default" -> Unit
                    k == "enum" && v is JsonArray -> {
                        val strings = v.filter { it is JsonPrimitive && it.isString }
                        if (strings.isNotEmpty()) out[k] = JsonArray(strings)
                    }
                    k == "type" && v is JsonArray -> {
                        val types = v.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                        val nonNull = types.filter { it != "null" && it.isNotBlank() }
                        out["type"] = JsonPrimitive(nonNull.firstOrNull() ?: "string")
                        if ("null" in types && "nullable" !in el) out["nullable"] = JsonPrimitive(true)
                    }
                    k == "type" && v is JsonPrimitive && v.isString && v.content == "null" -> {
                        out["type"] = JsonPrimitive("string")
                        if ("nullable" !in el) out["nullable"] = JsonPrimitive(true)
                    }
                    k == "items" && v is JsonArray -> {
                        val first = v.firstOrNull() as? JsonObject
                        out["items"] = first?.let { sanitize(it, isRoot = false) }
                            ?: buildJsonObject { put("type", "string") }
                    }
                    (k == "anyOf" || k == "oneOf") && v is JsonArray -> {
                        val nonNull = v.filterNot { branch ->
                            val obj = branch as? JsonObject ?: return@filterNot false
                            val t = obj["type"]
                            (t is JsonPrimitive && t.isString && t.content == "null") ||
                                (t is JsonArray && t.all { it is JsonPrimitive && it.isString && it.content == "null" })
                        }
                        if (nonNull.size < v.size && "nullable" !in el) out["nullable"] = JsonPrimitive(true)
                        val cleanBranches = nonNull.map { sanitize(it, isRoot = false) }
                        if (cleanBranches.size == 1 && cleanBranches[0] is JsonObject) {
                            (cleanBranches[0] as JsonObject).forEach { (bk, bv) -> if (bk !in out) out[bk] = bv }
                        } else if (cleanBranches.isNotEmpty() && "anyOf" !in out) {
                            out["anyOf"] = JsonArray(cleanBranches)
                        }
                    }
                    else -> out[k] = sanitize(v, isRoot = false)
                }
            }

            if (constVal != null && constVal !is kotlinx.serialization.json.JsonNull) {
                if (constVal is JsonPrimitive && constVal.isString && "enum" !in out) {
                    out["enum"] = JsonArray(listOf(constVal))
                }
                if ("type" !in out && constVal is JsonPrimitive) {
                    val inferred = when {
                        constVal.isString -> "string"
                        constVal.content == "true" || constVal.content == "false" -> "boolean"
                        constVal.content.toLongOrNull() != null -> "integer"
                        constVal.content.toDoubleOrNull() != null -> "number"
                        else -> null
                    }
                    if (inferred != null) out["type"] = JsonPrimitive(inferred)
                }
            }

            if (rawType !is JsonArray && "type" !in out && "items" in out) {
                out["type"] = JsonPrimitive("array")
            }

            val effType = (out["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (effType == "array" && out["items"] !is JsonObject) {
                out["items"] = buildJsonObject { put("type", "string") }
            }

            if (effType != null && effType != "object") {
                out.remove("properties")
                out.remove("required")
            } else if (!isRoot && effType == "object") {
                val propsObj = (out["properties"] as? JsonObject)?.takeIf { it.isNotEmpty() }
                if (propsObj == null) {
                    out.remove("properties")
                    out.remove("required")
                } else if (out["required"] is JsonArray) {
                    val keptReq = (out["required"] as JsonArray).filter {
                        it is JsonPrimitive && it.isString && it.content in propsObj
                    }
                    if (keptReq.isEmpty()) out.remove("required") else out["required"] = JsonArray(keptReq)
                }
            }

            if (!isRoot && out.isEmpty() && el.isNotEmpty()) {
                out["type"] = JsonPrimitive("string")
            }
            JsonObject(out)
        }
        is JsonArray -> JsonArray(el.map { sanitize(it, isRoot = false) })
        else -> el
    }

    private fun toolJson(t: ToolSpec): JsonObject = buildJsonObject {
        put("name", t.name)
        put("description", t.description)
        val schema = try { json.parseToJsonElement(t.parametersJsonSchema) } catch (e: Exception) {
            throw IllegalArgumentException("工具 ${t.name} 的参数 schema 不是合法 JSON", e)
        }
        val clean = sanitize(schema, isRoot = true)
        val hasProps = (clean as? JsonObject)?.get("properties")?.let { it is JsonObject && it.isNotEmpty() } == true
        if (hasProps) {
            put("parameters", clean)
        } else if (isClaude) {
            putJsonObject("parameters") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("_placeholder") {
                        put("type", "boolean")
                        put("description", "Placeholder. Always pass true.")
                    }
                }
                putJsonArray("required") { add(JsonPrimitive("_placeholder")) }
            }
        }
    }

    private fun buildContents(messages: List<Message>): JsonArray {
        val nameById = HashMap<String, String>()
        messages.forEach { m -> m.parts.filterIsInstance<Part.ToolCall>().forEach { nameById[it.id] = it.name } }
        val merged = mutableListOf<Pair<String, MutableList<JsonObject>>>()
        for (m in messages) {
            if (m.role == Role.System) continue
            val role = if (m.role == Role.Assistant) "model" else "user"
            val parts = if (role == "model") modelParts(m) else userParts(m, nameById)
            if (parts.isEmpty()) continue
            if (merged.lastOrNull()?.first == role) merged.last().second += parts else merged += role to parts.toMutableList()
        }
        return buildJsonArray {
            merged.forEach { (role, parts) ->
                add(buildJsonObject { put("role", role); put("parts", JsonArray(parts)) })
            }
        }
    }

    private fun userParts(m: Message, nameById: Map<String, String>): List<JsonObject> {
        val results = m.parts.filterIsInstance<Part.ToolResult>().map { r ->
            buildJsonObject {
                putJsonObject("functionResponse") {
                    put("name", nameById[r.callId] ?: r.callId)
                    if (isClaude || !r.callId.startsWith("gemini-")) {
                        put("id", r.callId)
                    }
                    putJsonObject("response") {
                        put("content", r.content)
                        if (r.isError) put("is_error", true)
                    }
                }
            }
        }
        val rest = m.parts.mapNotNull { p ->
            when {
                p is Part.Text -> if (p.text.isEmpty()) null else buildJsonObject { put("text", p.text) }
                p is Part.Image && capabilities.vision -> buildJsonObject {
                    putJsonObject("inlineData") { put("mimeType", p.mime); put("data", p.pngBase64) }
                }
                p is Part.Image -> buildJsonObject { put("text", "[screenshot omitted: the current model cannot see images]") }
                else -> null
            }
        }
        return results + rest
    }

    private fun modelParts(m: Message): List<JsonObject> {
        val firstCall = m.parts.firstOrNull { it is Part.ToolCall }
        return m.parts.mapNotNull { p -> modelPart(p, first = p === firstCall) }
    }

    private fun modelPart(p: Part, first: Boolean): JsonObject? = when (p) {
        is Part.Text -> if (p.text.isEmpty()) null else buildJsonObject { put("text", p.text) }
        is Part.ToolCall -> buildJsonObject {
            (p.opaque ?: SKIP_SIGNATURE.takeIf { first })?.let { put("thoughtSignature", it) }
            putJsonObject("functionCall") {
                if (isClaude || !p.id.startsWith("gemini-")) {
                    put("id", p.id)
                }
                put("name", p.name)
                put("args", ToolArgs.obj(p.argsJson))
            }
        }
        else -> null
    }

    private fun unwrap(root: JsonObject): JsonObject = (root["response"] as? JsonObject) ?: root

    private fun parse(text: String): ModelReply {
        try {
            val outer = json.parseToJsonElement(text).jsonObject
            val root = unwrap(outer)
            Refusal.check(Refusal.geminiBlocked(root))
            val cand = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                ?: throw ModelError.BadResponse("缺少 candidates")
            val parts = mutableListOf<Part>()
            var calls = 0
            (cand["content"] as? JsonObject)?.get("parts")?.jsonArray?.forEach { el ->
                val p = el.jsonObject
                val fc = p["functionCall"] as? JsonObject
                val t = (p["text"] as? JsonPrimitive)?.contentOrNull
                when {
                    fc != null -> {
                        val name = (fc["name"] as? JsonPrimitive)?.contentOrNull
                            ?: throw ModelError.BadResponse("functionCall 缺少 name")
                        val id = (fc["id"] as? JsonPrimitive)?.contentOrNull ?: "gemini-$calls-$name"
                        val sig = (p["thoughtSignature"] as? JsonPrimitive)?.contentOrNull
                        parts += Part.ToolCall(id, name, (fc["args"] ?: JsonObject(emptyMap())).toString(), sig)
                        calls++
                    }
                    t.isNullOrEmpty() -> {}
                    (p["thought"] as? JsonPrimitive)?.booleanOrNull == true -> parts += Part.Thinking(t)
                    else -> parts += Part.Text(t)
                }
            }
            val fr = (cand["finishReason"] as? JsonPrimitive)?.contentOrNull
            Refusal.check(fr in Refusal.GEMINI_FINISHES)
            val stop = when (fr) {
                null, "STOP" -> if (calls > 0) StopReason.ToolUse else StopReason.EndTurn
                "MAX_TOKENS" -> StopReason.MaxTokens
                else -> if (calls > 0 && fr.isNotEmpty()) StopReason.ToolUse else StopReason.Other
            }
            return ModelReply(parts, stop, parseUsage(root["usageMetadata"]))
        } catch (e: ModelError) {
            throw e
        } catch (e: Exception) {
            throw ModelError.BadResponse(e.message.orEmpty().take(200), e)
        }
    }

    private fun parseUsage(el: JsonElement?): Usage? {
        val u = el as? JsonObject ?: return null
        fun n(k: String) = (u[k] as? JsonPrimitive)?.intOrNull
        val inT = n("promptTokenCount") ?: return null
        val thoughts = n("thoughtsTokenCount") ?: 0
        val cached = n("cachedContentTokenCount")
        return Usage(inT, (n("candidatesTokenCount") ?: 0) + thoughts, cached ?: 0, thoughts, cacheReported = cached != null)
    }

    private companion object {
        const val CLAUDE_THINKING_MAX_OUTPUT = 64_000
    }
}

private class AntigravityStream(
    private val onText: (String) -> Unit,
    private val parseChunk: (String) -> ModelReply,
    private val usageOf: (JsonElement?) -> Usage?,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val visible = StringBuilder()
    private val thinking = StringBuilder()
    private val calls = mutableListOf<Part.ToolCall>()
    private var usage: Usage? = null
    private var finishReason: String? = null

    fun accept(data: String): Boolean {
        val outer = try {
            json.parseToJsonElement(data).jsonObject
        } catch (e: Exception) {
            throw ModelError.BadResponse("流式响应不是合法 JSON", e, inStream = true)
        }
        val root = (outer["response"] as? JsonObject) ?: outer
        Refusal.check(Refusal.geminiBlocked(root))
        var usageInEvent = false
        usageOf(root["usageMetadata"])?.let { usage = it; usageInEvent = true }
        val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
        if (candidate == null) {
            return finishReason != null && usageInEvent
        }
        (candidate["finishReason"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotEmpty)?.let { finishReason = it }
        val reply = try {
            parseChunk(data)
        } catch (e: ModelError.BadResponse) {
            throw e.inStream()
        }
        var chunkCalls = 0
        reply.parts.forEach { part ->
            when (part) {
                is Part.Text -> { visible.append(part.text); onText(visible.toString()) }
                is Part.Thinking -> thinking.append(part.text)
                is Part.ToolCall -> {
                    calls += if (part.id == "gemini-$chunkCalls-${part.name}") part.copy(id = "gemini-${calls.size}-${part.name}") else part
                    chunkCalls++
                }
                else -> Unit
            }
        }
        return finishReason != null && usageInEvent
    }

    fun finish(): ModelReply {
        if (finishReason == null) throw ModelError.StreamCut()
        Refusal.check(finishReason in Refusal.GEMINI_FINISHES)
        val parts = buildList<Part> {
            if (thinking.isNotEmpty()) add(Part.Thinking(thinking.toString()))
            if (visible.isNotEmpty()) add(Part.Text(visible.toString()))
            addAll(calls)
        }
        val stop = when (finishReason) {
            "STOP" -> if (calls.isNotEmpty()) StopReason.ToolUse else StopReason.EndTurn
            "MAX_TOKENS" -> StopReason.MaxTokens
            else -> StopReason.Other
        }
        return ModelReply(parts, stop, usage)
    }
}
