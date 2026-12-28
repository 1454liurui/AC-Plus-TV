package com.acplus.tv.voice

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight dynamic `/models` discovery for Alibaba DashScope and Google Gemini.
 * Ensures AC+ automatically adapts when upstream releases newer models or retires older IDs,
 * without hardcoding fragile model names.
 */
internal object VoiceModelDiscovery {
    private const val TAG = "VoiceModelDiscovery"
    private const val DASHSCOPE_MODELS_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1/models"
    private const val DEEPSEEK_MODELS_URL = "https://api.deepseek.com/models"
    private const val GEMINI_MODELS_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val CACHE_TTL_MS = 60 * 60 * 1000L
    private const val FAIL_COOLDOWN_MS = 10 * 60 * 1000L

    enum class Role { Chat, Vision }

    @Volatile private var dashModels: List<String> = emptyList()
    @Volatile private var dashCachedAt: Long = 0L
    @Volatile private var deepSeekModels: List<String> = emptyList()
    @Volatile private var deepSeekCachedAt: Long = 0L
    @Volatile private var geminiModels: List<String> = emptyList()
    @Volatile private var geminiCachedAt: Long = 0L

    private val winners = ConcurrentHashMap<String, String>()
    private val failedUntil = ConcurrentHashMap<String, Long>()

    fun markWinner(provider: VoiceProvider, role: Role, modelId: String) {
        val k = "${provider.key}:${role.name}"
        winners[k] = modelId
        failedUntil.remove("${provider.key}:$modelId")
    }

    fun markFailed(provider: VoiceProvider, role: Role, modelId: String) {
        val k = "${provider.key}:${role.name}"
        if (winners[k] == modelId) winners.remove(k)
        failedUntil["${provider.key}:$modelId"] = System.currentTimeMillis() + FAIL_COOLDOWN_MS
    }

    fun dashScopeCandidates(role: Role, apiKey: String): List<String> {
        ensureDashScopeLoaded(apiKey)
        val now = System.currentTimeMillis()
        val live = dashModels.filter { (failedUntil["dashscope:$it"] ?: 0L) <= now }
        val ranked = when (role) {
            Role.Chat -> live
                .filter { id ->
                    val l = id.lowercase()
                    l.startsWith("qwen") &&
                        !l.contains("-vl") && !l.contains("omni") && !l.contains("audio") &&
                        !l.contains("asr") && !l.contains("tts") && !l.contains("embed") &&
                        !l.contains("coder") && !l.contains("math") && !l.contains("mt") &&
                        !l.contains("image") && !l.contains("ocr")
                }
                .sortedBy { scoreDashChat(it) }
                .take(6)

            Role.Vision -> live
                .filter { id ->
                    val l = id.lowercase()
                    (l.contains("-vl") || l.startsWith("qwen3.5-")) &&
                        !l.contains("ocr") && !l.contains("video")
                }
                .sortedBy { scoreDashVision(it) }
                .take(6)
        }
        val fallback = when (role) {
            Role.Chat -> listOf("qwen-plus", "qwen-flash", "qwen-turbo")
            Role.Vision -> listOf("qwen3-vl-flash", "qwen3-vl-plus", "qwen3.5-plus")
        }.filter { (failedUntil["dashscope:$it"] ?: 0L) <= now }

        val out = LinkedHashSet<String>()
        winners["dashscope:${role.name}"]?.takeIf { (failedUntil["dashscope:$it"] ?: 0L) <= now }?.let { out.add(it) }
        out.addAll(ranked)
        out.addAll(fallback)
        return out.toList()
    }

    fun deepSeekVisionCandidates(apiKey: String): List<String> {
        val now = System.currentTimeMillis()
        val out = LinkedHashSet<String>()
        winners["deepseek:${Role.Vision.name}"]?.takeIf { (failedUntil["deepseek:$it"] ?: 0L) <= now }?.let { out.add(it) }
        if ((failedUntil["deepseek:deepseek-flash"] ?: 0L) <= now) {
            out.add("deepseek-flash")
        }
        // Only hit /models if deepseek-flash failed or cache is empty on fallback, keeping normal path zero-latency
        ensureDeepSeekLoaded(apiKey)
        val discovered = deepSeekModels
            .filter { (failedUntil["deepseek:$it"] ?: 0L) <= now }
            .filter { id ->
                val l = id.lowercase()
                (l.contains("flash") || l.contains("vision") || l.contains("-vl")) &&
                    !l.contains("reasoner")
            }
            .sortedBy { if (it.equals("deepseek-flash", ignoreCase = true)) 0 else 1 }
        out.addAll(discovered)
        if (out.isEmpty()) out.add("deepseek-flash")
        return out.toList()
    }

    @Synchronized
    private fun ensureDeepSeekLoaded(apiKey: String) {
        val now = System.currentTimeMillis()
        if (deepSeekModels.isNotEmpty() && now - deepSeekCachedAt < CACHE_TTL_MS) return
        if (apiKey.isBlank()) return
        runCatching {
            val conn = (URL(DEEPSEEK_MODELS_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 6_000
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            try {
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val data = JSONObject(body).optJSONArray("data") ?: return@runCatching
                    val list = ArrayList<String>(data.length())
                    for (i in 0 until data.length()) {
                        val id = data.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                        if (id.isNotEmpty()) list.add(id)
                    }
                    if (list.isNotEmpty()) {
                        deepSeekModels = list
                        deepSeekCachedAt = now
                        Log.i(TAG, "discovered ${list.size} live DeepSeek models")
                    }
                }
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w(TAG, "DeepSeek /models fetch failed: ${it.message}") }
    }

    fun geminiVisionCandidates(apiKey: String): List<String> {
        ensureGeminiLoaded(apiKey)
        val now = System.currentTimeMillis()
        val live = geminiModels
            .filter { (failedUntil["gemini:$it"] ?: 0L) <= now }
            .filter { id ->
                val l = id.lowercase()
                l.startsWith("gemini-") && l.contains("flash") &&
                    !l.contains("tts") && !l.contains("audio") && !l.contains("image-gen") &&
                    !l.contains("embedding") && !l.contains("exp")
            }
            .sortedBy { scoreGeminiVision(it) }
            .take(5)
        val fallback = listOf("gemini-3.5-flash-lite", "gemini-3.5-flash", "gemini-2.5-flash")
            .filter { (failedUntil["gemini:$it"] ?: 0L) <= now }

        val out = LinkedHashSet<String>()
        winners["gemini:${Role.Vision.name}"]?.takeIf { (failedUntil["gemini:$it"] ?: 0L) <= now }?.let { out.add(it) }
        out.addAll(live)
        out.addAll(fallback)
        return out.toList()
    }

    @Synchronized
    private fun ensureDashScopeLoaded(apiKey: String) {
        val now = System.currentTimeMillis()
        if (dashModels.isNotEmpty() && now - dashCachedAt < CACHE_TTL_MS) return
        if (apiKey.isBlank()) return
        runCatching {
            val conn = (URL(DASHSCOPE_MODELS_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 6_000
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            try {
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val data = JSONObject(body).optJSONArray("data") ?: return@runCatching
                    val list = ArrayList<String>(data.length())
                    for (i in 0 until data.length()) {
                        val id = data.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                        if (id.isNotEmpty()) list.add(id)
                    }
                    if (list.isNotEmpty()) {
                        dashModels = list
                        dashCachedAt = now
                        Log.i(TAG, "discovered ${list.size} live DashScope models")
                    }
                }
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w(TAG, "DashScope /models fetch failed: ${it.message}") }
    }

    @Synchronized
    private fun ensureGeminiLoaded(apiKey: String) {
        val now = System.currentTimeMillis()
        if (geminiModels.isNotEmpty() && now - geminiCachedAt < CACHE_TTL_MS) return
        if (apiKey.isBlank()) return
        runCatching {
            val conn = (URL("$GEMINI_MODELS_URL?key=$apiKey").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 8_000
            }
            try {
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val arr = JSONObject(body).optJSONArray("models") ?: return@runCatching
                    val list = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val methods = obj.optJSONArray("supportedGenerationMethods")
                        var supportsGen = false
                        if (methods != null) {
                            for (j in 0 until methods.length()) {
                                if (methods.optString(j) == "generateContent") {
                                    supportsGen = true
                                    break
                                }
                            }
                        }
                        if (!supportsGen) continue
                        val id = obj.optString("name", "").removePrefix("models/").trim()
                        if (id.isNotEmpty()) list.add(id)
                    }
                    if (list.isNotEmpty()) {
                        geminiModels = list
                        geminiCachedAt = now
                        Log.i(TAG, "discovered ${list.size} live Gemini models")
                    }
                }
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w(TAG, "Gemini /models fetch failed: ${it.message}") }
    }

    private fun scoreDashChat(id: String): Int {
        val l = id.lowercase()
        return when {
            l == "qwen-plus" -> 0
            l == "qwen3.5-plus" -> 1
            l == "qwen-flash" -> 2
            l == "qwen-turbo" -> 3
            l.startsWith("qwen-plus-") -> 5
            l.startsWith("qwen-flash-") -> 6
            l.startsWith("qwen-turbo-") -> 7
            l.contains("plus") -> 12
            l.contains("flash") -> 15
            l.contains("turbo") -> 18
            else -> 40
        }
    }

    private fun scoreDashVision(id: String): Int {
        val l = id.lowercase()
        return when {
            l == "qwen3-vl-flash" -> 0
            l == "qwen3-vl-plus" -> 1
            l == "qwen3.5-plus" -> 2
            l.startsWith("qwen4-vl") -> 3
            l.startsWith("qwen3-vl-flash-") -> 4
            l.startsWith("qwen3-vl-plus-") -> 5
            l.contains("-vl-flash") -> 8
            l.contains("-vl-plus") -> 10
            l.contains("-vl") -> 20
            else -> 40
        }
    }

    private fun scoreGeminiVision(id: String): Int {
        val l = id.lowercase()
        // Prefer highest generation flash-lite / flash (4.x > 3.5 > 3.x > 2.5)
        val genBonus = when {
            l.startsWith("gemini-4") -> 0
            l.startsWith("gemini-3.5") -> 10
            l.startsWith("gemini-3") -> 20
            l.startsWith("gemini-2.5") -> 30
            else -> 50
        }
        val tierBonus = when {
            l.endsWith("-flash-lite") -> 0
            l.endsWith("-flash") -> 1
            l.contains("flash-lite") -> 2
            l.contains("flash") -> 3
            else -> 8
        }
        return genBonus + tierBonus
    }
}
