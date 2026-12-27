package com.acplus.tv.smarthome

import android.graphics.Bitmap
import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.acplus.tv.system.Sounds
import com.acplus.tv.ui.components.isSelect
import com.acplus.tv.ui.theme.Type
import com.acplus.tv.wallpaper.PhoneServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SmartHomeTab(val label: String, val domains: Set<String>) {
    All("全部", HaEntity.CONTROLLABLE_DOMAINS),
    Scenes("场景", setOf("scene", "script")),
    Lights("灯光", setOf("light")),
    Climate("空调", setOf("climate")),
    Vacuum("扫地机", setOf("vacuum")),
    Switches("开关", setOf("switch", "fan", "input_boolean", "lock")),
    Covers("窗帘", setOf("cover")),
    Cameras("摄像头", setOf("camera")),
}

/**
 * Standalone floating Light/Climate editor overlay triggered directly from a Hero widget.
 * Never opens Overlay.SmartHome, so the Hero stage and live camera stay completely mounted
 * with ZERO flicker, and pressing BACK once returns focus to the exact same Hero widget!
 */
@Composable
fun SmartHomeQuickEditorOverlay(
    onDismissed: () -> Unit,
) {
    val entityId = HomeAssistant.quickEditorEntityId
    val entity = entityId?.let { id -> HomeAssistant.entities.firstOrNull { it.entityId == id } }
    AnimatedVisibility(
        visible = entity != null,
        enter = fadeIn(tween(160)),
        exit = fadeOut(tween(140)),
    ) {
        val target = entity ?: return@AnimatedVisibility
        fun close() {
            HomeAssistant.quickEditorEntityId = null
            onDismissed()
        }
        BackHandler(enabled = true) {
            Sounds.back()
            close()
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { e ->
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_BACK) {
                        Sounds.back()
                        close()
                        true
                    } else false
                },
        ) {
            when (target.domain) {
                "climate" -> ClimateControlOverlay(entity = target)
                "light" -> LightControlOverlay(entity = target)
                else -> LaunchedEffect(target.entityId) { close() }
            }
        }
    }
}

/**
 * Full-screen Apple TV frosted glass Smart Home control panel opened when clicking
 * the built-in "AC 家" tile.
 */
@Composable
fun SmartHomeDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)),
        exit = fadeOut(tween(160)),
    ) {
        var activeTab by remember { mutableStateOf(SmartHomeTab.All) }
        var climateEditorId by remember { mutableStateOf<String?>(null) }
        var lightEditorId by remember { mutableStateOf<String?>(null) }
        val firstTabRequester = remember { FocusRequester() }
        val camBitmaps = remember { mutableStateMapOf<String, Bitmap>() }

        LaunchedEffect(visible) {
            if (visible) {
                if (HomeAssistant.isConfigured) HomeAssistant.refreshAsync()
                delay(60)
                if (climateEditorId == null && lightEditorId == null) {
                    runCatching { firstTabRequester.requestFocus() }
                }
            } else {
                climateEditorId = null
                lightEditorId = null
            }
        }

        fun closeSubEditor() {
            climateEditorId = null
            lightEditorId = null
        }

        BackHandler(enabled = visible) {
            Sounds.back()
            if (climateEditorId != null || lightEditorId != null) {
                closeSubEditor()
            } else {
                onDismiss()
            }
        }

        // Stream live MJPEG camera feeds only while the Cameras tab is active
        val cams = HomeAssistant.cameras
        LaunchedEffect(visible, activeTab, cams.map { it.entityId }) {
            if (!visible || activeTab != SmartHomeTab.Cameras || cams.isEmpty()) return@LaunchedEffect
            coroutineScope {
                cams.take(4).forEach { cam ->
                    launch {
                        HomeAssistant.streamCameraFrames(cam.entityId) { bmp ->
                            camBitmaps[cam.entityId] = bmp
                        }
                    }
                }
            }
        }

        val availableTabs = remember(HomeAssistant.entities.size, HomeAssistant.version) {
            val scoped = HomeAssistant.scopedEntities
            SmartHomeTab.entries.filter { tab ->
                when (tab) {
                    SmartHomeTab.All -> true
                    SmartHomeTab.Cameras -> HomeAssistant.cameras.isNotEmpty()
                    else -> scoped.any { it.domain in tab.domains && !it.state.equals("unavailable", true) }
                }
            }
        }
        if (activeTab !in availableTabs) activeTab = SmartHomeTab.All

        val shownEntities = remember(activeTab, HomeAssistant.entities.toList(), HomeAssistant.version) {
            when (activeTab) {
                SmartHomeTab.All -> HomeAssistant.controllableEntities
                SmartHomeTab.Cameras -> HomeAssistant.cameras
                else -> HomeAssistant.scopedEntities.filter { it.domain in activeTab.domains && !it.state.equals("unavailable", true) }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xD9090B10))
                .onPreviewKeyEvent { e ->
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_BACK) {
                        Sounds.back()
                        if (climateEditorId != null || lightEditorId != null) {
                            closeSubEditor()
                        } else {
                            onDismiss()
                        }
                        true
                    } else false
                }
                .padding(horizontal = 56.dp, vertical = 40.dp),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(20.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .focusProperties {
                        onExit = {
                            if (requestedFocusDirection == FocusDirection.Up ||
                                requestedFocusDirection == FocusDirection.Down ||
                                requestedFocusDirection == FocusDirection.Left ||
                                requestedFocusDirection == FocusDirection.Right
                            ) {
                                cancelFocusChange()
                            }
                        }
                    }
                    .focusGroup()
                    .clip(RoundedCornerShape(28.dp))
                    .background(
                        Brush.verticalGradient(listOf(Color(0xE6181A22), Color(0xF2101218))),
                    )
                    .border(1.dp, Color(0x2EFFFFFF), RoundedCornerShape(28.dp))
                    .padding(horizontal = 34.dp, vertical = 28.dp),
            ) {
                // Header
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        BasicText(
                            text = "AC 家",
                            style = Type.Title.copy(color = Color(0xFFF5F7FA), fontSize = 28.sp, fontWeight = FontWeight.SemiBold),
                        )
                        val infoText = when {
                            !HomeAssistant.isConfigured -> "尚未配置 Home Assistant"
                            HomeAssistant.loading -> "正在同步设备…"
                            HomeAssistant.connected -> {
                                buildList {
                                    if (HomeAssistant.ambientTemp.isNotBlank()) add(HomeAssistant.ambientTemp)
                                    if (HomeAssistant.ambientHumidity.isNotBlank()) add("湿度 ${HomeAssistant.ambientHumidity}")
                                    add("${HomeAssistant.controllableEntities.size} 个可控项")
                                }.joinToString(" · ")
                            }
                            else -> HomeAssistant.lastError.ifBlank { "连接失败" }
                        }
                        BasicText(
                            text = infoText,
                            style = Type.Caption.copy(color = Color(0xB3EBEBF5), fontSize = 14.sp),
                        )
                    }
                    if (HomeAssistant.isConfigured) {
                        val hasRestore = HomeAssistant.hiddenEntityIds.isNotEmpty()
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (hasRestore) {
                                DialogPillButton(
                                    label = "恢复隐藏 (${HomeAssistant.hiddenEntityIds.size})",
                                    selected = false,
                                    blockUp = true,
                                    blockLeft = true,
                                    onClick = { HomeAssistant.restoreHiddenEntities() },
                                )
                            }
                            DialogPillButton(
                                label = "刷新状态",
                                selected = false,
                                blockUp = true,
                                blockLeft = !hasRestore,
                                blockRight = true,
                                onClick = { HomeAssistant.refreshAsync() },
                            )
                        }
                    }
                }

                if (!HomeAssistant.isConfigured) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            BasicText(
                                text = "请先在手机网页后台连接 Home Assistant",
                                style = Type.Title.copy(color = Color(0xFFF5F7FA), fontSize = 22.sp, fontWeight = FontWeight.Medium),
                            )
                            BasicText(
                                text = "个性化 → 扫码进后台（:${PhoneServer.PORT}）→ 更多 → AC 家，填入 HA 地址和长期访问令牌即可自动同步米家 / HomeKit 全屋设备。",
                                style = Type.Body.copy(color = Color(0xB3EBEBF5), fontSize = 15.sp),
                            )
                        }
                    }
                } else {
                    // Category Tabs
                    val noGridBelow = shownEntities.isEmpty() || activeTab == SmartHomeTab.Cameras
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        availableTabs.forEachIndexed { idx, tab ->
                            DialogPillButton(
                                label = tab.label,
                                selected = activeTab == tab,
                                blockLeft = idx == 0,
                                blockRight = idx == availableTabs.lastIndex,
                                blockDown = noGridBelow,
                                onFocused = {
                                    if (activeTab != tab) activeTab = tab
                                },
                                onClick = { activeTab = tab },
                                modifier = if (idx == 0) Modifier.focusRequester(firstTabRequester) else Modifier,
                            )
                        }
                    }

                    // Device / Camera Grid
                    if (shownEntities.isEmpty()) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                            BasicText(
                                text = if (HomeAssistant.loading) "正在拉取设备…" else "当前分类下暂无设备",
                                style = Type.Body.copy(color = Color(0x99EBEBF5), fontSize = 15.sp),
                            )
                        }
                    } else if (activeTab == SmartHomeTab.Cameras) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(2),
                            contentPadding = PaddingValues(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(18.dp),
                            verticalArrangement = Arrangement.spacedBy(18.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(shownEntities, key = { it.entityId }) { cam ->
                                val bmp = camBitmaps[cam.entityId]
                                val shape = RoundedCornerShape(18.dp)
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(210.dp)
                                        .clip(shape)
                                        .background(Color(0xFF101218))
                                        .border(1.dp, Color(0x30FFFFFF), shape),
                                ) {
                                    if (bmp != null && !bmp.isRecycled) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = cam.name,
                                            contentScale = ContentScale.Crop,
                                            filterQuality = FilterQuality.High,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        BasicText(
                                            text = "正在加载画面…",
                                            style = Type.Caption.copy(color = Color(0x99EBEBF5), fontSize = 13.sp),
                                            modifier = Modifier.align(Alignment.Center),
                                        )
                                    }
                                    BasicText(
                                        text = cam.name,
                                        style = Type.Caption.copy(color = Color(0xFFF5F7FA), fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                        modifier = Modifier
                                            .align(Alignment.BottomStart)
                                            .padding(12.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Color(0x99000000))
                                            .padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        val lastRow = shownEntities.lastIndex / 3
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            contentPadding = PaddingValues(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(shownEntities.size, key = { shownEntities[it].entityId }) { index ->
                                val entity = shownEntities[index]
                                val col = index % 3
                                val row = index / 3
                                DeviceGridCard(
                                    entity = entity,
                                    blockLeft = col == 0,
                                    blockRight = col == 2 || index == shownEntities.lastIndex,
                                    blockDown = row == lastRow,
                                    onClick = {
                                        when (entity.domain) {
                                            "climate" -> {
                                                Sounds.select()
                                                climateEditorId = entity.entityId
                                            }
                                            "light" -> {
                                                Sounds.select()
                                                lightEditorId = entity.entityId
                                            }
                                            else -> {
                                                Sounds.toggle(turningOn = !entity.isActive)
                                                HomeAssistant.toggleOrTrigger(entity)
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Apple TV frosted glass Climate (AC / Thermostat) temperature & mode controller overlay
            val editingClimate = climateEditorId?.let { id -> HomeAssistant.entities.firstOrNull { it.entityId == id } }
            if (editingClimate != null) {
                ClimateControlOverlay(entity = editingClimate)
            }

            // Apple TV frosted glass Light dimmer & power controller overlay
            val editingLight = lightEditorId?.let { id -> HomeAssistant.entities.firstOrNull { it.entityId == id } }
            if (editingLight != null) {
                LightControlOverlay(entity = editingLight)
            }
        }
    }
}

@Composable
private fun DialogPillButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    playDefaultSound: Boolean = true,
    onFocused: (() -> Unit)? = null,
    blockUp: Boolean = false,
    blockDown: Boolean = false,
    blockLeft: Boolean = false,
    blockRight: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val mountedAt = remember { System.currentTimeMillis() }
    val shape = RoundedCornerShape(99.dp)
    val bg by animateColorAsState(
        targetValue = when {
            focused -> Color(0xFFF5F7FA)
            selected -> Color(0x3DFFFFFF)
            else -> Color(0x1CFFFFFF)
        },
        animationSpec = tween(150),
        label = "ha-tab-bg",
    )
    val fg = if (focused) Color(0xFF101218) else Color(0xFFF5F7FA)

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(shape)
            .background(bg)
            .focusProperties {
                if (blockUp) up = FocusRequester.Cancel
                if (blockDown) down = FocusRequester.Cancel
                if (blockLeft) left = FocusRequester.Cancel
                if (blockRight) right = FocusRequester.Cancel
            }
            .onFocusChanged {
                val now = it.isFocused
                if (now && !focused) {
                    if (System.currentTimeMillis() - mountedAt > 120L) Sounds.focusMoved()
                    onFocused?.invoke()
                }
                focused = now
            }
            .focusable()
            .onPreviewKeyEvent { e ->
                val code = e.nativeKeyEvent.keyCode
                val blockedDir = (blockUp && code == NativeKeyEvent.KEYCODE_DPAD_UP) ||
                    (blockDown && code == NativeKeyEvent.KEYCODE_DPAD_DOWN) ||
                    (blockLeft && code == NativeKeyEvent.KEYCODE_DPAD_LEFT) ||
                    (blockRight && code == NativeKeyEvent.KEYCODE_DPAD_RIGHT)
                if (blockedDir) {
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                        Sounds.limit()
                    }
                    return@onPreviewKeyEvent true
                }
                if (e.isSelect()) {
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                        if (playDefaultSound) Sounds.select()
                        onClick()
                    }
                    true
                } else false
            }
            .padding(horizontal = 18.dp, vertical = 9.dp),
    ) {
        BasicText(
            text = label,
            style = Type.Caption.copy(color = fg, fontSize = 14.sp, fontWeight = FontWeight.Medium),
        )
    }
}

@Composable
private fun DeviceGridCard(
    entity: HaEntity,
    onClick: () -> Unit,
    blockLeft: Boolean = false,
    blockRight: Boolean = false,
    blockDown: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val mountedAt = remember { System.currentTimeMillis() }
    val reduced = com.acplus.tv.ui.theme.LocalReducedMotion.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .focusProperties {
                if (blockLeft) left = FocusRequester.Cancel
                if (blockRight) right = FocusRequester.Cancel
                if (blockDown) down = FocusRequester.Cancel
            }
            .onFocusChanged {
                val now = it.isFocused
                if (now && !focused && System.currentTimeMillis() - mountedAt > 120L) {
                    Sounds.focusMoved()
                }
                focused = now
            }
            .focusable()
            .onPreviewKeyEvent { e ->
                val code = e.nativeKeyEvent.keyCode
                val blockedDir = (blockLeft && code == NativeKeyEvent.KEYCODE_DPAD_LEFT) ||
                    (blockRight && code == NativeKeyEvent.KEYCODE_DPAD_RIGHT) ||
                    (blockDown && code == NativeKeyEvent.KEYCODE_DPAD_DOWN)
                if (blockedDir) {
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                        Sounds.limit()
                    }
                    return@onPreviewKeyEvent true
                }
                if (e.isSelect()) {
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                        onClick()
                    }
                    true
                } else false
            },
    ) {
        HomeKitTile(
            entity = entity,
            focused = focused,
            reduced = reduced,
            modifier = Modifier
                .fillMaxWidth()
                .height(104.dp),
        )
    }
}

@Composable
private fun ClimateControlOverlay(
    entity: HaEntity,
) {
    val minusRequester = remember { FocusRequester() }
    LaunchedEffect(entity.entityId) {
        delay(50)
        runCatching { minusRequester.requestFocus() }
    }
    val curTarget = entity.targetTemp.toDoubleOrNull()?.toInt()
        ?: entity.currentTemp.toDoubleOrNull()?.toInt()
        ?: 24
    val modes = entity.hvacModes.ifEmpty { listOf("off", "cool", "heat", "auto", "dry", "fan_only") }
    val modeAccent = entityAccentColor(entity)
    val panelTopColor = if (entity.isActive) {
        when (entity.state.lowercase()) {
            "heat" -> Color(0xF22D1C16)
            "cool" -> Color(0xF2142334)
            "dry" -> Color(0xF22B2416)
            "fan_only" -> Color(0xF215262E)
            "auto", "heat_cool" -> Color(0xF2162920)
            else -> Color(0xF01C202B)
        }
    } else Color(0xF01C202B)

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xB805070B)),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(22.dp),
                modifier = Modifier
                    .width(540.dp)
                    .focusProperties {
                        onExit = {
                            if (requestedFocusDirection == FocusDirection.Up ||
                                requestedFocusDirection == FocusDirection.Down ||
                                requestedFocusDirection == FocusDirection.Left ||
                                requestedFocusDirection == FocusDirection.Right
                            ) {
                                cancelFocusChange()
                            }
                        }
                    }
                    .focusGroup()
                    .clip(RoundedCornerShape(28.dp))
                .background(Brush.verticalGradient(listOf(panelTopColor, Color(0xF811131B))))
                .border(
                    1.dp,
                    if (entity.isActive) modeAccent.copy(alpha = 0.45f) else Color(0x38FFFFFF),
                    RoundedCornerShape(28.dp),
                )
                .padding(horizontal = 36.dp, vertical = 30.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicText(
                    text = entity.name,
                    style = Type.Title.copy(color = Color(0xFFF5F7FA), fontSize = 24.sp, fontWeight = FontWeight.SemiBold),
                )
                val roomText = if (entity.currentTemp.isNotBlank()) "当前室温 ${entity.currentTemp}°C · ${HaEntity.climateModeLabel(entity.state)}" else HaEntity.climateModeLabel(entity.state)
                BasicText(
                    text = roomText,
                    style = Type.Caption.copy(color = Color(0xB3EBEBF5), fontSize = 14.sp),
                )
            }

            // Temperature stepper:  −   24°C   +
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                DialogPillButton(
                    label = "  −  ",
                    selected = false,
                    blockUp = true,
                    blockLeft = true,
                    onClick = { HomeAssistant.setClimateTemperature(entity, curTarget - 1) },
                    modifier = Modifier.focusRequester(minusRequester),
                )
                BasicText(
                    text = "${curTarget}°C",
                    style = Type.Title.copy(
                        color = if (entity.isActive) modeAccent else Color(0xCCEBEBF5),
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                DialogPillButton(
                    label = "  +  ",
                    selected = false,
                    blockUp = true,
                    blockRight = true,
                    onClick = { HomeAssistant.setClimateTemperature(entity, curTarget + 1) },
                )
            }

            // Dynamic HVAC mode chips
            val shownModes = modes.take(6)
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                shownModes.forEachIndexed { idx, m ->
                    DialogPillButton(
                        label = HaEntity.climateModeLabel(m),
                        selected = entity.state.equals(m, ignoreCase = true),
                        playDefaultSound = false,
                        blockDown = true,
                        blockLeft = idx == 0,
                        blockRight = idx == shownModes.lastIndex,
                        onClick = {
                            Sounds.toggle(turningOn = !m.equals("off", ignoreCase = true))
                            HomeAssistant.setClimateMode(entity, m)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LightControlOverlay(
    entity: HaEntity,
) {
    val toggleRequester = remember { FocusRequester() }
    LaunchedEffect(entity.entityId) {
        delay(50)
        runCatching { toggleRequester.requestFocus() }
    }
    val curPct = if (entity.isActive) (entity.brightnessPct ?: 100) else 0
    val accent = Color(0xFFFF9F0A)

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xB805070B)),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(22.dp),
            modifier = Modifier
                .width(520.dp)
                .focusProperties {
                    onExit = {
                        if (requestedFocusDirection == FocusDirection.Up ||
                            requestedFocusDirection == FocusDirection.Down ||
                            requestedFocusDirection == FocusDirection.Left ||
                            requestedFocusDirection == FocusDirection.Right
                        ) {
                            cancelFocusChange()
                        }
                    }
                }
                .focusGroup()
                .clip(RoundedCornerShape(28.dp))
                .background(Brush.verticalGradient(listOf(Color(0xF01C202B), Color(0xF811131B))))
                .border(1.dp, Color(0x38FFFFFF), RoundedCornerShape(28.dp))
                .padding(horizontal = 36.dp, vertical = 30.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicText(
                    text = entity.name,
                    style = Type.Title.copy(color = Color(0xFFF5F7FA), fontSize = 24.sp, fontWeight = FontWeight.SemiBold),
                )
                BasicText(
                    text = entity.displayState,
                    style = Type.Caption.copy(color = Color(0xB3EBEBF5), fontSize = 14.sp),
                )
            }

            // Brightness bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(14.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(Color(0x26FFFFFF)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth((curPct / 100f).coerceIn(0f, 1f))
                        .height(14.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(accent),
                )
            }

            // Brightness stepper:  −10%   80%   +10%
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                DialogPillButton(
                    label = " −10% ",
                    selected = false,
                    blockUp = true,
                    blockLeft = true,
                    onClick = { HomeAssistant.setLightBrightness(entity, (curPct - 10).coerceAtLeast(1)) },
                )
                BasicText(
                    text = "${curPct}%",
                    style = Type.Title.copy(
                        color = if (entity.isActive) accent else Color(0xCCEBEBF5),
                        fontSize = 40.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                DialogPillButton(
                    label = " +10% ",
                    selected = false,
                    blockUp = true,
                    blockRight = true,
                    onClick = { HomeAssistant.setLightBrightness(entity, (curPct + 10).coerceAtMost(100)) },
                )
            }

            // Quick presets + Power switch
            val presets = listOf(25, 50, 80, 100)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DialogPillButton(
                    label = if (entity.isActive) "关灯" else "开灯",
                    selected = entity.isActive,
                    playDefaultSound = false,
                    blockDown = true,
                    blockLeft = true,
                    onClick = {
                        Sounds.toggle(turningOn = !entity.isActive)
                        HomeAssistant.toggleOrTrigger(entity)
                    },
                    modifier = Modifier.focusRequester(toggleRequester),
                )
                presets.forEachIndexed { idx, preset ->
                    DialogPillButton(
                        label = "$preset%",
                        selected = entity.isActive && curPct in (preset - 4)..(preset + 4),
                        blockDown = true,
                        blockRight = idx == presets.lastIndex,
                        onClick = { HomeAssistant.setLightBrightness(entity, preset) },
                    )
                }
            }
        }
    }
}
