package com.acplus.tv.voice

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.acplus.tv.LocalAdbGrants

/**
 * Universal TV media controller supporting exact timestamp seeking ("快进到 15 分 30 秒"),
 * relative seeking ("快进 30 秒", "快退 1 分钟"), next/prev track, and play/pause across
 * YouTube, Bilibili, AfuseKtV, Netflix, Spotify, Kodi, etc.
 *
 * Uses live MediaController.TransportControls when available (millisecond-exact seekTo),
 * with automatic fallback to hardware media/D-pad keyevents via ADB/AudioManager.
 */
object VoiceMediaControl {
    private const val TAG = "VoiceMedia"

    private fun activeController(context: Context): MediaController? {
        return runCatching {
            val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return null
            val comp = ComponentName(context, VoiceNotificationListener::class.java)
            val list = mgr.getActiveSessions(comp)
            // Prefer a currently playing or buffering session, else the first active session
            list.firstOrNull {
                val s = it.playbackState?.state
                s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING
            } ?: list.firstOrNull()
        }.getOrNull()
    }

    private fun currentPositionMs(controller: MediaController): Long {
        val ps = controller.playbackState ?: return -1L
        val pos = ps.position
        if (pos < 0L) return -1L
        if (ps.state == PlaybackState.STATE_PLAYING) {
            val delta = (SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime).coerceAtLeast(0L)
            return pos + (delta * ps.playbackSpeed).toLong()
        }
        return pos
    }

    fun playPause(context: Context): String {
        val c = activeController(context)
        if (c != null) {
            val state = c.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                c.transportControls.pause()
                return "已暂停"
            } else {
                c.transportControls.play()
                return "已继续播放"
            }
        }
        sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        return "已切换播放/暂停"
    }

    fun play(context: Context): String {
        val c = activeController(context)
        if (c != null) {
            c.transportControls.play()
            return "已继续播放"
        }
        return "当前未检测到活跃播放器（可能还在影片详情页），请用 screen_control(dpad:['ok']) 或 see_screen 点击画面上的播放按钮"
    }

    fun pause(context: Context): String {
        activeController(context)?.transportControls?.pause() ?: sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
        return "已暂停"
    }

    fun next(context: Context): String {
        val c = activeController(context)
        val canSkip = c != null && ((c.playbackState?.actions ?: 0L) and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L
        if (canSkip) {
            Log.i(TAG, "skipToNext via MediaController (${c!!.packageName})")
            c.transportControls.skipToNext()
            return "已切到下一个"
        }
        Log.i(TAG, "next via hardware media key (controller=${c?.packageName})")
        sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
        return "已切到下一个"
    }

    fun previous(context: Context): String {
        val c = activeController(context)
        val canPrev = c != null && ((c.playbackState?.actions ?: 0L) and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L
        if (canPrev) {
            Log.i(TAG, "skipToPrevious via MediaController (${c!!.packageName})")
            c.transportControls.skipToPrevious()
            return "已切到上一个"
        }
        Log.i(TAG, "previous via hardware media key (controller=${c?.packageName})")
        sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        return "已切到上一个"
    }

    /** Relative seek: positive seconds = fast-forward, negative seconds = rewind. */
    fun seekBySeconds(context: Context, deltaSec: Int): String {
        val c = activeController(context)
        if (c != null) {
            val pos = currentPositionMs(c)
            if (pos >= 0L) {
                val target = (pos + deltaSec * 1000L).coerceAtLeast(0L)
                c.transportControls.seekTo(target)
                Log.i(TAG, "seekBy ${deltaSec}s: $pos -> $target (${c.packageName})")
                val verb = if (deltaSec >= 0) "快进" else "快退"
                return "已$verb ${formatDuration(kotlin.math.abs(deltaSec))}"
            }
        }
        // Fallback: repeat D-pad right/left or media FF/RW (each press ~10s on YouTube/TV players)
        val steps = (kotlin.math.abs(deltaSec) / 10).coerceIn(1, 12)
        val key = if (deltaSec >= 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        val mediaKey = if (deltaSec >= 0) KeyEvent.KEYCODE_MEDIA_FAST_FORWARD else KeyEvent.KEYCODE_MEDIA_REWIND
        if (steps == 1 && kotlin.math.abs(deltaSec) <= 15) {
            sendMediaKey(context, mediaKey)
        } else {
            val cmd = (1..steps).joinToString(" && sleep 0.14 && ") { "input keyevent $key" }
            LocalAdbGrants.runShellSync(context, cmd)
        }
        val verb = if (deltaSec >= 0) "快进" else "快退"
        return "已$verb ${formatDuration(kotlin.math.abs(deltaSec))}"
    }

    /** Absolute seek: jump directly to [targetSec] seconds from start. */
    fun seekToSeconds(context: Context, targetSec: Int): String {
        val sec = targetSec.coerceAtLeast(0)
        val c = activeController(context)
        if (c != null) {
            c.transportControls.seekTo(sec * 1000L)
            Log.i(TAG, "seekTo ${sec}s (${c.packageName})")
            return "已跳到 ${formatDuration(sec)}"
        }
        return "当前播放器未上报进度，暂不支持精准跳到 ${formatDuration(sec)}"
    }

    private fun sendMediaKey(context: Context, keyCode: Int) {
        // Inject via ADB hardware keyevent first (works in TV apps without MediaSession like MyMusic/Kodi),
        // then also dispatch via AudioManager if ADB isn't connected.
        val adbOk = runCatching {
            LocalAdbGrants.runShellSync(context, "input keyevent $keyCode")
            true
        }.getOrDefault(false)
        if (!adbOk) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    fun formatDuration(totalSec: Int): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return buildString {
            if (h > 0) append("${h}小时")
            if (m > 0) append("${m}分")
            if (s > 0 || (h == 0 && m == 0)) append("${s}秒")
        }
    }
}
