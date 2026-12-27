package com.acplus.tv.smarthome

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.acplus.tv.system.Sounds
import com.acplus.tv.ui.components.isSelect
import com.acplus.tv.ui.theme.LocalReducedMotion
import com.acplus.tv.ui.theme.Type
import com.acplus.tv.wallpaper.PhoneServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class PlacedWidget(
    val entity: HaEntity,
    val size: WidgetSize,
    val col: Int,
    val row: Int,
    val spanCols: Int,
    val spanRows: Int,
)

/**
 * Packs widgets cleanly into a 4-column x 2-row Apple HomeKit bento grid:
 * - Small (1x1): compact square
 * - Medium (2x1): standard landscape tile (4 fit in 4x2)
 * - Large (2x2): vertical/tall tile with inline action buttons (2 fit side-by-side)
 * - ExtraLarge (4x2): full-width tile with complete inline controls
 */
private fun layoutBentoWidgets(entities: List<HaEntity>): List<PlacedWidget> {
    val cols = 4
    val rows = 2
    val occ = Array(rows) { BooleanArray(cols) }
    val out = ArrayList<PlacedWidget>()

    fun fits(r: Int, c: Int, sc: Int, sr: Int): Boolean {
        if (r + sr > rows || c + sc > cols) return false
        for (rr in r until r + sr) {
            for (cc in c until c + sc) {
                if (occ[rr][cc]) return false
            }
        }
        return true
    }

    fun occupy(r: Int, c: Int, sc: Int, sr: Int) {
        for (rr in r until r + sr) {
            for (cc in c until c + sc) {
                occ[rr][cc] = true
            }
        }
    }

    for (ent in entities) {
        val sz = HomeAssistant.sizeOf(ent.entityId)
        val sc = sz.spanCols.coerceAtMost(cols)
        val sr = sz.spanRows.coerceAtMost(rows)
        var placed = false
        outer@ for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (fits(r, c, sc, sr)) {
                    occupy(r, c, sc, sr)
                    out.add(PlacedWidget(ent, sz, c, r, sc, sr))
                    placed = true
                    break@outer
                }
            }
        }
        if (!placed) break
    }
    return out
}

/**
 * Pure native Apple HomeKit / tvOS Focus Stage Hero panel.
 *
 * - Synced to `/map/0` automatically, titled "AC 家".
 * - Supports 4 widget sizes (小 1x1, 中 2x1, 大 2x2 with buttons, 超大 4x2 with full buttons).
 * - Long-press OK (or Menu key) on any widget opens a Liquid Glass context menu to resize or hide it.
 */
@Composable
internal fun SmartHomeHeroStage(
    plateTop: Dp,
    focusRequester: FocusRequester,
    enabled: Boolean,
    active: Boolean,
    onExitUp: () -> Unit,
    onExitDown: () -> Unit,
    onOpenFullPanel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val configured = HomeAssistant.isConfigured
    val heroItems = HomeAssistant.heroEntities
    val cam = HomeAssistant.activeCamera
    val reduced = LocalReducedMotion.current
    val placed = remember(heroItems, HomeAssistant.widgetSizes, HomeAssistant.version) {
        layoutBentoWidgets(heroItems)
    }

    var focused by remember { mutableStateOf(false) }
    var selectedIdx by remember { mutableIntStateOf(0) }
    var camBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var contextMenuEntity by remember { mutableStateOf<HaEntity?>(null) }
    var menuFocusIdx by remember { mutableIntStateOf(0) }
    var longPressFired by remember { mutableStateOf(false) }
    var ignoreSelectUntilUp by remember { mutableStateOf(false) }
    var longPressJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(active, configured) {
        if (active && configured) {
            HomeAssistant.refreshAsync()
        }
    }

    LaunchedEffect(active, configured, cam?.entityId) {
        if (!active || !configured || cam == null) {
            camBitmap = null
            return@LaunchedEffect
        }
        HomeAssistant.streamCameraFrames(cam.entityId) { bmp ->
            camBitmap = bmp
        }
    }

    val safeIdx = if (placed.isEmpty()) 0 else selectedIdx.coerceIn(0, placed.lastIndex)
    val stageH = (plateTop - 68.dp - 18.dp).coerceIn(220.dp, 360.dp)

    fun buildMenuOptions(ent: HaEntity): List<Pair<String, () -> Unit>> {
        val curSize = HomeAssistant.sizeOf(ent.entityId)
        return buildList {
            if (ent.domain == "light") {
                add("调节亮度与开关" to {
                    contextMenuEntity = null
                    HomeAssistant.quickEditorEntityId = ent.entityId
                })
            } else if (ent.domain == "climate") {
                add("调节温度与模式" to {
                    contextMenuEntity = null
                    HomeAssistant.quickEditorEntityId = ent.entityId
                })
            }
            WidgetSize.entries.forEach { sz ->
                val mark = if (curSize == sz) "✓ " else "   "
                add("${mark}尺寸：${sz.label}" to {
                    HomeAssistant.setWidgetSize(ent.entityId, sz)
                    contextMenuEntity = null
                })
            }
            add("隐藏此部件" to {
                HomeAssistant.hideEntity(ent.entityId)
                contextMenuEntity = null
            })
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0x99121318), Color(0xBD0B0D12), Color(0xDB08090D)),
                ),
            ),
    ) {
        val hasWarmLight = HomeAssistant.activeLightCount > 0 || !configured
        Canvas(Modifier.fillMaxSize()) {
            val primaryAura = if (hasWarmLight) Color(0x2EFF9F0A) else Color(0x2238BDF8)
            val secondaryAura = if (hasWarmLight) Color(0x16FFD60A) else Color(0x166366F1)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primaryAura, Color.Transparent),
                    center = Offset(size.width * 0.22f, size.height * 0.22f),
                    radius = size.width * 0.52f,
                ),
                center = Offset(size.width * 0.22f, size.height * 0.22f),
                radius = size.width * 0.52f,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(secondaryAura, Color.Transparent),
                    center = Offset(size.width * 0.78f, size.height * 0.30f),
                    radius = size.width * 0.42f,
                ),
                center = Offset(size.width * 0.78f, size.height * 0.30f),
                radius = size.width * 0.42f,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 66.dp, start = 56.dp, end = 56.dp)
                .height(stageH)
                .focusRequester(focusRequester)
                .onFocusChanged {
                    focused = it.isFocused
                    if (!it.isFocused) contextMenuEntity = null
                }
                .focusable(enabled)
                .onPreviewKeyEvent { e ->
                    if (!focused) return@onPreviewKeyEvent false
                    val code = e.nativeKeyEvent.keyCode

                    // Context menu active: intercept all navigation cleanly
                    val menuEnt = contextMenuEntity
                    if (menuEnt != null) {
                        if (e.isSelect() && ignoreSelectUntilUp) {
                            if (e.type == KeyEventType.KeyUp) ignoreSelectUntilUp = false
                            return@onPreviewKeyEvent true
                        }
                        val opts = buildMenuOptions(menuEnt)
                        if (e.type != KeyEventType.KeyDown) {
                            return@onPreviewKeyEvent code == NativeKeyEvent.KEYCODE_DPAD_UP ||
                                code == NativeKeyEvent.KEYCODE_DPAD_DOWN ||
                                code == NativeKeyEvent.KEYCODE_BACK ||
                                e.isSelect()
                        }
                        if (e.isSelect() && e.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent true
                        return@onPreviewKeyEvent when {
                            code == NativeKeyEvent.KEYCODE_DPAD_UP -> {
                                if (menuFocusIdx > 0) { menuFocusIdx--; Sounds.step() } else Sounds.limit()
                                true
                            }
                            code == NativeKeyEvent.KEYCODE_DPAD_DOWN -> {
                                if (menuFocusIdx < opts.lastIndex) { menuFocusIdx++; Sounds.step() } else Sounds.limit()
                                true
                            }
                            code == NativeKeyEvent.KEYCODE_BACK -> {
                                Sounds.focusMoved()
                                contextMenuEntity = null
                                true
                            }
                            e.isSelect() -> {
                                Sounds.select()
                                opts.getOrNull(menuFocusIdx)?.second?.invoke()
                                true
                            }
                            else -> true
                        }
                    }

                    // Reliable timer-based long-press detection on OK/Enter (works on all TV remotes, even without key repeat)
                    if (e.isSelect()) {
                        if (e.type == KeyEventType.KeyDown) {
                            if (e.nativeKeyEvent.repeatCount == 0) {
                                longPressFired = false
                                longPressJob?.cancel()
                                longPressJob = scope.launch {
                                    delay(460L)
                                    val ent = placed.getOrNull(safeIdx)?.entity
                                    if (focused && ent != null) {
                                        longPressFired = true
                                        ignoreSelectUntilUp = true
                                        Sounds.select()
                                        menuFocusIdx = 0
                                        contextMenuEntity = ent
                                    }
                                }
                            }
                            return@onPreviewKeyEvent true
                        } else if (e.type == KeyEventType.KeyUp) {
                            longPressJob?.cancel()
                            longPressJob = null
                            if (!longPressFired) {
                                val picked = placed.getOrNull(safeIdx)?.entity
                                if (!configured || picked == null) {
                                    Sounds.select()
                                    onOpenFullPanel()
                                } else when (picked.domain) {
                                    "climate", "light" -> {
                                        Sounds.select()
                                        HomeAssistant.quickEditorEntityId = picked.entityId
                                    }
                                    else -> {
                                        Sounds.toggle(turningOn = !picked.isActive)
                                        HomeAssistant.toggleOrTrigger(picked)
                                    }
                                }
                            }
                            longPressFired = false
                            return@onPreviewKeyEvent true
                        }
                    }

                    if (e.type != KeyEventType.KeyDown) {
                        return@onPreviewKeyEvent code == NativeKeyEvent.KEYCODE_DPAD_LEFT ||
                            code == NativeKeyEvent.KEYCODE_DPAD_RIGHT ||
                            code == NativeKeyEvent.KEYCODE_DPAD_UP ||
                            code == NativeKeyEvent.KEYCODE_DPAD_DOWN ||
                            code == NativeKeyEvent.KEYCODE_BACK ||
                            code == NativeKeyEvent.KEYCODE_MENU
                    }

                    when (code) {
                        NativeKeyEvent.KEYCODE_MENU -> {
                            placed.getOrNull(safeIdx)?.entity?.let { ent ->
                                Sounds.select()
                                menuFocusIdx = 0
                                contextMenuEntity = ent
                            }
                            true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> {
                            if (placed.size > 1 && safeIdx > 0) {
                                selectedIdx = safeIdx - 1
                                Sounds.step()
                            } else Sounds.limit()
                            true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (placed.size > 1 && safeIdx < placed.lastIndex) {
                                selectedIdx = safeIdx + 1
                                Sounds.step()
                            } else Sounds.limit()
                            true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_UP -> {
                            val cur = placed.getOrNull(safeIdx)
                            val above = if (cur != null && cur.row > 0) {
                                placed.indexOfFirst { it.row < cur.row && it.col <= cur.col && it.col + it.spanCols > cur.col }
                                    .takeIf { it >= 0 }
                                    ?: placed.indexOfFirst { it.row < cur.row }
                            } else -1
                            if (above >= 0) {
                                selectedIdx = above
                                Sounds.step()
                            } else {
                                Sounds.focusMoved()
                                onExitUp()
                            }
                            true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_DOWN -> {
                            val cur = placed.getOrNull(safeIdx)
                            val below = if (cur != null && cur.row + cur.spanRows < 2) {
                                placed.indexOfFirst { it.row >= cur.row + cur.spanRows && it.col <= cur.col && it.col + it.spanCols > cur.col }
                                    .takeIf { it >= 0 }
                                    ?: placed.indexOfFirst { it.row >= cur.row + cur.spanRows }
                            } else -1
                            if (below >= 0) {
                                selectedIdx = below
                                Sounds.step()
                            } else {
                                Sounds.focusMoved()
                                onExitDown()
                            }
                            true
                        }
                        NativeKeyEvent.KEYCODE_BACK -> {
                            Sounds.focusMoved()
                            onExitDown()
                            true
                        }
                        else -> false
                    }
                },
        ) {
            if (!configured) {
                UnconfiguredGuideCard(focused = focused)
            } else if (cam != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    CameraPreviewCard(
                        title = cam.name,
                        bitmap = camBitmap,
                        modifier = Modifier
                            .weight(0.45f)
                            .fillMaxHeight(),
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .weight(0.55f)
                            .fillMaxHeight(),
                    ) {
                        HomeKitHeaderBar(compact = true)
                        if (placed.isEmpty()) {
                            EmptyDevicesHint()
                        } else {
                            HomeKitBentoGrid(
                                placed = placed,
                                focused = focused && contextMenuEntity == null,
                                selectedIdx = safeIdx,
                                reduced = reduced,
                                modifier = Modifier.fillMaxWidth().weight(1f),
                            )
                        }
                    }
                }
            } else {
                Column(
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    HomeKitHeaderBar(compact = false)
                    if (placed.isEmpty()) {
                        EmptyDevicesHint()
                    } else {
                        HomeKitBentoGrid(
                            placed = placed,
                            focused = focused && contextMenuEntity == null,
                            selectedIdx = safeIdx,
                            reduced = reduced,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                    }
                }
            }

            // Liquid Glass Long-Press Widget Menu (resize: 小/中/大/超大 + hide + fine control)
            val menuEnt = contextMenuEntity
            if (menuEnt != null) {
                val opts = buildMenuOptions(menuEnt)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xA607080D)),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .width(340.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(Brush.verticalGradient(listOf(Color(0xF21D202A), Color(0xFA12141B))))
                            .border(1.dp, Color(0x3DFFFFFF), RoundedCornerShape(22.dp))
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                    ) {
                        BasicText(
                            text = menuEnt.name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = Type.Callout.copy(color = Color(0xFFF5F7FA), fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                        opts.forEachIndexed { idx, (label, _) ->
                            val isSel = idx == menuFocusIdx.coerceIn(0, opts.lastIndex)
                            val isDestructive = label.contains("隐藏")
                            val rowBg = when {
                                isSel && isDestructive -> Color(0xE6FF453A)
                                isSel -> Color(0xF0FFFFFF)
                                else -> Color.Transparent
                            }
                            val rowFg = when {
                                isSel && isDestructive -> Color.White
                                isSel -> Color(0xFF101218)
                                isDestructive -> Color(0xFFFF6961)
                                else -> Color(0xE6F5F7FA)
                            }
                            BasicText(
                                text = label,
                                maxLines = 1,
                                style = Type.Caption.copy(color = rowFg, fontSize = 13.5.sp, fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(rowBg)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeKitBentoGrid(
    placed: List<PlacedWidget>,
    focused: Boolean,
    selectedIdx: Int,
    reduced: Boolean,
    modifier: Modifier = Modifier,
) {
    val gap = 12.dp
    BoxWithConstraints(modifier = modifier) {
        val cellW = ((maxWidth - gap * 3) / 4f).coerceAtLeast(40.dp)
        val cellH = ((maxHeight - gap) / 2f).coerceAtLeast(72.dp)

        Box(Modifier.fillMaxSize()) {
            placed.forEachIndexed { idx, p ->
                val w = cellW * p.spanCols + gap * (p.spanCols - 1)
                val h = cellH * p.spanRows + gap * (p.spanRows - 1)
                val x = (cellW + gap) * p.col
                val y = (cellH + gap) * p.row
                HomeKitTile(
                    entity = p.entity,
                    size = p.size,
                    focused = focused && selectedIdx == idx,
                    reduced = reduced,
                    modifier = Modifier
                        .offset(x = x, y = y)
                        .width(w)
                        .height(h),
                )
            }
        }
    }
}

/**
 * Apple HIG 2026 layered Home header icon (matching the big Dock icon 1:1).
 */
@Composable
internal fun AppleHomeHeaderIcon(size: Dp) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.28f))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF28272E), Color(0xFF14151A)),
                    start = Offset.Zero,
                    end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
                ),
            )
            .border(0.8.dp, Color(0x38FFFFFF), RoundedCornerShape(size * 0.28f)),
    ) {
        Canvas(Modifier.size(size * 0.68f)) {
            val w = this.size.width
            val h = this.size.height
            val cx = w * 0.5f
            val cy = h * 0.52f

            fun house(sc: Float, yOff: Float): Path {
                val s = h * 0.48f * sc
                return Path().apply {
                    moveTo(cx, cy - s * 0.90f + yOff)
                    lineTo(cx + s * 1.02f, cy - s * 0.08f + yOff)
                    lineTo(cx + s * 0.82f, cy - s * 0.08f + yOff)
                    lineTo(cx + s * 0.82f, cy + s * 0.86f + yOff)
                    lineTo(cx - s * 0.82f, cy + s * 0.86f + yOff)
                    lineTo(cx - s * 0.82f, cy - s * 0.08f + yOff)
                    lineTo(cx - s * 1.02f, cy - s * 0.08f + yOff)
                    close()
                }
            }
            drawPath(
                house(1.0f, 0f),
                brush = Brush.verticalGradient(listOf(Color(0xFFFFB340), Color(0xFFFF8A00), Color(0xFFD96500))),
            )
            drawPath(
                house(0.72f, h * 0.11f),
                brush = Brush.verticalGradient(listOf(Color(0xC2FFE066), Color(0xB0FFB800))),
            )
            drawPath(
                house(0.46f, h * 0.21f),
                brush = Brush.verticalGradient(listOf(Color(0xE0FFF5CC), Color(0xC0FFD60A))),
            )
        }
    }
}

@Composable
private fun HomeKitHeaderBar(compact: Boolean) {
    val stats = buildList {
        if (HomeAssistant.ambientTemp.isNotBlank()) add("室内 ${HomeAssistant.ambientTemp}")
        if (HomeAssistant.ambientHumidity.isNotBlank()) add("湿度 ${HomeAssistant.ambientHumidity}")
        if (HomeAssistant.activeLightCount > 0) add("${HomeAssistant.activeLightCount} 盏灯开启")
        else if (HomeAssistant.connected) add("灯光全关")
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AppleHomeHeaderIcon(size = if (compact) 30.dp else 36.dp)
            BasicText(
                text = "AC 家",
                style = Type.Title.copy(
                    color = Color(0xFFF5F7FA),
                    fontSize = if (compact) 22.sp else 27.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
            )
            val connColor = if (HomeAssistant.connected) Color(0xFF30D158) else Color(0xFFFF9F0A)
            val connText = when {
                HomeAssistant.loading -> "同步中…"
                HomeAssistant.connected -> "已连接"
                else -> "未连接"
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(Color(0x20FFFFFF))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Box(Modifier.size(6.5.dp).clip(CircleShape).background(connColor))
                BasicText(
                    text = connText,
                    style = Type.Caption.copy(color = Color(0xDCEBEBF5), fontSize = 11.5.sp),
                )
            }
        }
        if (stats.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                stats.forEach { pill ->
                    BasicText(
                        text = pill,
                        style = Type.Caption.copy(
                            color = Color(0xE6FFFFFF),
                            fontSize = if (compact) 12.sp else 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(Color(0x20FFFFFF))
                            .border(0.8.dp, Color(0x28FFFFFF), RoundedCornerShape(99.dp))
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

/**
 * Signature Apple HomeKit tile supporting 4 adaptive widget sizes (小 / 中 / 大 / 超大).
 */
@Composable
internal fun HomeKitTile(
    entity: HaEntity,
    size: WidgetSize = WidgetSize.Medium,
    focused: Boolean,
    reduced: Boolean,
    modifier: Modifier = Modifier,
) {
    val active = entity.isActive
    val accent = entityAccentColor(entity)
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.035f else 1f,
        animationSpec = if (reduced) tween(0) else spring(dampingRatio = 0.82f, stiffness = 360f),
        label = "hk-scale",
    )
    val activeBg = when {
        entity.domain == "climate" && entity.state.equals("heat", true) ->
            if (focused) Color(0xFAFFF3EB) else Color(0xECFFEFE4)
        entity.domain == "climate" && entity.state.equals("cool", true) ->
            if (focused) Color(0xFAEEF7FF) else Color(0xECE6F3FF)
        entity.domain == "climate" && entity.state.equals("dry", true) ->
            if (focused) Color(0xFAFFF8EB) else Color(0xECFFF4DF)
        focused -> Color(0xF8FFFFFF)
        else -> Color(0xE8F5F6FA)
    }
    val cardBg by animateColorAsState(
        targetValue = when {
            active -> activeBg
            focused -> Color(0x47FFFFFF)
            else -> Color(0x26FFFFFF)
        },
        animationSpec = tween(180),
        label = "hk-bg",
    )
    val titleColor = if (active) Color(0xFF14161D) else Color(0xFFF5F7FA)
    val subColor = if (active) Color(0xB314161D) else Color(0x99EBEBF5)
    val borderColor = when {
        focused && active -> accent
        focused -> Color(0xE6FFFFFF)
        active -> Color(0x66FFFFFF)
        else -> Color(0x28FFFFFF)
    }
    val shape = RoundedCornerShape(if (size == WidgetSize.Small) 20.dp else 22.dp)
    val isLarge = size == WidgetSize.Large

    Column(
        verticalArrangement = Arrangement.SpaceBetween,
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(cardBg)
            .border(if (focused) 2.2.dp else 1.dp, borderColor, shape)
            .padding(
                horizontal = if (size == WidgetSize.Small) 11.dp else 16.dp,
                vertical = if (size == WidgetSize.Small) 10.dp else 14.dp,
            ),
    ) {
        // Top row: icon badge + primary numeric readout (temp / brightness)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(if (size == WidgetSize.Small) 30.dp else if (isLarge) 38.dp else 34.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            active -> accent
                            entity.domain == "scene" || entity.domain == "script" -> accent.copy(alpha = 0.28f)
                            else -> Color(0x26FFFFFF)
                        },
                    ),
            ) {
                HomeKitVectorGlyph(
                    domain = entity.domain,
                    state = entity.state,
                    tint = if (active) Color.White else if (entity.domain == "scene") accent else Color(0xDDFFFFFF),
                    modifier = Modifier.size(if (size == WidgetSize.Small) 16.dp else 19.dp),
                )
            }
            if (entity.domain == "climate") {
                val deg = entity.targetTemp.toDoubleOrNull()?.toInt()?.let { "${it}°" }
                    ?: entity.currentTemp.toDoubleOrNull()?.toInt()?.let { "${it}°" }
                if (deg != null) {
                    BasicText(
                        text = deg,
                        style = Type.Title.copy(
                            color = if (active) accent else Color(0xCCEBEBF5),
                            fontSize = if (size == WidgetSize.Small) 16.sp else if (isLarge) 28.sp else 21.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
            } else if (entity.domain == "light" && active && entity.brightnessPct != null) {
                BasicText(
                    text = "${entity.brightnessPct}%",
                    style = Type.Caption.copy(
                        color = accent,
                        fontSize = if (size == WidgetSize.Small) 11.5.sp else if (isLarge) 18.sp else 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
            }
        }

        // Middle visual bar & inline action pills for Large (2x2) widgets
        if (isLarge) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (entity.domain == "light") {
                    val frac = if (active) ((entity.brightnessPct ?: 100) / 100f).coerceIn(0.05f, 1f) else 0f
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(if (active) Color(0x22000000) else Color(0x24FFFFFF)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(frac)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(99.dp))
                                .background(accent),
                        )
                    }
                }
                val pills = when (entity.domain) {
                    "light" -> listOf("开关", "调亮度")
                    "climate" -> listOf("调温", "切模式")
                    "vacuum" -> listOf(if (active) "回充" else "开始清扫")
                    "cover" -> listOf("打开", "关闭")
                    else -> listOf(if (active) "关闭" else "开启")
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    pills.forEach { label ->
                        BasicText(
                            text = label,
                            maxLines = 1,
                            style = Type.Caption.copy(
                                color = if (active) Color(0xFF1A1C24) else Color(0xE6FFFFFF),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(if (active) Color(0x1C000000) else Color(0x24FFFFFF))
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
            }
        }

        // Bottom: title + live state
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                text = entity.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = Type.Callout.copy(
                    color = titleColor,
                    fontSize = if (size == WidgetSize.Small) 13.sp else if (isLarge) 16.5.sp else 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
            )
            if (size != WidgetSize.Small) {
                BasicText(
                    text = entity.displayState,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = Type.Caption.copy(
                        color = subColor,
                        fontSize = if (isLarge) 13.sp else 11.5.sp,
                    ),
                )
            }
        }
    }
}

@Composable
private fun CameraPreviewCard(
    title: String,
    bitmap: Bitmap?,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(Color(0xCC12141B))
            .border(1.dp, Color(0x30FFFFFF), shape),
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = title,
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.High,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            BasicText(
                text = "正在连接实时画面…",
                style = Type.Caption.copy(color = Color(0x99EBEBF5), fontSize = 14.sp),
                modifier = Modifier.align(Alignment.Center),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(14.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0x990B0D12))
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(Color(0xFFFF453A)))
            BasicText(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = Type.Caption.copy(color = Color(0xFFF5F7FA), fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
            )
        }
    }
}

@Composable
private fun UnconfiguredGuideCard(focused: Boolean) {
    val shape = RoundedCornerShape(22.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(26.dp),
        modifier = Modifier
            .fillMaxSize()
            .clip(shape)
            .background(Color(0x24FFFFFF))
            .border(if (focused) 1.8.dp else 1.dp, if (focused) Color(0xCCFFFFFF) else Color(0x28FFFFFF), shape)
            .padding(horizontal = 36.dp, vertical = 28.dp),
    ) {
        AppleHomeHeaderIcon(size = 76.dp)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicText(
                text = "AC 家 · Home Assistant",
                style = Type.Title.copy(color = Color(0xFFF5F7FA), fontSize = 26.sp, fontWeight = FontWeight.SemiBold),
            )
            BasicText(
                text = "自动同步 Home Assistant 地图视图设备，以 Apple HomeKit 风格实时控制灯光、空调、扫地机与监控画面。",
                style = Type.Body.copy(color = Color(0xCCEBEBF5), fontSize = 15.sp),
            )
            BasicText(
                text = "请在「个性化 → 扫码进后台（:${PhoneServer.PORT}）→ 更多 → AC 家」填入 HA 地址与长期访问令牌",
                style = Type.Caption.copy(color = Color(0xFFFFD60A), fontSize = 13.5.sp),
            )
        }
    }
}

@Composable
private fun EmptyDevicesHint() {
    BasicText(
        text = if (HomeAssistant.loading) "正在同步 Home Assistant 设备…" else "当前地图视图下暂无可见部件（可在完整面板恢复隐藏部件）。",
        style = Type.Body.copy(color = Color(0xB3EBEBF5), fontSize = 15.sp),
    )
}

internal fun entityAccentColor(entity: HaEntity): Color {
    if (entity.domain == "climate") {
        return when (entity.state.lowercase()) {
            "heat" -> Color(0xFFFF6B2C)       // Apple HomeKit warm heating orange
            "cool" -> Color(0xFF0A84FF)       // Apple HomeKit cool icy blue
            "dry" -> Color(0xFFFFB340)        // Warm dehumidify amber
            "fan_only" -> Color(0xFF32ADE6)   // Fresh breeze cyan
            "auto", "heat_cool" -> Color(0xFF30D158) // Balanced auto emerald
            else -> Color(0xFF0A84FF)
        }
    }
    return domainAccentColor(entity.domain)
}

internal fun domainAccentColor(domain: String): Color = when (domain) {
    "light" -> Color(0xFFFF9F0A)
    "scene", "script" -> Color(0xFFBF5AF2)
    "climate" -> Color(0xFF0A84FF)
    "vacuum" -> Color(0xFF30D158)
    "cover" -> Color(0xFF30D158)
    "fan" -> Color(0xFF32ADE6)
    "lock" -> Color(0xFFFF453A)
    else -> Color(0xFF0A84FF)
}

@Composable
internal fun HomeKitVectorGlyph(
    domain: String,
    tint: Color,
    modifier: Modifier = Modifier,
    state: String = "",
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.5f
        val sw = (w * 0.11f).coerceAtLeast(1.8f)
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (domain) {
            "light" -> {
                drawCircle(tint, radius = w * 0.22f, center = Offset(cx, cy))
                for (i in 0 until 8) {
                    val a = i * (Math.PI / 4.0)
                    val r1 = w * 0.33f
                    val r2 = w * 0.46f
                    drawLine(
                        tint,
                        Offset(cx + (kotlin.math.cos(a) * r1).toFloat(), cy + (kotlin.math.sin(a) * r1).toFloat()),
                        Offset(cx + (kotlin.math.cos(a) * r2).toFloat(), cy + (kotlin.math.sin(a) * r2).toFloat()),
                        strokeWidth = sw,
                        cap = StrokeCap.Round,
                    )
                }
            }
            "climate" -> {
                when (state.lowercase()) {
                    "heat" -> {
                        // Crisp Apple SF-Symbol style flame (two-tongue fire silhouette)
                        val flame = Path().apply {
                            moveTo(cx + w * 0.04f, h * 0.08f)
                            cubicTo(w * 0.72f, h * 0.28f, w * 0.88f, h * 0.50f, w * 0.80f, h * 0.74f)
                            cubicTo(w * 0.74f, h * 0.88f, w * 0.58f, h * 0.92f, cx, h * 0.92f)
                            cubicTo(w * 0.30f, h * 0.92f, w * 0.16f, h * 0.78f, w * 0.18f, h * 0.58f)
                            cubicTo(w * 0.19f, h * 0.45f, w * 0.28f, h * 0.36f, w * 0.34f, h * 0.30f)
                            cubicTo(w * 0.33f, h * 0.42f, w * 0.38f, h * 0.48f, w * 0.44f, h * 0.44f)
                            cubicTo(w * 0.46f, h * 0.30f, w * 0.48f, h * 0.18f, cx + w * 0.04f, h * 0.08f)
                            close()
                        }
                        drawPath(flame, tint)
                    }
                    "dry" -> {
                        // Clean symmetric water droplet with subtle inner highlight stroke
                        val drop = Path().apply {
                            moveTo(cx, h * 0.12f)
                            cubicTo(w * 0.72f, h * 0.44f, w * 0.80f, h * 0.72f, w * 0.72f, h * 0.82f)
                            cubicTo(w * 0.64f, h * 0.91f, w * 0.36f, h * 0.91f, w * 0.28f, h * 0.82f)
                            cubicTo(w * 0.20f, h * 0.72f, w * 0.28f, h * 0.44f, cx, h * 0.12f)
                            close()
                        }
                        drawPath(drop, tint, style = stroke)
                    }
                    "fan_only" -> {
                        // Three clean breeze lines for fan mode
                        listOf(0.30f, 0.52f, 0.74f).forEachIndexed { idx, y ->
                            val r = if (idx == 1) 0.88f else 0.74f
                            drawLine(tint, Offset(w * 0.14f, h * y), Offset(w * r, h * y), strokeWidth = sw, cap = StrokeCap.Round)
                        }
                    }
                    else -> {
                        // Snowflake glyph for cooling / auto / off
                        for (i in 0 until 3) {
                            val a = i * (Math.PI / 3.0)
                            val r = w * 0.44f
                            val dx = (kotlin.math.cos(a) * r).toFloat()
                            val dy = (kotlin.math.sin(a) * r).toFloat()
                            drawLine(tint, Offset(cx - dx, cy - dy), Offset(cx + dx, cy + dy), strokeWidth = sw, cap = StrokeCap.Round)
                        }
                        drawCircle(tint, radius = w * 0.13f, center = Offset(cx, cy))
                    }
                }
            }
            "vacuum" -> {
                drawCircle(tint, radius = w * 0.40f, center = Offset(cx, cy), style = stroke)
                drawCircle(tint, radius = w * 0.13f, center = Offset(cx, cy - h * 0.08f))
                drawLine(tint, Offset(cx - w * 0.16f, cy + h * 0.20f), Offset(cx + w * 0.16f, cy + h * 0.20f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            "cover" -> {
                val left = w * 0.14f
                val right = w * 0.86f
                listOf(0.22f, 0.44f, 0.66f, 0.84f).forEach { y ->
                    drawLine(tint, Offset(left, h * y), Offset(right, h * y), strokeWidth = sw, cap = StrokeCap.Round)
                }
            }
            "scene", "script" -> {
                val p = Path().apply {
                    moveTo(cx, h * 0.08f)
                    lineTo(cx + w * 0.13f, cy - h * 0.13f)
                    lineTo(w * 0.92f, cy)
                    lineTo(cx + w * 0.13f, cy + h * 0.13f)
                    lineTo(cx, h * 0.92f)
                    lineTo(cx - w * 0.13f, cy + h * 0.13f)
                    lineTo(w * 0.08f, cy)
                    lineTo(cx - w * 0.13f, cy - h * 0.13f)
                    close()
                }
                drawPath(p, tint)
            }
            else -> {
                drawArc(
                    color = tint,
                    startAngle = -52f,
                    sweepAngle = 284f,
                    useCenter = false,
                    topLeft = Offset(w * 0.16f, h * 0.18f),
                    size = Size(w * 0.68f, h * 0.68f),
                    style = stroke,
                )
                drawLine(tint, Offset(cx, h * 0.10f), Offset(cx, cy), strokeWidth = sw, cap = StrokeCap.Round)
            }
        }
    }
}
