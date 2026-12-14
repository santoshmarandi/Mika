package com.wangzan101.mika.settings

import com.wangzan101.mika.core.agent.GroupPool
import com.wangzan101.mika.core.agent.PoolMember
import com.wangzan101.mika.core.agent.RetryingChatModel
import com.wangzan101.mika.core.model.MemberKey
import com.wangzan101.mika.core.model.ModelGroup
import com.wangzan101.mika.core.model.AnthropicModel
import com.wangzan101.mika.core.model.AntigravityModel
import com.wangzan101.mika.core.model.BearerToken
import com.wangzan101.mika.core.model.oauth.AntigravityAuth
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ClientHeaders
import com.wangzan101.mika.core.model.GeminiModel
import com.wangzan101.mika.core.model.ModelEndpoint
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelFacts
import com.wangzan101.mika.core.model.OutputLimit
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.ModelSession
import com.wangzan101.mika.core.model.OpenAiCompatModel
import com.wangzan101.mika.core.model.ResponsesModel
import com.wangzan101.mika.core.miniapp.PageValues
import com.wangzan101.mika.core.model.usage.UsagePurpose
import com.wangzan101.mika.core.model.usage.UsageSource
import com.wangzan101.mika.core.model.usage.metered
import java.util.concurrent.TimeUnit
import com.wangzan101.mika.settings.ProviderStore.Companion.http
import com.wangzan101.mika.settings.ProviderStore.Companion.XAI_ACCOUNT
import com.wangzan101.mika.settings.ProviderStore.Companion.adapterFor
import com.wangzan101.mika.settings.ProviderStore.Companion.get

// 服务商存储:按用途、配置与模型组造出可调用的模型及备用链
/**
 * 这个用途实际用的配置;没选、不用时为 null。看图标记按当下推出来,不看存着的列表数据有没有写:
 * 看图这一路总是 true(用户选了它来看图);别的用途按 [ModelOptions.seesImages]——用户在这个模型上说过的为准,
 * 没说过而看图也用这条配置(选了同一个模型,或「用主模型」)的,同样算能看,截图直接附给它,不必另调一次看图。
 */
fun ProviderStore.configFor(role: ModelRole): ProviderConfig? = configFor(role, _roles.value)

/** 按一份有效的角色选择解析代表配置；对话覆盖不会写回全局角色。 */
internal fun ProviderStore.configFor(role: ModelRole, choices: RoleChoices): ProviderConfig? {
    // 组按「排在最前的启用成员」给界面一个代表;真正的路由在 primaryModelFor 里按成员走
    val id = choices.resolveConfig(role)
        ?: choices.resolveGroup(role)?.let(::group)?.enabledMembers?.firstOrNull()?.configId ?: return null
    val cfg = _configs.value.firstOrNull { it.id == id } ?: return null
    val sees = role == ModelRole.Vision || ModelOptions.seesImages(cfg.capabilities.vision,
        provider(cfg.providerId)?.visionOverrides?.get(cfg.model), usedForVision = choices.resolveConfig(ModelRole.Vision) == cfg.id)
    return if (sees == cfg.capabilities.vision) cfg else cfg.copy(capabilities = cfg.capabilities.copy(vision = sees))
}

/** 一个覆盖此刻是否仍能当主模型；失效覆盖保留在对话旁文件里，仅解析时退回全局。 */
fun ProviderStore.usableMainChoice(choice: ModelChoice?): ModelChoice? = when (choice) {
    is ModelChoice.Model -> choice.takeIf { c ->
        _configs.value.any { it.id == c.configId && it.canUseForChat() && it.capabilities.toolCalls }
    }
    is ModelChoice.Group -> choice.takeIf { groupUsable(it.groupId, ModelRole.Main) }
    null -> null
}

/**
 * 主模型、SameAsMain、备援和提示元数据共用的唯一覆盖解析入口。
 * [mainEffort] 是对话自己选的主模型思考档位，替换全局的主模型档位（「用主模型」的用途跟着它）；null 跟随全局。
 * [effortCap] 再把每个用途最后的档位过一遍（如 AI 电话把较慢的档位压低）；没设档位的用途传进去是 null。
 */
internal fun ProviderStore.effectiveRoles(
    mainOverride: ModelChoice? = null,
    mainEffort: String? = null,
    effortCap: ((String?) -> String?)? = null,
): RoleChoices {
    val current = _roles.value.let { r ->
        if (mainEffort == null) r else r.copy(reasoningEfforts = r.reasoningEfforts + (ModelRole.Main to mainEffort))
    }.let { r ->
        if (effortCap == null) r
        else r.copy(reasoningEfforts = ModelRole.entries.mapNotNull { role -> effortCap(r.reasoningEfforts[role])?.let { role to it } }.toMap())
    }
    return when (val usable = usableMainChoice(mainOverride)) {
        is ModelChoice.Model -> current.copy(main = usable.configId, mainGroup = null)
        is ModelChoice.Group -> current.copy(main = null, mainGroup = usable.groupId)
        null -> current
    }
}

/** 主模型在它那家还没测试通过时给出那一家；使用与本次运行相同的覆盖解析。 */
fun ProviderStore.untestedMainProvider(mainOverride: ModelChoice? = null): Provider? {
    val choices = effectiveRoles(mainOverride)
    val cfg = configFor(ModelRole.Main, choices) ?: return null
    val candidates = choices.resolveGroup(ModelRole.Main)?.let(::group)?.enabledMembers
        ?.mapNotNull { m -> _configs.value.firstOrNull { it.id == m.configId } } ?: listOf(cfg)
    return candidates.firstNotNullOfOrNull { c -> provider(c.providerId)?.takeIf { it.untested(c.model) } }
}

/**
 * 这个用途用的模型,自带这个用途的备援链和重试:App 里建可调用模型的唯一入口(主动能力走 [proactiveModel])。
 * 一次性的调用(通话摘要、小应用、教 Mika、应用分类……)直接拿它用:一时的故障(限流、5xx、网络)先在同一个模型上重试,
 * 放弃后换备援链上的下一个,规则和任务主循环同一套([RetryingChatModel])。没选、不用时为 null。
 * 自己管备援链和重试的(任务主循环、前台)用 [primaryModelFor],免得重试套两层。
 */
fun ProviderStore.modelFor(
    role: ModelRole,
    session: ModelSession = ModelSession.fresh(),
    mainOverride: ModelChoice? = null,
    mainEffort: String? = null,
): ChatModel? {
    val primary = primaryModelFor(role, session, mainOverride, mainEffort) ?: return null
    return RetryingChatModel(listOf(primary) + fallbackChain(role, session, mainOverride, mainEffort).first)
}

/**
 * 这个用途选的那一个模型本身,套好计量,不带备援和重试;没选、不用时为 null。用量记在 [role] 名下:「用主模型」的看图、轻量调用
 * 记作看图、轻量,服务商和模型是主模型那条配置的。只给自己组备援链、自己重试的地方用(任务快照、前台);别处用 [modelFor]。
 * 选了模型组时返回 [GroupPool]:成员各自计量,组本身只负责选择和转移。
 * [session] 是这次调用属于的对话(同一段对话里建的模型都给同一个);服务商声明了会话头的,每个请求都带上它。
 */
fun ProviderStore.primaryModelFor(
    role: ModelRole,
    session: ModelSession = ModelSession.fresh(),
    mainOverride: ModelChoice? = null,
    mainEffort: String? = null,
    effortCap: ((String?) -> String?)? = null,
): ChatModel? {
    val choices = effectiveRoles(mainOverride, mainEffort, effortCap)
    // 无论组来自对话覆盖还是全局设置，都必须满足这个用途（例如 Vision 至少一个成员能看图）。
    choices.resolveGroup(role)?.let(::group)?.let { group ->
        if (!groupUsable(group, role)) return null
        return groupModelFor(role, group, session, choices)
    }
    val cfg = configFor(role, choices) ?: return null
    val effort = choices.reasoningEffort(role)?.takeIf { ReasoningOptions.of(cfg, listedOf(cfg))?.levels?.contains(it) == true }
    return meteredWith(cfg, role, session, UsagePurpose.of(role), ::checkDailyBudget,
        effortOverride = effort, useRoleEffort = false)
}

/**
 * [primaryModelFor] 这个用途建出来的模型,一次请求最多等多久(毫秒):配置单独设了读超时的按它(慢速本地推理可调大,#295),
 * 没设的是全局默认;选了模型组时取启用成员里最长的(转移到哪个成员都等得起)。解析和 [primaryModelFor] 一样,建不出模型时为 null。
 */
fun ProviderStore.readTimeoutMsFor(role: ModelRole): Long? {
    val choices = effectiveRoles()
    val configs = choices.resolveGroup(role)?.let(::group)?.let { g ->
        if (!groupUsable(g, role)) return null
        g.members.filter { it.enabled }.mapNotNull { m -> _configs.value.firstOrNull { it.id == m.configId }?.takeIf { provider(it.providerId) != null } }
    } ?: listOfNotNull(configFor(role, choices))
    return configs.maxOfOrNull { cfg ->
        val seconds = provider(cfg.providerId)?.contextSettings?.get(cfg.model)?.readTimeoutSeconds?.takeIf { it in MODEL_READ_TIMEOUT_SECONDS }
        (seconds ?: DEFAULT_MODEL_READ_TIMEOUT_SECONDS) * 1_000L
    }
}

/** 按组的成员顺序建出每个成员;成员的上下文设置、思考档位、请求头都按各自的配置来。 */
internal fun ProviderStore.groupModelFor(
    role: ModelRole,
    group: ModelGroup,
    session: ModelSession,
    choices: RoleChoices = _roles.value,
): ChatModel? {
    val members = group.members.filter { it.enabled }.mapNotNull { m ->
        val cfg = _configs.value.firstOrNull { it.id == m.configId } ?: return@mapNotNull null
        val p = provider(cfg.providerId) ?: return@mapNotNull null
        val effort = memberReasoningEffort(cfg, p, m.reasoningEffort ?: choices.reasoningEffort(role))
        val model = meteredWith(cfg, role, session, UsagePurpose.of(role), ::checkDailyBudget,
            effortOverride = effort, useRoleEffort = false)
        PoolMember(
            key = MemberKey(p.id, cfg.model), model = model, priority = m.priority,
            weight = m.weight.takeIf { it > 0 } ?: 1, costRank = m.costRank, providerName = p.name,
        )
    }
    if (members.isEmpty()) return null
    return GroupPool(
        group, members, health, sticky,
        stickyKey = "${group.id}/${session.id}",
        weightedWeights = weights.forGroup(group.id),
    )
}

/** 成员不支持角色选的档位时传 null,免得把一个服务商不认的值发出去。 */
internal fun ProviderStore.memberReasoningEffort(cfg: ProviderConfig, p: Provider, effort: String?): String? {
    if (effort == null) return null
    val levels = ReasoningOptions.of(cfg, listedOf(cfg))?.levels ?: return null
    return effort.takeIf { it in levels }
}

/** [configId] 这条配置本身(不按用途推看图标记);不存在为 null。 */
fun ProviderStore.configById(configId: String): ProviderConfig? = _configs.value.firstOrNull { it.id == configId }

/** 这条配置当指定角色用时的样子: 看图标记按角色规矩推导。 */
internal fun ProviderStore.asRole(cfg: ProviderConfig, role: ModelRole): ProviderConfig {
    val sees = role == ModelRole.Vision || ModelOptions.seesImages(cfg.capabilities.vision,
        provider(cfg.providerId)?.visionOverrides?.get(cfg.model), usedForVision = _roles.value.resolve(ModelRole.Vision) == cfg.id)
    return if (sees == cfg.capabilities.vision) cfg else cfg.copy(capabilities = cfg.capabilities.copy(vision = sees))
}

/**
 * 按配置 id 建一个当指定角色用的模型(备援链用):计量、每日预算检查都和该角色同一条路。
 * 配置不存在为 null。
 */
fun ProviderStore.modelForRoleConfig(
    role: ModelRole,
    configId: String,
    session: ModelSession = ModelSession.fresh(),
    roleEffort: String? = _roles.value.reasoningEffort(role),
): ChatModel? {
    val raw = configById(configId) ?: return null
    if (!raw.canUseForChat() && configId !in _roles.value.referenced) return null
    val p = provider(raw.providerId)
    val source = UsageSource(raw.providerId, p?.name ?: raw.name, raw.model, UsagePurpose.of(role))
    val listed = listedOf(raw)
    val settings = p?.contextSettings?.get(raw.model)
    val adjusted = asRole(raw, role)
    val configured = if (settings == null) adjusted.copy(capabilities = adjusted.capabilities.copy(
        compactionEveryRounds = TEMP_COMPACTION_EVERY_ROUNDS,
    )) else adjusted.copy(capabilities = adjusted.capabilities.copy(
        contextTokens = settings.windowTokens ?: adjusted.capabilities.contextTokens,
        compactionTriggerTokens = settings.triggerTokens,
        compactionEveryRounds = TEMP_COMPACTION_EVERY_ROUNDS,
    ))
    val effort = roleEffort?.takeIf { ReasoningOptions.of(configured, listed)?.levels?.contains(it) == true }
    return modelFactory(configured, apiKey(raw.id), listed?.endpoint, ClientSetup(
        headers(p?.sessionHeader, session), reasoningEffort = effort, thinkingTypes = listed?.thinkingTypes,
        readTimeoutSeconds = settings?.readTimeoutSeconds,
        serviceTier = p?.requestedServiceTier(raw.model, listed?.endpoint),
    )).metered(source, usage, beforeCall = ::checkDailyBudget)
}

/**
 * 按配置 id 建一个当主模型用的模型(备援链用,见 [RoleChoices.mainFallbacks]):计量、每日预算检查都和主模型同一条路,
 * 用量记在主模型名下。配置不存在为 null。
 */
fun ProviderStore.modelForConfig(configId: String, session: ModelSession = ModelSession.fresh()): ChatModel? =
    modelForRoleConfig(ModelRole.Main, configId, session)

/**
 * 按指定角色的备援链顺序返回备援模型及其服务商 ID，供故障转移判断预算归属。
 * 配置没了、建不出的位子跳过,链短一点照样能跑。
 */
fun ProviderStore.fallbackChain(
    role: ModelRole,
    session: ModelSession = ModelSession.fresh(),
    mainOverride: ModelChoice? = null,
    mainEffort: String? = null,
    effortCap: ((String?) -> String?)? = null,
): Pair<List<ChatModel>, List<String?>> {
    val models = ArrayList<ChatModel>()
    val providerIds = ArrayList<String>()
    val choices = effectiveRoles(mainOverride, mainEffort, effortCap)
    val rolePrimaryId = choices.resolve(role)
    for (id in choices.fallbacks(role)) {
        if (id == rolePrimaryId) continue
        val cfg = configById(id) ?: continue
        val m = modelForRoleConfig(role, id, session, choices.reasoningEffort(role)) ?: continue
        models += m
        providerIds += cfg.providerId
    }
    return models to providerIds
}

/**
 * 按 [RoleChoices.mainFallbacks] 的顺序返回备援模型及其服务商 ID，供故障转移判断预算归属。
 */
fun ProviderStore.mainFallbackChain(
    session: ModelSession = ModelSession.fresh(),
    mainOverride: ModelChoice? = null,
    mainEffort: String? = null,
): Pair<List<ChatModel>, List<String?>> = fallbackChain(ModelRole.Main, session, mainOverride, mainEffort)

/** 视觉模型备援链；SameAsMain 按本次有效主模型排除主配置自身。 */
fun ProviderStore.visionFallbackChain(
    session: ModelSession = ModelSession.fresh(),
    mainOverride: ModelChoice? = null,
    mainEffort: String? = null,
): List<ChatModel> = fallbackChain(ModelRole.Vision, session, mainOverride, mainEffort).first

/** 轻量模型备援链；SameAsMain 按本次有效主模型排除主配置自身。 */
fun ProviderStore.lightFallbackChain(
    session: ModelSession = ModelSession.fresh(),
    mainOverride: ModelChoice? = null,
    mainEffort: String? = null,
): List<ChatModel> = fallbackChain(ModelRole.Light, session, mainOverride, mainEffort).first

fun ProviderStore.mainProviderId(mainOverride: ModelChoice? = null): String? =
    configFor(ModelRole.Main, effectiveRoles(mainOverride))?.providerId

/** 每次实际请求前重查配置和账本；达到预算时不发请求，也不记一笔虚假调用。 */
internal fun ProviderStore.checkDailyBudget(source: UsageSource) {
    val p = provider(source.providerId) ?: return
    val limit = p.dailyTokenBudget ?: return
    val used = dailyUsage(source.providerId)
    if (used >= limit) throw ModelError.DailyBudgetExceeded(p.name, limit, used, providerId = source.providerId)
}

internal fun ProviderStore.headers(sessionHeader: String?, session: ModelSession) = ClientHeaders.of(userAgent, sessionHeader, session)

/** 不属于任何对话的请求(如语音转写)给这家带的头:客户端标识,声明了会话头的用新的会话号。 */
fun ProviderStore.clientHeaders(p: Provider): Map<String, String> = headers(p.sessionHeader, ModelSession.fresh())

/** 模型单独指定了接口的,按它的协议选适配器、用它的地址;否则按配置的接口类型和地址。Key 都用服务商的。 */
/**
 * 请求头四种协议一样带。回复上限([ClientSetup.maxOutputTokens],连接测试、主动能力的短回复用)只给 Messages(本来就必填)
 * 和 generateContent;没给的按适配器自己的取法([OutputLimit]):模型的回复上限从内置模型资料([ModelFacts.outputTokens],
 * 按服务商地址查)补进能力里,四个适配器和上下文预留都用它。
 * 读超时([ClientSetup.readTimeoutSeconds])配置了的按它派生 client(共享连接池与代理),慢速本地推理可调大(#295);
 * 没配置用全局默认(120 秒)。派生只在建模型时发生一次,不影响别的模型。
 * 每个适配器外面套 [PageValues.rendering]:小应用页面填进目标的值存的是带不可见标记的原字,发给服务商前才在这一处包成不可信数据。
 */
internal fun ProviderStore.buildModel(cfg: ProviderConfig, apiKey: String?, endpoint: ModelEndpoint?, setup: ClientSetup): ChatModel =
    PageValues.rendering(adapter(cfg, apiKey, endpoint, setup))

private fun ProviderStore.adapter(cfg: ProviderConfig, apiKey: String?, endpoint: ModelEndpoint?, setup: ClientSetup): ChatModel {
    val (kind, adapterBase) = adapterFor(cfg, endpoint)
    // 订阅登录用服务商当前的地址(登录时可能换过),配置里存的是添加时的
    val baseUrl = if (cfg.kind == ProviderConfig.Kind.Xai || cfg.kind == ProviderConfig.Kind.Antigravity) {
        provider(cfg.providerId)?.baseUrl?.takeIf { it.isNotBlank() } ?: adapterBase
    } else adapterBase
    val defaultHttp = http
    val http = setup.readTimeoutSeconds
        ?.takeIf { it in MODEL_READ_TIMEOUT_SECONDS }
        ?.let { seconds -> defaultHttp.newBuilder().readTimeout(seconds.toLong(), TimeUnit.SECONDS).build() }
        ?: defaultHttp
    val pool = keyRotation(cfg.providerId)
    val caps = cfg.capabilities.let { c ->
        if (c.maxOutputTokens != null) c
        else c.copy(maxOutputTokens = provider(cfg.providerId)?.baseUrl?.let { ModelFacts.outputTokens(it, cfg.model) })
    }
    return when (kind) {
        ProviderConfig.Kind.OpenAiCompat ->
            OpenAiCompatModel(
                baseUrl, apiKey, cfg.model, caps, http, endpoint?.reasoningField, setup.headers,
                reasoningEffort = setup.reasoningEffort,
                keySupplier = pool?.nextKey,
                keyLedger = pool?.keyLedger,
            )
        ProviderConfig.Kind.Anthropic -> AnthropicModel(
            baseUrl, apiKey.orEmpty(), cfg.model, caps, http,
            maxTokens = setup.maxOutputTokens,
            headers = setup.headers, reasoningEffort = setup.reasoningEffort, thinkingTypes = setup.thinkingTypes,
            keySupplier = pool?.nextKey,
            keyLedger = pool?.keyLedger,
        )
        ProviderConfig.Kind.Gemini ->
            GeminiModel(
                baseUrl, apiKey.orEmpty(), cfg.model, caps, http, setup.headers, setup.maxOutputTokens,
                reasoningEffort = setup.reasoningEffort,
                keySupplier = pool?.nextKey,
                keyLedger = pool?.keyLedger,
            )
        ProviderConfig.Kind.OpenAiResponses ->
            ResponsesModel(baseUrl, BearerToken.fixed(apiKey), cfg.model, caps, http, headers = setup.headers,
                reasoningEffort = setup.reasoningEffort, serviceTier = setup.serviceTier,
                keySupplier = pool?.nextKey,
                keyLedger = pool?.keyLedger)
        ProviderConfig.Kind.ChatGpt ->
            ResponsesModel(baseUrl, tokensFor(cfg.providerId), cfg.model, caps, http, chatGptPlan = true, headers = setup.headers,
                reasoningEffort = setup.reasoningEffort, serviceTier = setup.serviceTier)
        ProviderConfig.Kind.Xai ->
            ResponsesModel(baseUrl, accountTokensFor(cfg.providerId), cfg.model, caps, http, headers = setup.headers,
                reasoningEffort = setup.reasoningEffort, accountLogin = XAI_ACCOUNT)
        ProviderConfig.Kind.Antigravity -> {
            val projectId = accountSession(cfg.providerId)?.accountId?.takeIf { it.isNotBlank() }
                ?: AntigravityAuth.DEFAULT_PROJECT_ID
            AntigravityModel(
                baseUrl, accountTokensFor(cfg.providerId), projectId, cfg.model, caps, http,
                headers = setup.headers, maxOutputTokens = setup.maxOutputTokens,
                reasoningEffort = setup.reasoningEffort,
            )
        }
    }
}
