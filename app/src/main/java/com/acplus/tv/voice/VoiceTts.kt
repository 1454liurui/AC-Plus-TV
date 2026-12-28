package com.acplus.tv.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

/**
 * Natural neural TTS engine for Android TV (zero .so bloat, zero robotic Baidu TTS):
 * 1) Microsoft Edge Neural TTS (zh-CN-XiaoxiaoNeural via v2 Sec-MS-GEC WebSocket + local MP3 cache)
 * 2) iFlytek Online TTS WebSocket (reuses user's existing iFlytek credentials if Edge fails)
 * 3) Android System TextToSpeech (offline fallback if available)
 */
object VoiceTts {
    private const val TAG = "VoiceTts"
    private const val EDGE_VOICE_ZH = "zh-CN-YunxiNeural"
    private const val EDGE_VOICE_EN = "en-US-AndrewNeural"

    private lateinit var app: Context
    private var sysTts: TextToSpeech? = null
    @Volatile private var sysTtsReady = false
    @Volatile var isAudioPlaying: Boolean = false
        private set
    @Volatile private var activePlayer: MediaPlayer? = null
    @Volatile private var activeFinish: (() -> Unit)? = null
    @Volatile private var edgeDisabledUntil: Long = 0L
    private val cancelled = AtomicBoolean(false)

    fun init(context: Context) {
        app = context.applicationContext
        runCatching {
            sysTts = TextToSpeech(app) { status ->
                sysTtsReady = (status == TextToSpeech.SUCCESS)
                if (sysTtsReady) {
                    sysTts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    sysTts?.language = Locale.getDefault()
                }
            }
        }
    }

    fun stop() {
        cancelled.set(true)
        isAudioPlaying = false
        runCatching { activePlayer?.stop() }
        runCatching { activePlayer?.release() }
        activePlayer = null
        activeFinish?.invoke()
        activeFinish = null
        if (sysTtsReady) runCatching { sysTts?.stop() }
    }

    suspend fun speakAndWait(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        cancelled.set(false)

        // Tier 1: Microsoft Edge Neural TTS (Xiaoxiao, zero API key, natural human voice)
        if (System.currentTimeMillis() >= edgeDisabledUntil && speakViaEdge(clean)) return
        if (cancelled.get()) return

        // Tier 2: iFlytek Online TTS (reuses iFlytek AppID/APIKey/APISecret if configured)
        if (VoiceConfig.hasIflytekAsr && speakViaIflytek(clean)) return
        if (cancelled.get()) return

        // Tier 3: System Android TTS if available
        if (sysTtsReady) {
            speakViaSystemTts(clean)
        }
    }

    private suspend fun speakViaEdge(text: String): Boolean = withContext(Dispatchers.IO) {
        val clipped = text.take(220)
        val isMostlyAscii = clipped.count { it.code < 128 } > clipped.length * 0.75
        val voice = if (isMostlyAscii) EDGE_VOICE_EN else VoiceConfig.ttsVoice.ifBlank { EDGE_VOICE_ZH }
        val cacheDir = File(app.cacheDir, "voice_tts_cache").apply { mkdirs() }
        val cachedFile = File(cacheDir, "edge2_${voice.hashCode().toUInt().toString(16)}_${clipped.hashCode().toUInt().toString(16)}.mp3")
        if (cachedFile.exists() && cachedFile.length() > 512) {
            return@withContext playMp3File(cachedFile)
        }

        val mp3Bytes = withTimeoutOrNull(7_000L) { fetchEdgeMp3(clipped, voice) }
        if (mp3Bytes == null || mp3Bytes.size < 256 || cancelled.get()) {
            return@withContext false
        }
        cacheAndPrune(cacheDir, cachedFile, mp3Bytes)
        if (cancelled.get()) return@withContext false
        playMp3File(cachedFile)
    }

    private suspend fun fetchEdgeMp3(text: String, voice: String): ByteArray? =
        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val audioOut = ByteArrayOutputStream(24 * 1024)
            val reqId = UUID.randomUUID().toString().replace("-", "")
            val connId = UUID.randomUUID().toString().replace("-", "")
            val gec = EdgeTtsDrm.generateSecMsGecV2()
            val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
                "?TrustedClientToken=${EdgeTtsDrm.TRUSTED_CLIENT_TOKEN}" +
                "&Sec-MS-GEC=$gec" +
                "&Sec-MS-GEC-Version=${EdgeTtsDrm.SEC_MS_GEC_VERSION}" +
                "&ConnectionId=$connId"
            val major = EdgeTtsDrm.CHROMIUM_MAJOR_VERSION
            val headers = mapOf(
                "Pragma" to "no-cache",
                "Cache-Control" to "no-cache",
                "Origin" to "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36 Edg/$major.0.0.0",
                "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
                "Cookie" to "muid=${EdgeTtsDrm.generateMuid()};",
            )
            var wsRef: MiniWebSocket? = null

            fun finish(bytes: ByteArray?) {
                if (done.compareAndSet(false, true)) {
                    wsRef?.close()
                    if (cont.isActive) cont.resume(bytes)
                }
            }

            val ws = MiniWebSocket(
                url = url,
                extraHeaders = headers,
                onOpen = {
                    val cfg = "Content-Type:application/json; charset=utf-8\r\n" +
                        "Path:speech.config\r\n\r\n" +
                        "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}"
                    wsRef?.sendText(cfg)

                    val escaped = escapeXml(text)
                    val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='zh-CN'>" +
                        "<voice name='$voice'><prosody pitch='+0Hz' rate='+6%' volume='+0%'>$escaped</prosody></voice></speak>"
                    val msg = "X-RequestId:$reqId\r\n" +
                        "Content-Type:application/ssml+xml\r\n" +
                        "Path:ssml\r\n\r\n$ssml"
                    wsRef?.sendText(msg)
                },
                onText = { msg ->
                    if (msg.contains("Path:turn.end")) {
                        Log.i(TAG, "Edge Xiaoxiao TTS ok: ${audioOut.size()} bytes")
                        finish(audioOut.toByteArray())
                    }
                },
                onBinary = { data ->
                    if (data.size >= 2) {
                        val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                        val bodyOffset = 2 + headerLen
                        if (bodyOffset < data.size) {
                            audioOut.write(data, bodyOffset, data.size - bodyOffset)
                        }
                    }
                },
                onClosed = { reason ->
                    val bytes = audioOut.toByteArray()
                    if (bytes.size >= 256) {
                        finish(bytes)
                    } else {
                        Log.w(TAG, "Edge TTS failed: $reason")
                        if (reason.contains("403")) {
                            edgeDisabledUntil = System.currentTimeMillis() + 10 * 60 * 1000L
                        }
                        finish(null)
                    }
                },
            )
            wsRef = ws
            cont.invokeOnCancellation {
                if (done.compareAndSet(false, true)) ws.close()
            }
            ws.connectAsync()
        }

    private suspend fun speakViaIflytek(text: String): Boolean = withContext(Dispatchers.IO) {
        val clipped = text.take(220)
        val cacheDir = File(app.cacheDir, "voice_tts_cache").apply { mkdirs() }
        val cachedFile = File(cacheDir, "xf_${clipped.hashCode().toUInt().toString(16)}.mp3")
        if (cachedFile.exists() && cachedFile.length() > 512) {
            return@withContext playMp3File(cachedFile)
        }
        val mp3Bytes = withTimeoutOrNull(7_000L) { fetchIflytekMp3(clipped) }
        if (mp3Bytes == null || mp3Bytes.size < 256 || cancelled.get()) {
            return@withContext false
        }
        cacheAndPrune(cacheDir, cachedFile, mp3Bytes)
        if (cancelled.get()) return@withContext false
        playMp3File(cachedFile)
    }

    private suspend fun fetchIflytekMp3(text: String): ByteArray? =
        suspendCancellableCoroutine { cont ->
            val host = "tts-api.xfyun.cn"
            val path = "/v2/tts"
            val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val date = sdf.format(Date())
            val sigOrigin = "host: $host\ndate: $date\nGET $path HTTP/1.1"
            val mac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(VoiceConfig.xfApiSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            }
            val sig = Base64.encodeToString(mac.doFinal(sigOrigin.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            val authOrigin = "api_key=\"${VoiceConfig.xfApiKey}\", algorithm=\"hmac-sha256\", headers=\"host date request-line\", signature=\"$sig\""
            val auth = Base64.encodeToString(authOrigin.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val url = "wss://$host$path?authorization=${URLEncoder.encode(auth, "UTF-8")}" +
                "&date=${URLEncoder.encode(date, "UTF-8")}&host=$host"

            val done = AtomicBoolean(false)
            val audioOut = ByteArrayOutputStream(24 * 1024)
            var wsRef: MiniWebSocket? = null

            fun finish(bytes: ByteArray?) {
                if (done.compareAndSet(false, true)) {
                    wsRef?.close()
                    if (cont.isActive) cont.resume(bytes)
                }
            }

            val ws = MiniWebSocket(
                url = url,
                onOpen = {
                    val req = JSONObject()
                        .put("common", JSONObject().put("app_id", VoiceConfig.xfAppId))
                        .put(
                            "business",
                            JSONObject()
                                .put("aue", "lame")
                                .put("sfl", 1)
                                .put("vcn", "xiaoyan")
                                .put("speed", 55)
                                .put("tte", "UTF8"),
                        )
                        .put(
                            "data",
                            JSONObject()
                                .put("status", 2)
                                .put("text", Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)),
                        )
                    wsRef?.sendText(req.toString())
                },
                onText = { msg ->
                    runCatching {
                        val root = JSONObject(msg)
                        if (root.optInt("code", -1) != 0) {
                            Log.w(TAG, "iFlytek TTS error: ${root.optString("message")}")
                            finish(null)
                            return@runCatching
                        }
                        val data = root.optJSONObject("data") ?: return@runCatching
                        val audioB64 = data.optString("audio", "")
                        if (audioB64.isNotEmpty()) {
                            audioOut.write(Base64.decode(audioB64, Base64.DEFAULT))
                        }
                        if (data.optInt("status", 0) == 2) {
                            Log.i(TAG, "iFlytek TTS ok: ${audioOut.size()} bytes")
                            finish(audioOut.toByteArray())
                        }
                    }.onFailure { finish(null) }
                },
                onClosed = {
                    val bytes = audioOut.toByteArray()
                    finish(if (bytes.size >= 256) bytes else null)
                },
            )
            wsRef = ws
            cont.invokeOnCancellation {
                if (done.compareAndSet(false, true)) ws.close()
            }
            ws.connectAsync()
        }

    private fun cacheAndPrune(cacheDir: File, file: File, bytes: ByteArray) {
        runCatching {
            file.writeBytes(bytes)
            val files = cacheDir.listFiles()
            if (files != null && files.size > 40) {
                files.sortedBy { it.lastModified() }.take(files.size - 40).forEach { it.delete() }
            }
        }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private suspend fun playMp3File(file: File): Boolean =
        suspendCancellableCoroutine { cont ->
            val mp = MediaPlayer()
            activePlayer = mp
            fun finish(ok: Boolean) {
                isAudioPlaying = false
                if (activePlayer === mp) activePlayer = null
                activeFinish = null
                runCatching { mp.release() }
                if (cont.isActive) cont.resume(ok)
            }
            activeFinish = { finish(false) }
            cont.invokeOnCancellation {
                runCatching { mp.stop() }
                finish(false)
            }
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener { finish(true) }
                mp.setOnErrorListener { _, _, _ -> finish(false); true }
                mp.prepare()
                if (cancelled.get()) {
                    finish(false)
                } else {
                    isAudioPlaying = true
                    mp.start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "MP3 play failed: ${e.message}")
                finish(false)
            }
        }

    private suspend fun speakViaSystemTts(text: String) {
        val engine = sysTts ?: return
        suspendCancellableCoroutine<Unit> { cont ->
            val id = UUID.randomUUID().toString()
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (utteranceId == id) isAudioPlaying = true
                }
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == id) {
                        isAudioPlaying = false
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == id) {
                        isAudioPlaying = false
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            })
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            cont.invokeOnCancellation {
                isAudioPlaying = false
                runCatching { engine.stop() }
            }
        }
    }
}
