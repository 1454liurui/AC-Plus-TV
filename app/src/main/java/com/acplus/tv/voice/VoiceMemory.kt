package com.acplus.tv.voice

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray

/**
 * Persistent long-term memory for AC+ Voice Assistant.
 * Lets the user teach the TV habits once (e.g. "AfuseKtV 播放中需要连续按两次返回才能退出"),
 * persisted across sessions and TV reboots and automatically injected into the system prompt.
 */
object VoiceMemory {
    private const val PREFS = "voice_memory"
    private const val KEY_NOTES = "notes"
    private const val KEY_SEEDED = "seeded_v1"
    private const val MAX_NOTES = 30

    private val DEFAULT_NOTES = listOf(
        "即时遥控与播放操作（上一曲、下一曲、暂停、继续播放、快进、快退、调音量、调亮度、返回、回桌面、方向键、打开应用、点击画面项）直接调用工具静默执行，不需要废话解释或播报。",
        "在第三方视频播放器全屏播放中，如果用户说返回/退出播放，优先连续按两次返回（dpad(['back','back'])）确保直接退出播放。",
    )

    private lateinit var app: Context
    @Volatile private var started = false
    private val notes = ArrayList<String>()

    @Synchronized
    fun init(context: Context) {
        if (started) return
        app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_NOTES, null)
        if (!raw.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty()) notes.add(s)
                }
            }
        }
        if (!prefs.getBoolean(KEY_SEEDED, false)) {
            for (d in DEFAULT_NOTES) {
                if (d !in notes) notes.add(d)
            }
            prefs.edit { putBoolean(KEY_SEEDED, true) }
            started = true
            persist()
            return
        }
        started = true
    }

    @Synchronized
    fun all(): List<String> = notes.toList()

    @Synchronized
    fun save(note: String): String {
        val clean = note.trim().take(160)
        if (clean.isEmpty()) return "空记忆未保存"
        if (clean !in notes) {
            notes.add(clean)
            while (notes.size > MAX_NOTES) notes.removeAt(0)
            persist()
        }
        return "已永久记住：$clean"
    }

    @Synchronized
    fun forget(keyword: String): String {
        val q = keyword.trim().lowercase()
        if (q.isEmpty()) return "请说明要忘记的内容"
        val before = notes.size
        notes.removeAll { it.lowercase().contains(q) }
        if (notes.size != before) {
            persist()
            return "已忘记与「$keyword」相关的 ${before - notes.size} 条记忆"
        }
        return "没有找到与「$keyword」相关的记忆"
    }

    private fun persist() {
        if (!started) return
        val arr = JSONArray()
        notes.forEach { arr.put(it) }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_NOTES, arr.toString())
        }
    }
}
