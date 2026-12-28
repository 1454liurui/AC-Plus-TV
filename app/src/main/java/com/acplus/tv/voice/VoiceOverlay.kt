package com.acplus.tv.voice

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.acplus.tv.ui.theme.Type
import kotlin.math.cos
import kotlin.math.sin

/**
 * Apple HIG Liquid Glass floating voice capsule (Compose fallback when SYSTEM_ALERT_WINDOW is off).
 * Matches GlobalVoicePillView: smoked dark Liquid Glass + hairline specular rim + optical voice orb.
 */
@Composable
fun VoiceOverlay(modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = VoiceAssistant.showCapsule && !VoiceOverlayService.isOverlayShowing,
        enter = fadeIn(tween(220)) + slideInVertically(tween(260)) { it / 3 },
        exit = fadeOut(tween(180)) + slideOutVertically(tween(200)) { it / 3 },
        modifier = modifier,
    ) {
        val state = VoiceAssistant.state
        val level by animateFloatAsState(VoiceAssistant.micLevel, tween(80), label = "mic-lvl")
        val inf = rememberInfiniteTransition(label = "voice-glow")
        val phase by inf.animateFloat(
            initialValue = 0f,
            targetValue = (Math.PI * 2.0).toFloat(),
            animationSpec = infiniteRepeatable(tween(4200, easing = LinearEasing), RepeatMode.Restart),
            label = "glow-phase",
        )

        val glowColors = when (state) {
            VoiceState.Error -> listOf(Color(0x00FF453A), Color(0x88FF453A), Color(0xAAFF9F0A), Color(0x88FF375F), Color(0x00FF453A))
            VoiceState.Thinking -> listOf(Color(0x00A855F7), Color(0x88BF5AF2), Color(0xAA5E5CE6), Color(0x88F472B6), Color(0x00A855F7))
            VoiceState.Speaking -> listOf(Color(0x0038BDF8), Color(0x8838BDF8), Color(0xAA34D399), Color(0x8860A5FA), Color(0x0038BDF8))
            else -> listOf(Color(0x000A84FF), Color(0x8838BDF8), Color(0xAA0A84FF), Color(0x88A855F7), Color(0x00F472B6))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xD410131C), Color(0xEB0A0C12), Color(0xF507090E)),
                    ),
                ),
        ) {
            // Apple Intelligence full-width luminous top edge ribbon
            Canvas(Modifier.fillMaxWidth().height(3.dp).align(Alignment.TopCenter)) {
                val drift = sin(phase) * size.width * 0.14f
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = glowColors,
                        startX = drift - size.width * 0.15f,
                        endX = size.width + drift + size.width * 0.15f,
                    ),
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 36.dp),
            ) {
                // Compact Siri optical glass voice orb
                Canvas(Modifier.size(30.dp)) {
                    val cx = size.width * 0.5f
                    val cy = size.height * 0.5f
                    val breathe = when (state) {
                        VoiceState.Listening -> 1f + level * 0.12f + 0.03f * sin(phase * 2f)
                        VoiceState.Thinking -> 1f + 0.05f * sin(phase * 2.5f)
                        VoiceState.Speaking -> 1f + 0.07f * sin(phase * 3.5f)
                        else -> 1f
                    }
                    val r = (size.minDimension * 0.44f) * breathe
                    val haloColor = when (state) {
                        VoiceState.Error -> Color(0x55FF453A)
                        VoiceState.Thinking -> Color(0x58BF5AF2)
                        VoiceState.Speaking -> Color(0x5538BDF8)
                        else -> Color(0x550A84FF)
                    }
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(haloColor, Color.Transparent),
                            center = Offset(cx, cy),
                            radius = r * 1.45f,
                        ),
                        center = Offset(cx, cy),
                        radius = r * 1.45f,
                    )
                    val orbPath = Path().apply {
                        addOval(
                            androidx.compose.ui.geometry.Rect(
                                cx - r,
                                cy - r,
                                cx + r,
                                cy + r,
                            ),
                        )
                    }
                    clipPath(orbPath) {
                        drawCircle(Color(0xFF0E1222), radius = r, center = Offset(cx, cy))
                        val palette = when (state) {
                            VoiceState.Error -> listOf(Color(0xD8FF453A), Color(0xCCFF9F0A), Color(0x99FF375F))
                            VoiceState.Thinking -> listOf(Color(0xD8BF5AF2), Color(0xCC5E5CE6), Color(0xBBF472B6))
                            VoiceState.Speaking -> listOf(Color(0xD838BDF8), Color(0xCC34D399), Color(0xBB60A5FA))
                            else -> listOf(Color(0xE038BDF8), Color(0xD00A84FF), Color(0xB8818CF8))
                        }
                        val speed = when (state) {
                            VoiceState.Thinking -> 1.8f
                            VoiceState.Speaking -> 2.2f
                            VoiceState.Listening -> 1.2f + level * 1.6f
                            else -> 0.8f
                        }
                        val orbit = r * (0.34f + if (state == VoiceState.Listening) level * 0.12f else 0.04f)
                        for (i in 0 until 3) {
                            val angle = phase * speed + i * (Math.PI * 2.0 / 3.0).toFloat()
                            val bx = cx + cos(angle) * orbit
                            val by = cy + sin(angle) * orbit
                            val br = r * (0.82f + 0.14f * sin(phase * 2f + i))
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(palette[i], Color.Transparent),
                                    center = Offset(bx, by),
                                    radius = br,
                                ),
                                center = Offset(bx, by),
                                radius = br,
                            )
                        }
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(Color(0x88FFFFFF), Color.Transparent),
                                center = Offset(cx - r * 0.30f, cy - r * 0.34f),
                                radius = r * 0.62f,
                            ),
                            center = Offset(cx - r * 0.25f, cy - r * 0.28f),
                            radius = r * 0.62f,
                        )
                    }
                    drawCircle(
                        color = Color(0x52FFFFFF),
                        radius = r - 0.5.dp.toPx(),
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.dp.toPx()),
                    )
                }

                Spacer(Modifier.width(18.dp))

                val primary = when {
                    VoiceAssistant.userText.isNotBlank() && state == VoiceState.Listening -> "“${VoiceAssistant.userText}”"
                    VoiceAssistant.assistantText.isNotBlank() -> VoiceAssistant.assistantText
                    VoiceAssistant.userText.isNotBlank() -> "“${VoiceAssistant.userText}”"
                    else -> VoiceAssistant.statusHint.ifBlank { "AC+ 语音助手" }
                }
                BasicText(
                    text = primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = Type.Callout.copy(
                        color = Color(0xFFF5F7FA),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    modifier = Modifier.weight(1f),
                )
                val rightHint = VoiceAssistant.statusHint.takeIf { it.isNotBlank() && it != primary }
                if (rightHint != null) {
                    Spacer(Modifier.width(24.dp))
                    BasicText(
                        text = rightHint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = Type.Caption.copy(
                            color = Color(0x9EEBEBF5),
                            fontSize = 13.sp,
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Apple TV / tvOS first-party 16:9 tile banner for the built-in Voice Assistant:
 * Quiet deep obsidian-midnight canvas + single centered Liquid Glass optical lens with
 * restrained internal iridescent rim + precision-drawn white microphone emblem.
 */
fun buildVoiceTileBanner(w: Int, h: Int): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = AndroidCanvas(bmp)
    val wf = w.toFloat()
    val hf = h.toFloat()
    val cx = wf * 0.5f
    val cy = hf * 0.5f

    // 1. Quiet deep obsidian-midnight canvas (Apple TV Dark Mode restraint)
    val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, wf, hf,
            intArrayOf(0xFF101423.toInt(), 0xFF161A2E.toInt(), 0xFF0A0D16.toInt()),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    c.drawRect(0f, 0f, wf, hf, bg)

    // 2. Single restrained ambient optical halo behind the lens
    val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            cx, cy, hf * 0.68f,
            intArrayOf(0x460A84FF, 0x265E5CE6, 0x00000000),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    c.drawCircle(cx, cy, hf * 0.68f, haloPaint)

    // 3. Centered Liquid Glass optical lens with internal iridescent refraction
    val discR = hf * 0.36f
    val lensClip = android.graphics.Path().apply { addCircle(cx, cy, discR, android.graphics.Path.Direction.CW) }
    c.save()
    c.clipPath(lensClip)

    val discFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            cx, cy - discR, cx, cy + discR,
            intArrayOf(0xFF1E243B.toInt(), 0xFF121526.toInt()),
            null,
            Shader.TileMode.CLAMP,
        )
    }
    c.drawCircle(cx, cy, discR, discFill)

    // Subtle internal cyan-blue & violet optical sheen inside the glass sphere
    val innerBlue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            cx - discR * 0.42f, cy - discR * 0.32f, discR * 1.05f,
            0x7038BDF8, 0x00000000, Shader.TileMode.CLAMP,
        )
    }
    c.drawCircle(cx - discR * 0.42f, cy - discR * 0.32f, discR * 1.05f, innerBlue)

    val innerViolet = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            cx + discR * 0.42f, cy + discR * 0.36f, discR * 1.05f,
            0x66BF5AF2, 0x00000000, Shader.TileMode.CLAMP,
        )
    }
    c.drawCircle(cx + discR * 0.42f, cy + discR * 0.36f, discR * 1.05f, innerViolet)

    // Top-lit optical glass crescent sheen
    val topSpecular = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            cx, cy - discR, cx, cy,
            intArrayOf(0x40FFFFFF, 0x08FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    c.drawCircle(cx, cy, discR, topSpecular)
    c.restore()

    // Crisp hairline optical rim
    val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = hf * 0.013f
        shader = LinearGradient(
            cx, cy - discR, cx, cy + discR,
            intArrayOf(0x66FFFFFF, 0x22FFFFFF, 0x16FFFFFF),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    c.drawCircle(cx, cy, discR, ringPaint)

    // 4. Precision-drawn white microphone emblem (subtle drop shadow + crisp white pass)
    val micW = hf * 0.165f
    val micH = hf * 0.295f
    val micTop = cy - hf * 0.215f
    val micBottom = micTop + micH
    val strokeW = hf * 0.042f
    val cradlePad = hf * 0.065f
    val cradleTop = micTop + micH * 0.36f
    val cradleBottom = micBottom + cradlePad
    val cradleRect = RectF(
        cx - micW * 0.5f - cradlePad,
        cradleTop,
        cx + micW * 0.5f + cradlePad,
        cradleBottom,
    )
    val stemBottom = cradleBottom + hf * 0.072f
    val baseHalfW = hf * 0.10f

    fun drawMic(dy: Float, fillColor: Int, strokeColor: Int) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeW
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = strokeColor
        }
        val capsule = RectF(cx - micW * 0.5f, micTop + dy, cx + micW * 0.5f, micBottom + dy)
        c.drawRoundRect(capsule, micW * 0.5f, micW * 0.5f, fill)

        val arc = RectF(cradleRect.left, cradleRect.top + dy, cradleRect.right, cradleRect.bottom + dy)
        c.drawArc(arc, 0f, 180f, false, stroke)
        c.drawLine(cx, cradleBottom + dy, cx, stemBottom + dy, stroke)
        c.drawLine(cx - baseHalfW, stemBottom + dy, cx + baseHalfW, stemBottom + dy, stroke)
    }

    drawMic(hf * 0.022f, AndroidColor.argb(80, 6, 8, 22), AndroidColor.argb(80, 6, 8, 22))
    drawMic(0f, 0xFFF8FAFC.toInt(), 0xF2F8FAFC.toInt())

    return bmp
}
