package com.acplus.tv.voice

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

enum class VoiceProvider(val key: String) {
    DashScope("dashscope"),
    Doubao("doubao"),
    DeepSeek("deepseek"),
    Custom("custom"),
    Gemini("gemini");

    companion object {
        fun of(key: String?): VoiceProvider =
            entries.firstOrNull { it.key == key } ?: DashScope
    }
}

object VoiceConfig {
    private const val PREFS = "voice_assistant"
    private lateinit var app: Context
    @Volatile private var started = false

    var provider by mutableStateOf(VoiceProvider.DashScope); private set
    var dashscopeKey by mutableStateOf(""); private set
    var doubaoKey by mutableStateOf(""); private set
    var doubaoModel by mutableStateOf(""); private set
    var deepseekKey by mutableStateOf(""); private set
    var customBaseUrl by mutableStateOf(""); private set
    var customKey by mutableStateOf(""); private set
    var customModel by mutableStateOf(""); private set
    var xfAppId by mutableStateOf(""); private set
    var xfApiKey by mutableStateOf(""); private set
    var xfApiSecret by mutableStateOf(""); private set
    var ttsVoice by mutableStateOf("zh-CN-YunxiNeural"); private set
    var geminiKey by mutableStateOf(""); private set
    var wakeWord by mutableStateOf(""); private set

    val hasIflytekAsr: Boolean
        get() = xfAppId.isNotBlank() && xfApiKey.isNotBlank() && xfApiSecret.isNotBlank()

    val isConfigured: Boolean
        get() = when (provider) {
            VoiceProvider.DashScope -> dashscopeKey.isNotBlank()
            VoiceProvider.Doubao -> doubaoKey.isNotBlank()
            VoiceProvider.DeepSeek -> deepseekKey.isNotBlank()
            VoiceProvider.Custom -> customBaseUrl.isNotBlank() && customKey.isNotBlank() && customModel.isNotBlank()
            VoiceProvider.Gemini -> geminiKey.isNotBlank()
        }

    fun resolvedCustomChatUrl(): String {
        val raw = customBaseUrl.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        return if (raw.endsWith("/chat/completions")) raw else "$raw/chat/completions"
    }

    @Synchronized
    fun init(context: Context) {
        if (started) return
        app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        provider = VoiceProvider.of(p.getString("provider", null))
        dashscopeKey = p.getString("dashscope_key", "").orEmpty().trim()
        doubaoKey = p.getString("doubao_key", "").orEmpty().trim()
        doubaoModel = p.getString("doubao_model", "").orEmpty().trim()
        deepseekKey = p.getString("deepseek_key", "").orEmpty().trim()
        customBaseUrl = p.getString("custom_base_url", "").orEmpty().trim()
        customKey = p.getString("custom_key", "").orEmpty().trim()
        customModel = p.getString("custom_model", "").orEmpty().trim()
        xfAppId = p.getString("xf_appid", "").orEmpty().trim()
        xfApiKey = p.getString("xf_apikey", "").orEmpty().trim()
        xfApiSecret = p.getString("xf_apisecret", "").orEmpty().trim()
        ttsVoice = p.getString("tts_voice", "zh-CN-YunxiNeural").orEmpty().ifBlank { "zh-CN-YunxiNeural" }
        geminiKey = p.getString("gemini_key", "").orEmpty().trim()
        wakeWord = p.getString("wake_word", "").orEmpty().trim()
        started = true
    }

    fun update(
        provider: VoiceProvider = this.provider,
        dashscopeKey: String? = null,
        doubaoKey: String? = null,
        doubaoModel: String? = null,
        deepseekKey: String? = null,
        customBaseUrl: String? = null,
        customKey: String? = null,
        customModel: String? = null,
        xfAppId: String? = null,
        xfApiKey: String? = null,
        xfApiSecret: String? = null,
        ttsVoice: String? = null,
        geminiKey: String? = null,
        wakeWord: String? = null,
    ) {
        if (!started) return
        this.provider = provider
        if (dashscopeKey != null) this.dashscopeKey = dashscopeKey.trim()
        if (doubaoKey != null) this.doubaoKey = doubaoKey.trim()
        if (doubaoModel != null) this.doubaoModel = doubaoModel.trim()
        if (deepseekKey != null) this.deepseekKey = deepseekKey.trim()
        if (customBaseUrl != null) this.customBaseUrl = customBaseUrl.trim()
        if (customKey != null) this.customKey = customKey.trim()
        if (customModel != null) this.customModel = customModel.trim()
        if (xfAppId != null) this.xfAppId = xfAppId.trim()
        if (xfApiKey != null) this.xfApiKey = xfApiKey.trim()
        if (xfApiSecret != null) this.xfApiSecret = xfApiSecret.trim()
        if (xfAppId != null || xfApiKey != null || xfApiSecret != null) {
            VoiceIflytekAsr.resetQuotaCooldown()
        }
        if (ttsVoice != null && ttsVoice.isNotBlank()) this.ttsVoice = ttsVoice.trim()
        if (geminiKey != null) this.geminiKey = geminiKey.trim()
        if (wakeWord != null) this.wakeWord = wakeWord.trim()

        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString("provider", this@VoiceConfig.provider.key)
            putString("dashscope_key", this@VoiceConfig.dashscopeKey)
            putString("doubao_key", this@VoiceConfig.doubaoKey)
            putString("doubao_model", this@VoiceConfig.doubaoModel)
            putString("deepseek_key", this@VoiceConfig.deepseekKey)
            putString("custom_base_url", this@VoiceConfig.customBaseUrl)
            putString("custom_key", this@VoiceConfig.customKey)
            putString("custom_model", this@VoiceConfig.customModel)
            putString("xf_appid", this@VoiceConfig.xfAppId)
            putString("xf_apikey", this@VoiceConfig.xfApiKey)
            putString("xf_apisecret", this@VoiceConfig.xfApiSecret)
            putString("tts_voice", this@VoiceConfig.ttsVoice)
            putString("gemini_key", this@VoiceConfig.geminiKey)
            putString("wake_word", this@VoiceConfig.wakeWord)
        }
    }
}
