package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.chatgpt.ChatGptAuth
import com.wangzan101.mika.core.net.LocalHosts
import com.wangzan101.mika.core.model.usage.AllowanceSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class AllowanceRoute(
    val source: AllowanceSource? = null,
    val dashboard: String? = null,
    val selfHosted: Boolean = false,
) {
    companion object {
        fun forProvider(provider: Provider): AllowanceRoute {
            when (provider.kind) {
                ProviderConfig.Kind.ChatGpt -> return AllowanceRoute(dashboard = ChatGptAuth.USAGE_URL)
                ProviderConfig.Kind.Xai -> return AllowanceRoute(dashboard = "https://grok.com/?_s=usage")
                ProviderConfig.Kind.Antigravity -> return AllowanceRoute(dashboard = "https://antigravity.google/")
                else -> Unit
            }
            val url = provider.baseUrl.trim().toHttpUrlOrNull() ?: return AllowanceRoute()
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
                return AllowanceRoute()
            }
            val preset = ProviderPresets.forBaseUrl(url.toString())
            if (LocalHosts.bypassesProxy(url.host) && (preset?.selfHosted == true || provider.name in selfHostedNames)) {
                return AllowanceRoute(selfHosted = true)
            }
            // DeepSeek 同时把不带 /v1 和带 /v1 的地址列为官方接入地址。
            val label = if (url.toString().trimEnd('/') == "https://api.deepseek.com/v1") "DeepSeek" else preset?.label
            return when (label) {
                "DeepSeek" -> AllowanceRoute(AllowanceSource.DeepSeek, "https://platform.deepseek.com/usage")
                "Kimi" -> AllowanceRoute(AllowanceSource.Kimi, "https://platform.kimi.com/console/account")
                "硅基流动" -> AllowanceRoute(AllowanceSource.SiliconFlow, "https://cloud.siliconflow.cn/expensebill")
                "OpenRouter" -> AllowanceRoute(AllowanceSource.OpenRouter, "https://openrouter.ai/settings/credits")
                "通义千问" -> AllowanceRoute(dashboard = "https://bailian.console.aliyun.com/")
                // 个人版用量页;没有查剩余额度的接口
                "阿里云百炼 Token Plan" -> AllowanceRoute(dashboard = "https://bailian.console.aliyun.com/cn-beijing/subscription/token-plan/personal/usage-detail")
                "智谱" -> AllowanceRoute(dashboard = "https://bigmodel.cn/finance/overview")
                "智谱 Coding Plan" -> AllowanceRoute(dashboard = "https://www.bigmodel.cn/usercenter/glm-coding/usage")
                "火山方舟" -> AllowanceRoute(dashboard = "https://console.volcengine.com/finance/overview")
                // 两种套餐的订阅与用量页;没有查剩余额度的接口
                "火山方舟 Coding Plan" -> AllowanceRoute(dashboard = "https://ark.volcengine.com/region:cn-beijing/openManagement?LLM=%7B%7D&advancedActiveKey=subscribe")
                "火山方舟 Agent Plan" -> AllowanceRoute(dashboard = "https://ark.volcengine.com/region:cn-beijing/openManagement?LLM=%7B%7D&advancedActiveKey=agentPlan")
                "MiniMax" -> AllowanceRoute(dashboard = "https://platform.minimax.cn/user-center/payment/balance")
                "阶跃星辰" -> AllowanceRoute(dashboard = "https://platform.stepfun.com/")
                "腾讯混元" -> AllowanceRoute(dashboard = "https://console.cloud.tencent.com/tokenhub")
                "百度千帆" -> AllowanceRoute(dashboard = "https://console.bce.baidu.com/finance/")
                "OpenCode Go" -> AllowanceRoute(dashboard = "https://opencode.ai/console")
                "Anthropic" -> AllowanceRoute(dashboard = "https://platform.claude.com/cost")
                "Gemini" -> AllowanceRoute(dashboard = "https://aistudio.google.com/usage")
                "OpenAI" -> AllowanceRoute(dashboard = "https://platform.openai.com/settings/organization/billing/overview")
                "xAI" -> AllowanceRoute(dashboard = "https://console.x.ai/")
                "Mistral" -> AllowanceRoute(dashboard = "https://admin.mistral.ai/organization/usage")
                "Groq" -> AllowanceRoute(dashboard = "https://console.groq.com/settings/billing")
                "Cloudflare Workers AI" -> AllowanceRoute(dashboard = "https://dash.cloudflare.com/")
                else -> AllowanceRoute()
            }
        }

        private val selfHostedNames = ProviderPresets.all.filter { it.selfHosted }.map { it.label }.toSet()
    }
}
