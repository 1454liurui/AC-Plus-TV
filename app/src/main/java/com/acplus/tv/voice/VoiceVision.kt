package com.acplus.tv.voice

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Universal Global Screen Recognition (全局识屏) for AC+ TV Launcher:
 * Works across EVERY Android TV app (YouTube Cobalt, Netflix, Bilibili, AfuseKtV, games, etc.).
 * Captures a 720p compressed screenshot (~60 KB, discarded immediately after request),
 * sends it to a free Vision-Language Model (SiliconFlow Qwen2.5-VL-7B-Instruct in China mainland
 * or Google Gemini 2.5 Flash internationally), and either taps exact grounded coordinates on screen
 * or answers visual questions about what's on the TV.
 */
object VoiceVision {
    private const val TAG = "VoiceVision"
    private const val DASHSCOPE_CHAT_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
    private const val DOUBAO_CHAT_URL = "https://ark.cn-beijing.volces.com/api/v3/chat/completions"
    private const val DEEPSEEK_CHAT_URL = "https://api.deepseek.com/chat/completions"

    private const val VISION_PROMPT =
        "You are a precision visual screen analyzer for Android TV, projectors, and set-top boxes. " +
            "Inspect the full-screen TV screenshot and output STRICT raw JSON only (no Markdown fences, no extra text):\n" +
            "0) Ignore the slim translucent voice assistant status bar pinned to the very bottom edge (luminous orb + transcript/status text). " +
            "It is a system overlay, NOT part of the foreground app—never treat it as a search box, input field, or button.\n" +
            "1) Report page state accurately and never invent coordinates: " +
            "if the screen is still loading (spinner, skeleton, or media detail page without rendered action buttons yet), " +
            "output {\"action\":\"answer\",\"reply\":\"<concise status in user's language>\"}. " +
            "If an on-screen soft keyboard is open and obstructing content or capturing focus, " +
            "output {\"action\":\"dpad\",\"moves\":[\"back\"],\"reply\":\"<concise status>\"} to dismiss it first.\n" +
            "2) Act directly when the target element is clearly visible (do not merely describe where it is; tolerate homophones): " +
            "Android TV is D-pad/focus-driven—if the target button or card already has a visible focus highlight/border, " +
            "immediately output {\"action\":\"dpad\",\"moves\":[\"ok\"],\"reply\":\"<concise result>\"}; " +
            "if focus is clearly on another item with an obvious grid path, output {\"action\":\"dpad\",\"moves\":[\"left\",\"ok\"],\"reply\":\"<concise result>\"}; " +
            "otherwise, if the target button/icon location is unambiguous, output {\"action\":\"tap\",\"x\":0..1000,\"y\":0..1000,\"reply\":\"<concise result>\"} " +
            "(0-1000 normalized integers; never tap blank background or the bottom overlay bar).\n" +
            "3) For pure visual Q&A or listing visible items, output {\"action\":\"answer\",\"reply\":\"<1-2 concise sentences in user's language>\"}."

    fun analyzeAndAct(context: Context, userQuery: String): String {
        val raw = VoiceAccessibilityService.captureScreenBitmap(context)
            ?: return "截屏失败，请确认无障碍服务已开启"

        val screenW = raw.width
        val screenH = raw.height
        val jpegBytes = encode720pJpeg(raw)
        raw.recycle()
        if (jpegBytes == null || jpegBytes.size < 512) return "截屏编码失败"

        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        Log.i(TAG, "vision screenshot ${screenW}x${screenH} -> ${jpegBytes.size / 1024}KB for: $userQuery")

        // Strictly isolated per selected provider: domestic providers NEVER call Google Gemini!
        val rawResp = runCatching {
            when (VoiceConfig.provider) {
                VoiceProvider.DashScope -> callOpenAiVision(
                    urlStr = DASHSCOPE_CHAT_URL,
                    key = VoiceConfig.dashscopeKey,
                    candidates = VoiceModelDiscovery.dashScopeCandidates(VoiceModelDiscovery.Role.Vision, VoiceConfig.dashscopeKey),
                    b64Jpeg = b64,
                    userQuery = userQuery,
                    disableThinking = true,
                    trackProvider = VoiceProvider.DashScope,
                )
                VoiceProvider.Doubao -> {
                    val custom = VoiceConfig.doubaoModel
                    val models = buildList {
                        if (custom.isNotBlank()) add(custom)
                        add("doubao-seed-2-1-lite-261215")
                        add("doubao-seed-2-2-turbo-261215")
                        add("doubao-seed-1-6-flash-250828")
                        add("doubao-1-5-vision-lite-250315")
                    }.distinct()
                    callOpenAiVision(
                        urlStr = DOUBAO_CHAT_URL,
                        key = VoiceConfig.doubaoKey,
                        candidates = models,
                        b64Jpeg = b64,
                        userQuery = userQuery,
                        disableThinking = true,
                    )
                }
                VoiceProvider.Custom -> callOpenAiVision(
                    urlStr = VoiceConfig.resolvedCustomChatUrl(),
                    key = VoiceConfig.customKey,
                    candidates = listOf(VoiceConfig.customModel).filter { it.isNotBlank() },
                    b64Jpeg = b64,
                    userQuery = userQuery,
                    disableThinking = false,
                )
                VoiceProvider.Gemini -> callGeminiVision(b64, userQuery)
                VoiceProvider.DeepSeek -> callOpenAiVision(
                    urlStr = DEEPSEEK_CHAT_URL,
                    key = VoiceConfig.deepseekKey,
                    candidates = VoiceModelDiscovery.deepSeekVisionCandidates(VoiceConfig.deepseekKey),
                    b64Jpeg = b64,
                    userQuery = userQuery,
                    disableThinking = true,
                    trackProvider = VoiceProvider.DeepSeek,
                )
            }
        }.getOrElse { e ->
            Log.w(TAG, "vision call failed", e)
            return "识屏请求失败：${e.message}"
        }

        return parseAndExecute(context, rawResp, screenW, screenH)
    }

    private fun encode720pJpeg(src: Bitmap): ByteArray? {
        return runCatching {
            val targetW = 960
            val scaled = if (src.width > targetW) {
                val targetH = (src.height * targetW / src.width).coerceAtLeast(1)
                Bitmap.createScaledBitmap(src, targetW, targetH, true)
            } else {
                src
            }
            val out = ByteArrayOutputStream(48 * 1024)
            scaled.compress(Bitmap.CompressFormat.JPEG, 68, out)
            if (scaled !== src) scaled.recycle()
            out.toByteArray()
        }.getOrNull()
    }

    private fun callOpenAiVision(
        urlStr: String,
        key: String,
        candidates: List<String>,
        b64Jpeg: String,
        userQuery: String,
        disableThinking: Boolean,
        trackProvider: VoiceProvider? = null,
    ): String {
        val contentArr = JSONArray()
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject()
                            .put("url", "data:image/jpeg;base64,$b64Jpeg")
                            .put("detail", "auto"),
                    ),
            )
            .put(
                JSONObject()
                    .put("type", "text")
                    .put("text", "$VISION_PROMPT\n\n用户指令：$userQuery"),
            )

        var lastErr = "HTTP 400"
        for (model in candidates) {
            var attemptDisableThinking = disableThinking
            while (true) {
                val payload = JSONObject()
                    .put("model", model)
                    .put(
                        "messages",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("content", contentArr),
                        ),
                    )
                    .put("temperature", 0.1)
                    .put("max_tokens", 256)
                var sentThinkingFlag = false
                if (attemptDisableThinking) {
                    if (model.contains("qwen", ignoreCase = true)) {
                        payload.put("enable_thinking", false)
                        sentThinkingFlag = true
                    } else if (
                        model.contains("deepseek", ignoreCase = true) ||
                        model.contains("seed", ignoreCase = true) ||
                        model.contains("doubao", ignoreCase = true)
                    ) {
                        payload.put("thinking", JSONObject().put("type", "disabled"))
                        sentThinkingFlag = true
                    }
                }

                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8_000
                    readTimeout = 18_000
                    doOutput = true
                    setRequestProperty("Connection", "close")
                    setRequestProperty("Authorization", "Bearer $key")
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                val code: Int
                val body: String
                try {
                    conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                    code = conn.responseCode
                    body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                } finally {
                    conn.disconnect()
                }

                if (code in 200..299) {
                    if (trackProvider != null) {
                        VoiceModelDiscovery.markWinner(trackProvider, VoiceModelDiscovery.Role.Vision, model)
                    }
                    val root = JSONObject(body)
                    val usage = root.optJSONObject("usage")
                    val tokInfo = if (usage != null) {
                        val pt = usage.optInt("prompt_tokens")
                        val ct = usage.optInt("completion_tokens")
                        VoiceUsage.recordLlmUsage(pt, ct)
                        " tokens=$pt+$ct"
                    } else ""
                    Log.i(TAG, "Vision succeeded with model=$model$tokInfo")
                    return root
                        .optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("message")?.optString("content", "")
                        ?.trim().orEmpty()
                }
                Log.w(TAG, "Vision HTTP $code (model=$model): $body")
                if (body.contains("Arrearage", ignoreCase = true) || body.contains("overdue-payment", ignoreCase = true)) {
                    error("账号已欠费，请前往平台充值")
                }
                if (code == 400 && sentThinkingFlag && body.contains("thinking", ignoreCase = true)) {
                    attemptDisableThinking = false
                    continue
                }
                lastErr = "HTTP $code"
                if (code == 400 || code == 403 || code == 404 || code == 429) {
                    if (trackProvider != null) {
                        VoiceModelDiscovery.markFailed(trackProvider, VoiceModelDiscovery.Role.Vision, model)
                    }
                    break
                }
                error(lastErr)
            }
        }
        error(lastErr)
    }

    private fun callGeminiVision(b64Jpeg: String, userQuery: String): String {
        val candidates = VoiceModelDiscovery.geminiVisionCandidates(VoiceConfig.geminiKey)
        val parts = JSONArray()
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/jpeg").put("data", b64Jpeg),
                ),
            )
            .put(JSONObject().put("text", "$VISION_PROMPT\n\n用户指令：$userQuery"))

        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("maxOutputTokens", 180)
                    .put("thinkingConfig", JSONObject().put("thinkingBudget", 0)),
            )

        var lastErr = "HTTP 404"
        for (model in candidates) {
            val urlStr =
                "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${VoiceConfig.geminiKey}"
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            try {
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code in 200..299) {
                    VoiceModelDiscovery.markWinner(VoiceProvider.Gemini, VoiceModelDiscovery.Role.Vision, model)
                    Log.i(TAG, "Gemini Vision succeeded with model=$model")
                    return JSONObject(body)
                        .optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts")
                        ?.optJSONObject(0)?.optString("text", "")
                        ?.trim().orEmpty()
                }
                Log.w(TAG, "Gemini Vision HTTP $code (model=$model): $body")
                lastErr = "HTTP $code"
                if (code == 400 || code == 404 || code == 429) {
                    VoiceModelDiscovery.markFailed(VoiceProvider.Gemini, VoiceModelDiscovery.Role.Vision, model)
                    continue
                }
                error(lastErr)
            } finally {
                conn.disconnect()
            }
        }
        error(lastErr)
    }

    private fun parseAndExecute(context: Context, raw: String, screenW: Int, screenH: Int): String {
        Log.i(TAG, "vision raw: $raw")
        val jsonStr = Regex("\\{[\\s\\S]*\\}").find(raw)?.value
        if (jsonStr != null) {
            val obj = runCatching { JSONObject(jsonStr) }.getOrNull()
            if (obj != null) {
                val action = obj.optString("action", "answer").lowercase()
                val reply = obj.optString("reply", "").trim()
                if (action == "dpad") {
                    val arr = obj.optJSONArray("moves")
                    if (arr != null && arr.length() > 0) {
                        val cmds = ArrayList<String>(arr.length() * 2)
                        for (i in 0 until arr.length().coerceAtMost(12)) {
                            val code = when (arr.optString(i).trim().lowercase()) {
                                "up" -> 19
                                "down" -> 20
                                "left" -> 21
                                "right" -> 22
                                "ok", "center", "enter", "select" -> 23
                                "back" -> 4
                                else -> -1
                            }
                            if (code > 0) {
                                if (cmds.isNotEmpty()) cmds.add("sleep 0.14")
                                cmds.add("input keyevent $code")
                            }
                        }
                        if (cmds.isNotEmpty()) {
                            Log.i(TAG, "vision dpad: ${cmds.joinToString(" && ")}")
                            val ok = runCatching {
                                com.acplus.tv.LocalAdbGrants.runShellSync(context, cmds.joinToString(" && "))
                                true
                            }.getOrDefault(false)
                            return if (ok) reply.ifBlank { "已执行操作" } else "遥控指令执行失败"
                        }
                    }
                }
                if (action == "tap") {
                    val nx = obj.optInt("x", -1)
                    val ny = obj.optInt("y", -1)
                    if (nx in 0..1000 && ny in 0..1000) {
                        val px = (nx * screenW / 1000).coerceIn(1, screenW - 1)
                        val py = (ny * screenH / 1000).coerceIn(1, screenH - 1)
                        Log.i(TAG, "vision tap ($nx,$ny) -> (${px}px,${py}px)")
                        val ok = VoiceAccessibilityService.tapAt(context, px, py)
                        return if (ok) reply.ifBlank { "已点击目标位置" } else "点击屏幕坐标失败"
                    }
                }
                if (reply.isNotBlank()) return reply
            }
        }
        return raw.replace(Regex("```[a-z]*|```"), "").trim().ifBlank { "没看清当前画面内容" }
    }
}
