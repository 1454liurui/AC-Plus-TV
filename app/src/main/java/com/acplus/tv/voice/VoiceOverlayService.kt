package com.acplus.tv.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.acplus.tv.R
import kotlin.math.cos
import kotlin.math.sin

/**
 * Foreground Service (foregroundServiceType="microphone") + Global WindowManager Overlay:
 * 1) Keeps AudioRecord alive even after launching YouTube / Bilibili / AfuseKtV so continuous
 *    in-app voice control never loses microphone access on Android 11+.
 * 2) Displays the Apple Intelligence floating voice capsule on top of ANY app when
 *    SYSTEM_ALERT_WINDOW is granted (auto-granted via Local ADB on TVs).
 */
class VoiceOverlayService : Service() {

    private var wm: WindowManager? = null
    private var pillView: GlobalVoicePillView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceRunning = true
        startForegroundCompat()
        attachOverlayIfPermitted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        if (intent?.action == ACTION_STOP || pendingStop) {
            pendingStop = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (pillView == null) attachOverlayIfPermitted()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceRunning = false
        detachOverlay()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val channelId = "acplus_voice_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = NotificationChannel(channelId, "AC+ 语音助手", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
            nm?.createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("AC+ 语音助手")
            .setContentText("正在聆听语音指令…")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }.onFailure {
            Log.w(TAG, "startForeground failed: ${it.message}")
            runCatching { startForeground(NOTIF_ID, notif) }
        }
    }

    private fun canDrawOverlay(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun attachOverlayIfPermitted() {
        if (!canDrawOverlay()) {
            isOverlayShowing = false
            return
        }
        runCatching {
            val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm = manager
            val view = GlobalVoicePillView(this)
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val dm = resources.displayMetrics
            // Ultra-slim steady Apple TV bottom bar: 6dp soft top feather + 38dp smoked glass bar (44dp total).
            // FLAG_NOT_TOUCHABLE ensures touches/taps pass straight through without ever hiding/flashing the bar.
            val h = (44 * dm.density).toInt()
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                h,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
                y = 0
            }
            manager.addView(view, lp)
            pillView = view

            isOverlayShowing = true
        }.onFailure {
            Log.w(TAG, "attachOverlay failed: ${it.message}")
            isOverlayShowing = false
        }
    }

    private fun detachOverlay() {
        isOverlayShowing = false
        pillView?.let { v ->
            pillView = null
            runCatching { wm?.removeViewImmediate(v) }
        }
    }

    /**
     * Apple HIG Liquid Glass floating voice capsule (10-foot tvOS proportions):
     * - Smoked dark Liquid Glass fill with top-lit specular inner sheen & hairline rim
     * - One signature focal element: an optical Siri-inspired luminous glass voice orb
     * - Clean monochrome 10-foot typography (>12:1 primary contrast, >6:1 secondary)
     */
    private class GlobalVoicePillView(context: Context) : View(context) {
        private val d = context.resources.displayMetrics.density
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val topSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val orbRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.0f * d
            color = 0x52FFFFFF
        }
        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF5F7FA.toInt()
            textSize = 14.5f * d
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.01f
        }
        private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x9EEBEBF5.toInt()
            textSize = 11.5f * d
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        private val pillRect = RectF()
        private val orbPath = Path()
        private var currentAlpha = 0f
        private var smoothLevel = 0f
        private var lastW = 0f
        private var lastH = 0f

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val targetAlpha = if (VoiceAssistant.showCapsule) 1f else 0f
            currentAlpha += (targetAlpha - currentAlpha) * 0.22f
            if (currentAlpha < 0.015f && targetAlpha == 0f) {
                currentAlpha = 0f
                if (VoiceAssistant.visible) postInvalidateOnAnimation()
                return
            }

            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // NEVER mutate View.alpha inside onDraw (Android skips onDraw once View.alpha == 0f!).
            // Apply smooth fade + vertical lift strictly on the Canvas layer instead.
            val layerAlpha = (currentAlpha * 255f).toInt().coerceIn(1, 255)
            val saveCount = canvas.saveLayerAlpha(0f, 0f, w, h, layerAlpha)
            canvas.translate(0f, (1f - currentAlpha) * (10f * d))
            try {
                drawCapsuleContent(canvas, w, h)
            } finally {
                canvas.restoreToCount(saveCount)
            }

            if (VoiceAssistant.visible) {
                postInvalidateOnAnimation()
            }
        }

        private fun drawCapsuleContent(canvas: Canvas, w: Float, h: Float) {
            val glowZone = 6f * d
            val barTop = glowZone
            val barH = (h - barTop).coerceAtLeast(1f)
            pillRect.set(0f, barTop, w, h)

            if (w != lastW || h != lastH) {
                lastW = w
                lastH = h
                // Smoked edge-to-edge Apple TV bottom glass backdrop
                bgPaint.shader = LinearGradient(
                    0f, barTop, 0f, h,
                    intArrayOf(0xD810131C.toInt(), 0xEB0A0C12.toInt(), 0xF507090E.toInt()),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }

            val state = VoiceAssistant.state
            val rawLevel = VoiceAssistant.micLevel.coerceIn(0f, 1f)
            // Gentle damping so the bar & orb stay silky-smooth and never jitter or twitch
            smoothLevel += (rawLevel - smoothLevel) * 0.10f
            val t = (SystemClock.uptimeMillis() % 5600L) / 5600f * (Math.PI * 2.0).toFloat()

            // 1. Subtle Apple Intelligence iridescent top hairline (steady height — never bounces!)
            val glowColors = when (state) {
                VoiceState.Error -> intArrayOf(0x00FF453A, 0x60FF453A, 0x80FF9F0A.toInt(), 0x60FF375F, 0x00FF453A)
                VoiceState.Thinking -> intArrayOf(0x00A855F7, 0x65BF5AF2, 0x825E5CE6.toInt(), 0x6EF472B6, 0x00A855F7)
                VoiceState.Speaking -> intArrayOf(0x0038BDF8, 0x6238BDF8, 0x7634D399, 0x6260A5FA, 0x0038BDF8)
                else -> intArrayOf(0x000A84FF, 0x5E38BDF8, 0x780A84FF, 0x6CA855F7, 0x00F472B6)
            }
            val drift = (sin(t.toDouble()).toFloat()) * w * 0.12f
            topSheenPaint.shader = LinearGradient(
                drift - w * 0.15f, barTop, w + drift + w * 0.15f, barTop,
                glowColors,
                floatArrayOf(0f, 0.25f, 0.5f, 0.78f, 1f),
                Shader.TileMode.CLAMP,
            )
            val glowAlpha = (185 + (smoothLevel * 45f).toInt()).coerceIn(170, 235)
            topSheenPaint.alpha = glowAlpha
            // Soft feather above top edge
            shadowPaint.shader = LinearGradient(
                0f, 0f, 0f, barTop,
                intArrayOf(0x00000000, 0x3A0B1020),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, w, barTop, shadowPaint)

            // 2. Full-width bottom smoked glass body
            canvas.drawRect(pillRect, bgPaint)

            // 3. Rock-steady 1.5dp iridescent top ribbon (fixed thickness, smooth horizontal shimmer)
            val ribbonH = 1.5f * d
            canvas.drawRect(0f, barTop, w, barTop + ribbonH, topSheenPaint)
            topSheenPaint.alpha = (glowAlpha * 0.22f).toInt()
            canvas.drawRect(0f, barTop - 3f * d, w, barTop, topSheenPaint)
            topSheenPaint.alpha = 255

            // 4. Compact Siri optical glass orb on the left
            val orbR = 10.5f * d
            val orbCx = 28f * d + orbR
            val orbCy = barTop + barH * 0.5f
            drawVoiceOrb(canvas, orbCx, orbCy, orbR, state, smoothLevel, t)

            // 5. Single-row 10-foot typography: primary text on left, subtle status hint on right
            val primary = when {
                VoiceAssistant.userText.isNotBlank() && state == VoiceState.Listening -> "“${VoiceAssistant.userText}”"
                VoiceAssistant.assistantText.isNotBlank() -> VoiceAssistant.assistantText
                VoiceAssistant.userText.isNotBlank() -> "“${VoiceAssistant.userText}”"
                else -> VoiceAssistant.statusHint.ifBlank { "AC+ 语音助手" }
            }
            val rightHint = VoiceAssistant.statusHint.takeIf { it.isNotBlank() && it != primary }

            val rightPad = 28f * d
            val textX = orbCx + orbR + 14f * d
            var rightLimit = w - rightPad
            val subFm = subPaint.fontMetrics
            val subBaseline = orbCy - (subFm.ascent + subFm.descent) * 0.5f
            if (rightHint != null) {
                val hintW = subPaint.measureText(rightHint).coerceAtMost(w * 0.34f)
                val hintEll = TextUtils.ellipsize(rightHint, subPaint, hintW, TextUtils.TruncateAt.END).toString()
                val actualHintW = subPaint.measureText(hintEll)
                canvas.drawText(hintEll, w - rightPad - actualHintW, subBaseline, subPaint)
                rightLimit = w - rightPad - actualHintW - 22f * d
            }

            val availW = (rightLimit - textX).coerceAtLeast(80f)
            val titleEll = TextUtils.ellipsize(primary, titlePaint, availW, TextUtils.TruncateAt.END).toString()
            val fm = titlePaint.fontMetrics
            val baseline = orbCy - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(titleEll, textX, baseline, titlePaint)
        }

        private fun drawVoiceOrb(
            canvas: Canvas,
            cx: Float,
            cy: Float,
            baseR: Float,
            state: VoiceState,
            level: Float,
            t: Float,
        ) {
            val breathe = when (state) {
                VoiceState.Listening -> 1f + level * 0.06f + 0.02f * sin(t * 1.5f)
                VoiceState.Thinking -> 1f + 0.03f * sin(t * 2f)
                VoiceState.Speaking -> 1f + 0.04f * sin(t * 2.5f)
                else -> 1f
            }
            val r = baseR * breathe

            // Soft outer halo
            val haloColor = when (state) {
                VoiceState.Error -> 0x55FF453A
                VoiceState.Thinking -> 0x58BF5AF2
                VoiceState.Speaking -> 0x5538BDF8
                else -> 0x550A84FF
            }
            orbPaint.shader = RadialGradient(cx, cy, r * 1.65f, haloColor, 0x00000000, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, r * 1.65f, orbPaint)

            // Deep dark glass sphere interior
            orbPath.reset()
            orbPath.addCircle(cx, cy, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(orbPath)

            orbPaint.shader = null
            orbPaint.color = 0xFF0E1222.toInt()
            canvas.drawCircle(cx, cy, r, orbPaint)

            // 3 orbiting internal luminous silk blobs
            val palette = when (state) {
                VoiceState.Error -> intArrayOf(0xD8FF453A.toInt(), 0xCCFF9F0A.toInt(), 0x99FF375F.toInt())
                VoiceState.Thinking -> intArrayOf(0xD8BF5AF2.toInt(), 0xCC5E5CE6.toInt(), 0xBBF472B6.toInt())
                VoiceState.Speaking -> intArrayOf(0xD838BDF8.toInt(), 0xCC34D399.toInt(), 0xBB60A5FA.toInt())
                else -> intArrayOf(0xE038BDF8.toInt(), 0xD00A84FF.toInt(), 0xB8818CF8.toInt())
            }
            val speed = when (state) {
                VoiceState.Thinking -> 1.8f
                VoiceState.Speaking -> 2.2f
                VoiceState.Listening -> 1.2f + level * 1.6f
                else -> 0.8f
            }
            val orbit = r * (0.34f + if (state == VoiceState.Listening) level * 0.12f else 0.04f)
            for (i in 0 until 3) {
                val angle = t * speed + i * (Math.PI * 2.0 / 3.0).toFloat()
                val bx = cx + cos(angle) * orbit
                val by = cy + sin(angle) * orbit
                val br = r * (0.82f + 0.14f * sin(t * 2f + i))
                orbPaint.shader = RadialGradient(bx, by, br, palette[i], 0x00000000, Shader.TileMode.CLAMP)
                canvas.drawCircle(bx, by, br, orbPaint)
            }

            // Crisp top-left glass specular highlight
            orbPaint.shader = RadialGradient(
                cx - r * 0.30f, cy - r * 0.34f, r * 0.62f,
                0x88FFFFFF.toInt(), 0x00FFFFFF,
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx - r * 0.25f, cy - r * 0.28f, r * 0.62f, orbPaint)
            canvas.restore()

            // Crisp hairline glass edge
            canvas.drawCircle(cx, cy, r - 0.5f * d, orbRimPaint)
        }
    }

    companion object {
        private const val TAG = "VoiceOverlaySvc"
        private const val NOTIF_ID = 9042
        private const val ACTION_STOP = "com.acplus.tv.voice.ACTION_STOP"
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var serviceRunning = false
        @Volatile private var pendingStop = false

        var isOverlayShowing by mutableStateOf(false)
            private set

        private var choiceWm: WindowManager? = null
        private var choiceView: View? = null

        fun start(context: Context) {
            pendingStop = false
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, VoiceOverlayService::class.java)
            runCatching {
                appCtx.startService(intent)
            }.onFailure {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appCtx.startForegroundService(intent)
                    } else {
                        appCtx.startService(intent)
                    }
                }.onFailure { e -> Log.w(TAG, "start service failed: ${e.message}") }
            }
        }

        fun stop(context: Context) {
            hideAppChoices()
            val appCtx = context.applicationContext
            if (serviceRunning) {
                runCatching {
                    appCtx.stopService(Intent(appCtx, VoiceOverlayService::class.java))
                }
            } else {
                // Service start is still in flight; let onStartCommand call startForeground() then stopSelf()
                // so Android 12+ never throws ForegroundServiceDidNotStartInTimeException.
                pendingStop = true
            }
            isOverlayShowing = false
        }

        fun hideAppChoices() {
            mainHandler.post {
                val v = choiceView ?: return@post
                choiceView = null
                runCatching { choiceWm?.removeViewImmediate(v) }
                choiceWm = null
            }
        }

        /** Builds a layered Apple Liquid Glass surface drawable (smoked gradient + top sheen + hairline rim). */
        private fun buildLiquidGlassSheetDrawable(d: Float, radiusDp: Float): Drawable {
            val radius = radiusDp * d
            val base = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xE6191C26.toInt(), 0xF00D0F16.toInt()),
            ).apply {
                cornerRadius = radius
                setStroke((1.15f * d).toInt().coerceAtLeast(1), 0x38FFFFFF)
            }
            val topSheen = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x22FFFFFF, 0x04FFFFFF, 0x00FFFFFF),
            ).apply {
                cornerRadius = radius
            }
            return LayerDrawable(arrayOf(base, topSheen))
        }

        /**
         * Displays an Apple TV / tvOS Liquid Glass app picker sheet over any screen.
         * Supports BOTH voice selection ("第一个" / "AfuseKtV") AND remote D-pad + OK / Back.
         */
        fun showAppChoices(
            context: Context,
            title: String,
            choices: List<VoiceTools.AppChoice>,
            onPick: (VoiceTools.AppChoice) -> Unit,
        ) {
            val app = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(app)) return
            mainHandler.post {
                choiceView?.let { old ->
                    choiceView = null
                    runCatching { choiceWm?.removeViewImmediate(old) }
                }
                runCatching {
                    val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val d = app.resources.displayMetrics.density
                    fun dp(v: Float) = (v * d).toInt()

                    val container = object : LinearLayout(app) {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                                VoiceAssistant.dismissAppChoices()
                                return true
                            }
                            return super.dispatchKeyEvent(event)
                        }
                    }.apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        clipChildren = false
                        clipToPadding = false
                        setPadding(dp(34f), dp(26f), dp(34f), dp(30f))
                        background = buildLiquidGlassSheetDrawable(d, 30f)
                        elevation = 24f * d
                    }

                    val titleTv = TextView(app).apply {
                        text = title
                        setTextColor(0xFFF5F7FA.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        letterSpacing = 0.01f
                    }
                    container.addView(titleTv)

                    val hintTv = TextView(app).apply {
                        text = "说出序号或应用名  ·  方向键确认  ·  返回键取消"
                        setTextColor(0x99EBEBF5.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setPadding(0, dp(5f), 0, dp(22f))
                    }
                    container.addView(hintTv)

                    val row = LinearLayout(app).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                        clipChildren = false
                        clipToPadding = false
                    }

                    val pm = app.packageManager
                    val focusInterpolator = DecelerateInterpolator(1.6f)
                    var firstCard: View? = null
                    choices.forEachIndexed { idx, choice ->
                        val normalBg = GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            intArrayOf(0x1CFFFFFF, 0x10FFFFFF),
                        ).apply {
                            cornerRadius = 20f * d
                            setStroke((1f * d).toInt().coerceAtLeast(1), 0x1EFFFFFF)
                        }
                        val focusBg = GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            intArrayOf(0x36FFFFFF, 0x20FFFFFF),
                        ).apply {
                            cornerRadius = 20f * d
                            setStroke((1.8f * d).toInt().coerceAtLeast(2), 0xEBFFFFFF.toInt())
                        }
                        val normalBadgeBg = GradientDrawable().apply {
                            setColor(0x28FFFFFF)
                            cornerRadius = 11f * d
                        }
                        val focusBadgeBg = GradientDrawable().apply {
                            setColor(0xFFF5F7FA.toInt())
                            cornerRadius = 11f * d
                        }

                        val numBadge = TextView(app).apply {
                            text = "${idx + 1}"
                            setTextColor(0xDCEBEBF5.toInt())
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            gravity = Gravity.CENTER
                            background = normalBadgeBg
                            layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.TOP or Gravity.START).apply {
                                topMargin = dp(10f)
                                marginStart = dp(10f)
                            }
                        }

                        val labelTv = TextView(app).apply {
                            text = choice.label
                            setTextColor(0xDCEBEBF5.toInt())
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            gravity = Gravity.CENTER
                            setPadding(dp(4f), dp(12f), dp(4f), 0)
                        }

                        val card = FrameLayout(app).apply {
                            isFocusable = true
                            isFocusableInTouchMode = true
                            isClickable = true
                            val lp = LinearLayout.LayoutParams(dp(126f), dp(142f)).apply {
                                marginStart = dp(9f)
                                marginEnd = dp(9f)
                            }
                            layoutParams = lp
                            background = normalBg
                            elevation = 2f * d
                            setOnFocusChangeListener { v, hasFocus ->
                                v.background = if (hasFocus) focusBg else normalBg
                                numBadge.background = if (hasFocus) focusBadgeBg else normalBadgeBg
                                numBadge.setTextColor(if (hasFocus) 0xFF11131A.toInt() else 0xDCEBEBF5.toInt())
                                labelTv.setTextColor(if (hasFocus) 0xFFFFFFFF.toInt() else 0xDCEBEBF5.toInt())
                                v.elevation = if (hasFocus) 14f * d else 2f * d
                                v.animate()
                                    .scaleX(if (hasFocus) 1.08f else 1f)
                                    .scaleY(if (hasFocus) 1.08f else 1f)
                                    .setDuration(150)
                                    .setInterpolator(focusInterpolator)
                                    .start()
                            }
                            setOnClickListener { onPick(choice) }
                        }

                        val inner = LinearLayout(app).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER
                            setPadding(dp(10f), dp(18f), dp(10f), dp(12f))
                            layoutParams = FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT,
                            )
                        }
                        // Unified rounded-square icon frame (tvOS squircle polish)
                        val iconFrame = FrameLayout(app).apply {
                            layoutParams = LinearLayout.LayoutParams(dp(62f), dp(62f))
                            background = GradientDrawable().apply {
                                setColor(0x16FFFFFF)
                                cornerRadius = 15f * d
                            }
                            outlineProvider = object : ViewOutlineProvider() {
                                override fun getOutline(view: View, outline: Outline) {
                                    outline.setRoundRect(0, 0, view.width, view.height, 15f * d)
                                }
                            }
                            clipToOutline = true
                        }
                        val iconView = ImageView(app).apply {
                            layoutParams = FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT,
                            )
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            runCatching { setImageDrawable(pm.getApplicationIcon(choice.packageName)) }
                        }
                        iconFrame.addView(iconView)
                        inner.addView(iconFrame)
                        inner.addView(labelTv)
                        card.addView(inner)
                        card.addView(numBadge)

                        if (firstCard == null) firstCard = card
                        row.addView(card)
                    }
                    container.addView(row)

                    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                    var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_DIM_BEHIND
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                    }
                    val lp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        flags,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.CENTER
                        dimAmount = 0.44f
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            blurBehindRadius = dp(28f)
                        }
                    }

                    // Gentle Apple-style scale + fade entrance
                    container.alpha = 0f
                    container.scaleX = 0.95f
                    container.scaleY = 0.95f
                    manager.addView(container, lp)
                    choiceWm = manager
                    choiceView = container
                    container.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(180)
                        .setInterpolator(DecelerateInterpolator(1.8f))
                        .start()
                    firstCard?.requestFocus()
                }.onFailure { Log.w(TAG, "showAppChoices failed: ${it.message}") }
            }
        }

    }
}
