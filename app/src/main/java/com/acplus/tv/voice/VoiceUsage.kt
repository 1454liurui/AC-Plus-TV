package com.acplus.tv.voice

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tracks local AI token / ASR call usage (daily + cumulative) and queries live API account
 * balances for providers that expose a key-based balance endpoint (DeepSeek, SiliconFlow,
 * OpenRouter, OneAPI / NewAPI relays).
 */
object VoiceUsage {
    private const val TAG = "VoiceUsage"
    private const val PREFS = "voice_usage"
    private lateinit var app: Context
    @Volatile private var started = false

    @Volatile var todayDate: String = ""; private set
    @Volatile var todayCalls: Int = 0; private set
    @Volatile var todayPromptTokens: Long = 0L; private set
    @Volatile var todayCompletionTokens: Long = 0L; private set
    @Volatile var todayIflytekCalls: Int = 0; private set
    @Volatile var totalCalls: Int = 0; private set
    @Volatile var totalPromptTokens: Long = 0L; private set
    @Volatile var totalCompletionTokens: Long = 0L; private set

    data class BalanceResult(
        val ok: Boolean,
        val supported: Boolean,
        val providerKey: String,
        val balanceText: String = "",
        val detailText: String = "",
        val consoleUrl: String = "",
        val error: String = "",
        val updatedAtMs: Long = System.currentTimeMillis(),
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("supported", supported)
            put("provider", providerKey)
            put("balanceText", balanceText)
            put("detailText", detailText)
            put("consoleUrl", consoleUrl)
            put("error", error)
            put("updatedAtMs", updatedAtMs)
        }
    }

    @Volatile var lastBalance: BalanceResult? = null; private set

    @Synchronized
    fun init(context: Context) {
        if (started) return
        app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        todayDate = p.getString("today_date", "").orEmpty()
        todayCalls = p.getInt("today_calls", 0)
        todayPromptTokens = p.getLong("today_prompt_tokens", 0L)
        todayCompletionTokens = p.getLong("today_completion_tokens", 0L)
        todayIflytekCalls = p.getInt("today_iflytek_calls", 0)
        totalCalls = p.getInt("total_calls", 0)
        totalPromptTokens = p.getLong("total_prompt_tokens", 0L)
        totalCompletionTokens = p.getLong("total_completion_tokens", 0L)
        rolloverIfNeeded()
        started = true
    }

    private fun currentDay(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    @Synchronized
    private fun rolloverIfNeeded() {
        val day = currentDay()
        if (todayDate != day) {
            todayDate = day
            todayCalls = 0
            todayPromptTokens = 0L
            todayCompletionTokens = 0L
            todayIflytekCalls = 0
            persist()
        }
    }

    @Synchronized
    private fun persist() {
        if (!started && !::app.isInitialized) return
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString("today_date", todayDate)
            putInt("today_calls", todayCalls)
            putLong("today_prompt_tokens", todayPromptTokens)
            putLong("today_completion_tokens", todayCompletionTokens)
            putInt("today_iflytek_calls", todayIflytekCalls)
            putInt("total_calls", totalCalls)
            putLong("total_prompt_tokens", totalPromptTokens)
            putLong("total_completion_tokens", totalCompletionTokens)
        }
    }

    @Synchronized
    fun recordLlmUsage(promptTokens: Int, completionTokens: Int) {
        if (!started) return
        rolloverIfNeeded()
        todayCalls++
        totalCalls++
        if (promptTokens > 0) {
            todayPromptTokens += promptTokens
            totalPromptTokens += promptTokens
        }
        if (completionTokens > 0) {
            todayCompletionTokens += completionTokens
            totalCompletionTokens += completionTokens
        }
        persist()
    }

    @Synchronized
    fun recordIflytekCall() {
        if (!started) return
        rolloverIfNeeded()
        todayIflytekCalls++
        persist()
    }

    fun clearCachedBalance() {
        lastBalance = null
    }

    fun usageJson(): JSONObject {
        if (started) rolloverIfNeeded()
        return JSONObject().apply {
            put("todayCalls", todayCalls)
            put("todayTokens", todayPromptTokens + todayCompletionTokens)
            put("todayPromptTokens", todayPromptTokens)
            put("todayCompletionTokens", todayCompletionTokens)
            put("todayIflytekCalls", todayIflytekCalls)
            put("totalCalls", totalCalls)
            put("totalTokens", totalPromptTokens + totalCompletionTokens)
        }
    }

    /** Queries the current provider's balance endpoint (blocking network call — run on IO thread). */
    fun fetchBalance(): BalanceResult {
        val prov = VoiceConfig.provider
        val res = when (prov) {
            VoiceProvider.DeepSeek -> fetchDeepSeekBalance(VoiceConfig.deepseekKey)
            VoiceProvider.Custom -> fetchCustomBalance(VoiceConfig.customBaseUrl, VoiceConfig.customKey)
            VoiceProvider.DashScope -> BalanceResult(
                ok = true,
                supported = false,
                providerKey = prov.key,
                detailText = "阿里云百炼需在官方费用中心查看余额",
                consoleUrl = "https://billing-cost.console.aliyun.com/home",
            )
            VoiceProvider.Doubao -> BalanceResult(
                ok = true,
                supported = false,
                providerKey = prov.key,
                detailText = "火山方舟需在官方费用中心查看余额",
                consoleUrl = "https://console.volcengine.com/finance/fund/overview",
            )
            VoiceProvider.Gemini -> BalanceResult(
                ok = true,
                supported = false,
                providerKey = prov.key,
                detailText = "Gemini 额度请在 Google AI Studio 查看",
                consoleUrl = "https://aistudio.google.com/apikey",
            )
        }
        lastBalance = res
        return res
    }

    private fun fetchDeepSeekBalance(key: String): BalanceResult {
        val consoleUrl = "https://platform.deepseek.com/top_up"
        if (key.isBlank()) {
            return BalanceResult(false, true, VoiceProvider.DeepSeek.key, error = "未配置 DeepSeek API Key", consoleUrl = consoleUrl)
        }
        return runCatching {
            val (code, body) = httpGet("https://api.deepseek.com/user/balance", key)
            if (code == 401) {
                return@runCatching BalanceResult(false, true, VoiceProvider.DeepSeek.key, error = "API Key 无效", consoleUrl = consoleUrl)
            }
            if (code == 402) {
                return@runCatching BalanceResult(true, true, VoiceProvider.DeepSeek.key, balanceText = "¥0.00", detailText = "余额不足，请充值", consoleUrl = consoleUrl)
            }
            if (code !in 200..299) {
                return@runCatching BalanceResult(false, true, VoiceProvider.DeepSeek.key, error = "查询失败 (HTTP $code)", consoleUrl = consoleUrl)
            }
            val root = JSONObject(body)
            val infos = root.optJSONArray("balance_infos")
            var chosen: JSONObject? = null
            if (infos != null) {
                for (i in 0 until infos.length()) {
                    val item = infos.optJSONObject(i) ?: continue
                    if (chosen == null || item.optString("currency").equals("CNY", ignoreCase = true)) {
                        chosen = item
                    }
                }
            }
            if (chosen == null) {
                val avail = root.optBoolean("is_available", false)
                return@runCatching BalanceResult(
                    ok = true,
                    supported = true,
                    providerKey = VoiceProvider.DeepSeek.key,
                    balanceText = if (avail) "可用" else "¥0.00",
                    consoleUrl = consoleUrl,
                )
            }
            val cur = chosen.optString("currency", "CNY").uppercase(Locale.US)
            val sym = if (cur == "USD") "$" else "¥"
            val total = chosen.optString("total_balance", "0.00")
            val topped = chosen.optString("topped_up_balance", "0.00")
            val granted = chosen.optString("granted_balance", "0.00")
            val parts = buildList {
                if ((topped.toDoubleOrNull() ?: 0.0) > 0.0) add("充值 $sym$topped")
                if ((granted.toDoubleOrNull() ?: 0.0) > 0.0) add("赠送 $sym$granted")
            }
            BalanceResult(
                ok = true,
                supported = true,
                providerKey = VoiceProvider.DeepSeek.key,
                balanceText = "$sym$total",
                detailText = parts.joinToString(" · ").ifBlank { if (root.optBoolean("is_available", true)) "账户状态正常" else "余额已用尽" },
                consoleUrl = consoleUrl,
            )
        }.getOrElse { e ->
            Log.w(TAG, "DeepSeek balance query failed: ${e.message}")
            BalanceResult(false, true, VoiceProvider.DeepSeek.key, error = "网络请求失败", consoleUrl = consoleUrl)
        }
    }

    private fun fetchCustomBalance(baseUrl: String, key: String): BalanceResult {
        if (baseUrl.isBlank() || key.isBlank()) {
            return BalanceResult(false, false, VoiceProvider.Custom.key, detailText = "请先填写自定义 Base URL 与 API Key")
        }
        return runCatching {
            val u = URL(baseUrl.trim())
            val origin = "${u.protocol}://${u.host}${if (u.port > 0) ":${u.port}" else ""}"
            val host = u.host.lowercase(Locale.US)

            // 1) SiliconFlow (api.siliconflow.cn)
            if (host.contains("siliconflow")) {
                val (code, body) = httpGet("$origin/v1/user/info", key)
                if (code in 200..299) {
                    val data = JSONObject(body).optJSONObject("data")
                    val total = data?.optString("totalBalance").orEmpty().ifBlank { data?.optString("balance").orEmpty() }
                    val charge = data?.optString("chargeBalance").orEmpty()
                    val gift = data?.optString("balance").orEmpty()
                    if (total.isNotBlank()) {
                        val detail = buildList {
                            if ((charge.toDoubleOrNull() ?: 0.0) > 0.0) add("充值 ¥$charge")
                            if ((gift.toDoubleOrNull() ?: 0.0) > 0.0) add("赠送 ¥$gift")
                        }.joinToString(" · ")
                        return@runCatching BalanceResult(true, true, VoiceProvider.Custom.key, balanceText = "¥$total", detailText = detail)
                    }
                }
            }

            // 2) OpenRouter (openrouter.ai)
            if (host.contains("openrouter.ai")) {
                val (code, body) = httpGet("https://openrouter.ai/api/v1/credits", key)
                if (code in 200..299) {
                    val data = JSONObject(body).optJSONObject("data")
                    if (data != null) {
                        val total = data.optDouble("total_credits", 0.0)
                        val used = data.optDouble("total_usage", 0.0)
                        val rem = (total - used).coerceAtLeast(0.0)
                        return@runCatching BalanceResult(
                            true, true, VoiceProvider.Custom.key,
                            balanceText = String.format(Locale.US, "$%.2f", rem),
                            detailText = String.format(Locale.US, "总额 $%.2f · 已用 $%.2f", total, used),
                        )
                    }
                }
            }

            // 3) OneAPI / NewAPI / standard OpenAI relay (/v1/dashboard/billing/subscription)
            val (subCode, subBody) = httpGet("$origin/v1/dashboard/billing/subscription", key)
            if (subCode in 200..299) {
                val sub = JSONObject(subBody)
                val limit = sub.optDouble("hard_limit_usd", -1.0)
                if (limit >= 0.0) {
                    val (useCode, useBody) = httpGet("$origin/v1/dashboard/billing/usage", key)
                    val usedUsd = if (useCode in 200..299) {
                        JSONObject(useBody).optDouble("total_usage", 0.0) / 100.0
                    } else 0.0
                    val rem = (limit - usedUsd).coerceAtLeast(0.0)
                    return@runCatching BalanceResult(
                        true, true, VoiceProvider.Custom.key,
                        balanceText = String.format(Locale.US, "$%.2f", rem),
                        detailText = String.format(Locale.US, "总额 $%.2f · 已用 $%.2f", limit, usedUsd),
                    )
                }
            }

            BalanceResult(true, false, VoiceProvider.Custom.key, detailText = "该自定义接口未开放余额查询")
        }.getOrElse { e ->
            Log.w(TAG, "Custom balance query failed: ${e.message}")
            BalanceResult(true, false, VoiceProvider.Custom.key, detailText = "该自定义接口暂不支持余额查询")
        }
    }

    private fun httpGet(urlStr: String, bearerKey: String): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 6_000
            setRequestProperty("Authorization", "Bearer $bearerKey")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Connection", "close")
        }
        return try {
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }
}
