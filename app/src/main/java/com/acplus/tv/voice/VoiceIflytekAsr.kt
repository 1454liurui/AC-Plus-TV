package com.acplus.tv.voice

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.TreeMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * iFlytek (讯飞开放平台) WebSocket IAT v2 speech-to-text client.
 * - Free tier: 500 real commands/day (only opened AFTER local VAD detects speech onset, zero quota wasted on silence)
 * - Real-time streaming (`openStream`): shows live partial words on screen while the user is speaking!
 * - Fast (~150-300ms), high Chinese + English accuracy, zero .so bloat (reuses MiniWebSocket)
 */
internal object VoiceIflytekAsr {
    private const val TAG = "VoiceIflytekAsr"
    private const val HOST = "iat-api.xfyun.cn"
    private const val PATH = "/v2/iat"
    @Volatile private var quotaExhaustedUntil = 0L

    fun isQuotaExhausted(): Boolean = System.currentTimeMillis() < quotaExhaustedUntil

    fun resetQuotaCooldown() {
        quotaExhaustedUntil = 0L
    }

    private fun checkQuotaError(code: Int) {
        if (code == 11201 || code == 10114) {
            quotaExhaustedUntil = System.currentTimeMillis() + 15 * 60_000L
        }
    }

    /** Real-time streaming iFlytek IAT v2 session: feed PCM chunks live, receive partial text immediately. */
    class LiveStream(
        private val appId: String,
        url: String,
        private val onPartial: ((String) -> Unit)?,
    ) {
        private val t0 = SystemClock.elapsedRealtime()
        private val done = AtomicBoolean(false)
        private val eofQueued = AtomicBoolean(false)
        private val queue = LinkedBlockingQueue<ByteArray>()
        private val segments = TreeMap<Int, String>()
        private val resultDeferred = CompletableDeferred<String>()
        private var wsRef: MiniWebSocket? = null
        val isFinished: Boolean get() = resultDeferred.isCompleted

        init {
            val ws = MiniWebSocket(
                url = url,
                onOpen = {
                    Thread({
                        try {
                            var first = true
                            val batch = ByteArrayOutputStream(2560)
                            while (!done.get()) {
                                val chunk = queue.poll(60, TimeUnit.MILLISECONDS) ?: continue
                                if (chunk.isEmpty()) {
                                    // Flush any buffered bytes first, then send status=2 EOF
                                    if (batch.size() > 0 && !done.get()) {
                                        sendAudioFrame(batch.toByteArray(), first)
                                        batch.reset()
                                        first = false
                                    }
                                    if (!done.get()) {
                                        val endFrame = JSONObject().put(
                                            "data",
                                            JSONObject()
                                                .put("status", 2)
                                                .put("format", "audio/L16;rate=16000")
                                                .put("encoding", "raw")
                                                .put("audio", ""),
                                        )
                                        wsRef?.sendText(endFrame.toString())
                                    }
                                    break
                                }
                                batch.write(chunk)
                                // Drain any immediately available queued chunks (e.g. pre-roll) up to 2560B (80ms)
                                while (batch.size() < 2560) {
                                    val next = queue.peek() ?: break
                                    if (next.isEmpty()) break
                                    queue.poll()?.let { batch.write(it) }
                                }
                                // Send every ~1280B (40ms) for snappy live partial transcription
                                if (batch.size() >= 1280) {
                                    sendAudioFrame(batch.toByteArray(), first)
                                    batch.reset()
                                    first = false
                                }
                            }
                        } catch (e: Exception) {
                            finishErr("讯飞实时发送失败: ${e.message}")
                        }
                    }, "acplus-xf-live").start()
                },
                onText = { msg ->
                    runCatching {
                        val root = JSONObject(msg)
                        val code = root.optInt("code", -1)
                        if (code != 0) {
                            checkQuotaError(code)
                            val errMsg = root.optString("message", "code=$code")
                            finishErr("讯飞语音识别失败($code): $errMsg")
                            return@runCatching
                        }
                        val data = root.optJSONObject("data") ?: return@runCatching
                        val result = data.optJSONObject("result")
                        if (result != null) {
                            val sn = result.optInt("sn", 0)
                            val pgs = result.optString("pgs", "")
                            if (pgs == "rpl") {
                                val rg = result.optJSONArray("rg")
                                if (rg != null && rg.length() >= 2) {
                                    val from = rg.optInt(0)
                                    val to = rg.optInt(1)
                                    for (k in from..to) segments.remove(k)
                                }
                            }
                            val sb = StringBuilder()
                            val wsArr = result.optJSONArray("ws")
                            if (wsArr != null) {
                                for (i in 0 until wsArr.length()) {
                                    val cw = wsArr.optJSONObject(i)?.optJSONArray("cw")
                                    val w = cw?.optJSONObject(0)?.optString("w", "").orEmpty()
                                    sb.append(w)
                                }
                            }
                            segments[sn] = sb.toString()
                            val current = segments.values.joinToString("").trim()
                            if (current.isNotEmpty()) onPartial?.invoke(current)
                        }
                        if (data.optInt("status", 0) == 2) {
                            finishOk(segments.values.joinToString("").trim())
                        }
                    }.onFailure { Log.w(TAG, "iFlytek live parse error: ${it.message}") }
                },
                onClosed = { reason ->
                    val current = segments.values.joinToString("").trim()
                    if (current.isNotEmpty()) {
                        finishOk(current)
                    } else {
                        finishErr("讯飞实时连接断开: $reason")
                    }
                },
            )
            wsRef = ws
            ws.connectAsync()
        }

        private fun sendAudioFrame(pcm: ByteArray, first: Boolean) {
            val frame = JSONObject()
            if (first) {
                frame.put("common", JSONObject().put("app_id", appId))
                frame.put(
                    "business",
                    JSONObject()
                        .put("language", "zh_cn")
                        .put("domain", "iat")
                        .put("accent", "mandarin")
                        .put("dwa", "wpgs")
                        .put("vad_eos", 1200),
                )
            }
            frame.put(
                "data",
                JSONObject()
                    .put("status", if (first) 0 else 1)
                    .put("format", "audio/L16;rate=16000")
                    .put("encoding", "raw")
                    .put("audio", Base64.encodeToString(pcm, Base64.NO_WRAP)),
            )
            wsRef?.sendText(frame.toString())
        }

        fun feed(pcmChunk: ByteArray) {
            if (pcmChunk.isNotEmpty() && !done.get() && !eofQueued.get()) {
                queue.offer(pcmChunk)
            }
        }

        suspend fun finishAndAwait(timeoutMs: Long = 4500L): String? {
            if (eofQueued.compareAndSet(false, true)) {
                queue.offer(ByteArray(0))
            }
            return try {
                withTimeoutOrNull(timeoutMs) { resultDeferred.await() }
                    ?: segments.values.joinToString("").trim().takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                Log.w(TAG, "live ASR finish failed: ${e.message}")
                segments.values.joinToString("").trim().takeIf { it.isNotEmpty() }
            } finally {
                cancel()
            }
        }

        fun cancel() {
            if (done.compareAndSet(false, true)) {
                queue.clear()
                wsRef?.close()
                if (!resultDeferred.isCompleted) {
                    resultDeferred.complete(segments.values.joinToString("").trim())
                }
            }
        }

        private fun finishOk(text: String) {
            if (done.compareAndSet(false, true)) {
                wsRef?.close()
                VoiceUsage.recordIflytekCall()
                Log.i(TAG, "iFlytek Live ASR ${SystemClock.elapsedRealtime() - t0}ms -> $text")
                if (!resultDeferred.isCompleted) resultDeferred.complete(text)
            }
        }

        private fun finishErr(msg: String) {
            if (done.compareAndSet(false, true)) {
                wsRef?.close()
                if (!resultDeferred.isCompleted) resultDeferred.completeExceptionally(IllegalStateException(msg))
            }
        }
    }

    fun openStream(onPartial: ((String) -> Unit)? = null): LiveStream? {
        val appId = VoiceConfig.xfAppId
        val apiKey = VoiceConfig.xfApiKey
        val apiSecret = VoiceConfig.xfApiSecret
        if (appId.isBlank() || apiKey.isBlank() || apiSecret.isBlank()) return null
        return runCatching {
            LiveStream(appId, buildAuthUrl(apiKey, apiSecret), onPartial)
        }.onFailure { Log.w(TAG, "openStream failed: ${it.message}") }.getOrNull()
    }

    suspend fun transcribe(
        pcm16kMono: ByteArray,
        onPartial: ((String) -> Unit)? = null,
    ): String {
        val appId = VoiceConfig.xfAppId
        val apiKey = VoiceConfig.xfApiKey
        val apiSecret = VoiceConfig.xfApiSecret
        if (appId.isBlank() || apiKey.isBlank() || apiSecret.isBlank()) {
            error("未配置讯飞语音听写 AppID / APIKey / APISecret")
        }

        val t0 = SystemClock.elapsedRealtime()
        val url = buildAuthUrl(apiKey, apiSecret)

        return suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val segments = TreeMap<Int, String>()
            var wsRef: MiniWebSocket? = null

            fun finishOk(text: String) {
                if (done.compareAndSet(false, true)) {
                    wsRef?.close()
                    VoiceUsage.recordIflytekCall()
                    Log.i(TAG, "iFlytek ASR ${SystemClock.elapsedRealtime() - t0}ms -> $text")
                    if (cont.isActive) cont.resume(text)
                }
            }

            fun finishErr(msg: String) {
                if (done.compareAndSet(false, true)) {
                    wsRef?.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException(msg))
                }
            }

            val ws = MiniWebSocket(
                url = url,
                onOpen = {
                    Thread({
                        try {
                            val chunkSize = 2560 // 80ms of 16kHz 16-bit mono PCM
                            var off = 0
                            var first = true
                            while (off < pcm16kMono.size && !done.get()) {
                                val end = (off + chunkSize).coerceAtMost(pcm16kMono.size)
                                val slice = pcm16kMono.copyOfRange(off, end)
                                val b64 = Base64.encodeToString(slice, Base64.NO_WRAP)
                                val frame = JSONObject()
                                if (first) {
                                    frame.put("common", JSONObject().put("app_id", appId))
                                    frame.put(
                                        "business",
                                        JSONObject()
                                            .put("language", "zh_cn")
                                            .put("domain", "iat")
                                            .put("accent", "mandarin")
                                            .put("dwa", "wpgs")
                                            .put("vad_eos", 1500),
                                    )
                                }
                                frame.put(
                                    "data",
                                    JSONObject()
                                        .put("status", if (first) 0 else 1)
                                        .put("format", "audio/L16;rate=16000")
                                        .put("encoding", "raw")
                                        .put("audio", b64),
                                )
                                wsRef?.sendText(frame.toString())
                                first = false
                                off = end
                                if (off < pcm16kMono.size) Thread.sleep(10)
                            }
                            if (!done.get()) {
                                val endFrame = JSONObject().put(
                                    "data",
                                    JSONObject()
                                        .put("status", 2)
                                        .put("format", "audio/L16;rate=16000")
                                        .put("encoding", "raw")
                                        .put("audio", ""),
                                )
                                wsRef?.sendText(endFrame.toString())
                            }
                        } catch (e: Exception) {
                            finishErr("讯飞语音发送失败: ${e.message}")
                        }
                    }, "acplus-xf-send").start()
                },
                onText = { msg ->
                    runCatching {
                        val root = JSONObject(msg)
                        val code = root.optInt("code", -1)
                        if (code != 0) {
                            checkQuotaError(code)
                            val errMsg = root.optString("message", "code=$code")
                            finishErr("讯飞语音识别失败($code): $errMsg")
                            return@runCatching
                        }
                        val data = root.optJSONObject("data") ?: return@runCatching
                        val result = data.optJSONObject("result")
                        if (result != null) {
                            val sn = result.optInt("sn", 0)
                            val pgs = result.optString("pgs", "")
                            if (pgs == "rpl") {
                                val rg = result.optJSONArray("rg")
                                if (rg != null && rg.length() >= 2) {
                                    val from = rg.optInt(0)
                                    val to = rg.optInt(1)
                                    for (k in from..to) segments.remove(k)
                                }
                            }
                            val sb = StringBuilder()
                            val wsArr = result.optJSONArray("ws")
                            if (wsArr != null) {
                                for (i in 0 until wsArr.length()) {
                                    val cw = wsArr.optJSONObject(i)?.optJSONArray("cw")
                                    val w = cw?.optJSONObject(0)?.optString("w", "").orEmpty()
                                    sb.append(w)
                                }
                            }
                            segments[sn] = sb.toString()
                            val current = segments.values.joinToString("").trim()
                            if (current.isNotEmpty()) onPartial?.invoke(current)
                        }
                        if (data.optInt("status", 0) == 2) {
                            finishOk(segments.values.joinToString("").trim())
                        }
                    }.onFailure { Log.w(TAG, "iFlytek parse error: ${it.message}") }
                },
                onClosed = { reason ->
                    val current = segments.values.joinToString("").trim()
                    if (current.isNotEmpty()) {
                        finishOk(current)
                    } else {
                        finishErr("讯飞语音连接断开: $reason")
                    }
                },
            )
            wsRef = ws
            cont.invokeOnCancellation {
                if (done.compareAndSet(false, true)) ws.close()
            }
            ws.connectAsync()
        }
    }

    private fun buildAuthUrl(apiKey: String, apiSecret: String): String {
        val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        val date = sdf.format(Date())
        val sigOrigin = "host: $HOST\ndate: $date\nGET $PATH HTTP/1.1"
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(apiSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        }
        val signature = Base64.encodeToString(mac.doFinal(sigOrigin.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        val authOrigin = "api_key=\"$apiKey\", algorithm=\"hmac-sha256\", headers=\"host date request-line\", signature=\"$signature\""
        val authorization = Base64.encodeToString(authOrigin.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "wss://$HOST$PATH?authorization=${URLEncoder.encode(authorization, "UTF-8")}" +
            "&date=${URLEncoder.encode(date, "UTF-8")}&host=$HOST"
    }
}
