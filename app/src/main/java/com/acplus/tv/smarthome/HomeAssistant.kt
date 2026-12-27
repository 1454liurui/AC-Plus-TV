package com.acplus.tv.smarthome

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class HaEntity(
    val entityId: String,
    val domain: String,
    val name: String,
    val state: String,
    val unit: String = "",
    val deviceClass: String = "",
    val currentTemp: String = "",
    val targetTemp: String = "",
    val brightnessPct: Int? = null,
    val hvacModes: List<String> = emptyList(),
    val minTemp: Int = 16,
    val maxTemp: Int = 32,
) {
    val isActive: Boolean
        get() = when (domain) {
            "light", "switch", "fan", "input_boolean" -> state.equals("on", ignoreCase = true)
            "cover" -> state.equals("open", ignoreCase = true) || state.equals("opening", ignoreCase = true)
            "climate" -> !state.equals("off", ignoreCase = true) && !state.equals("unavailable", ignoreCase = true)
            "vacuum" -> state.equals("cleaning", ignoreCase = true) || state.equals("returning", ignoreCase = true)
            "lock" -> state.equals("unlocked", ignoreCase = true)
            "media_player" -> state.equals("playing", ignoreCase = true) || state.equals("on", ignoreCase = true)
            else -> false
        }

    val isControllable: Boolean
        get() = domain in CONTROLLABLE_DOMAINS && !state.equals("unavailable", ignoreCase = true)

    val displayState: String
        get() = when (domain) {
            "scene", "script" -> "点击触发"
            "light" -> when {
                !isActive -> "已关闭"
                brightnessPct != null -> "已开启 · ${brightnessPct}%"
                else -> "已开启"
            }
            "switch", "fan", "input_boolean" -> if (isActive) "已开启" else "已关闭"
            "cover" -> when (state.lowercase()) {
                "open" -> "已打开"
                "opening" -> "正在打开"
                "closing" -> "正在关闭"
                else -> "已关闭"
            }
            "climate" -> when {
                !isActive -> if (currentTemp.isNotBlank()) "已关闭 · ${currentTemp}°C" else "已关闭"
                targetTemp.isNotBlank() && currentTemp.isNotBlank() -> "${climateModeLabel(state)} ${targetTemp}°C · 室内 ${currentTemp}°C"
                targetTemp.isNotBlank() -> "${climateModeLabel(state)} ${targetTemp}°C"
                else -> climateModeLabel(state)
            }
            "vacuum" -> when (state.lowercase()) {
                "cleaning" -> "正在清扫"
                "returning" -> "正在回充"
                "docked" -> "充电待机"
                "paused" -> "已暂停"
                "idle" -> "待机中"
                "error" -> "异常"
                else -> state
            }
            "lock" -> if (state.equals("locked", ignoreCase = true)) "已上锁" else "已解锁"
            "camera" -> if (state.equals("unavailable", ignoreCase = true)) "离线" else "实时画面"
            else -> if (unit.isNotBlank()) "$state $unit" else state
        }

    companion object {
        val CONTROLLABLE_DOMAINS = setOf(
            "scene", "script", "light", "switch", "fan", "cover", "climate", "vacuum", "input_boolean", "lock",
        )

        fun climateModeLabel(raw: String): String = when (raw.lowercase()) {
            "off" -> "关闭"
            "cool" -> "制冷"
            "heat" -> "制热"
            "auto", "heat_cool" -> "自动"
            "dry" -> "除湿"
            "fan_only" -> "送风"
            else -> raw
        }
    }
}

enum class WidgetSize(val key: String, val label: String, val spanCols: Int, val spanRows: Int) {
    Small("s", "小（正方形）", 1, 1),
    Medium("m", "中（标准）", 2, 1),
    Large("l", "大（左右并排带按钮）", 2, 2);

    companion object {
        fun of(key: String?): WidgetSize = when (key) {
            "s" -> Small
            "l", "xl" -> Large
            else -> Medium
        }
    }
}

object HomeAssistant {
    private const val TAG = "HomeAssistant"
    private const val PREFS = "smart_home_prefs"
    private const val DEFAULT_DASHBOARD_PATH = "/map/0"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefs: SharedPreferences
    @Volatile private var started = false

    var url by mutableStateOf(""); private set
    var token by mutableStateOf(""); private set
    var pinnedIds by mutableStateOf<List<String>>(emptyList()); private set
    var cameraId by mutableStateOf(""); private set
    var viewEntityIds by mutableStateOf<List<String>>(emptyList()); private set
    var quickEditorEntityId by mutableStateOf<String?>(null)
    var widgetSizes by mutableStateOf<Map<String, WidgetSize>>(emptyMap()); private set
    var hiddenEntityIds by mutableStateOf<Set<String>>(emptySet()); private set

    var loading by mutableStateOf(false); private set
    var connected by mutableStateOf(false); private set
    var lastError by mutableStateOf(""); private set
    var version by mutableIntStateOf(0); private set

    val entities = mutableStateListOf<HaEntity>()
    var ambientTemp by mutableStateOf(""); private set
    var ambientHumidity by mutableStateOf(""); private set
    var activeLightCount by mutableIntStateOf(0); private set

    val isConfigured: Boolean
        get() = url.isNotBlank() && token.isNotBlank()

    val scopedEntities: List<HaEntity>
        get() {
            val filter = viewEntityIds
            if (filter.isNotEmpty()) {
                val byId = entities.associateBy { it.entityId }
                val matched = filter.mapNotNull { byId[it] }
                if (matched.isNotEmpty()) return matched
            }
            return entities
        }

    val cameras: List<HaEntity>
        get() = entities
            .filter { it.domain == "camera" && !it.state.equals("unavailable", ignoreCase = true) }
            .sortedBy { c ->
                val low = "${c.name} ${c.entityId}".lowercase()
                if (low.contains("地图") || low.contains("map")) 1 else 0
            }

    val activeCamera: HaEntity?
        get() {
            val cams = cameras
            if (cams.isEmpty()) return null
            if (cameraId.isNotBlank()) {
                cams.firstOrNull { it.entityId == cameraId }?.let { return it }
            }
            return cams.firstOrNull()
        }

    val controllableEntities: List<HaEntity>
        get() = scopedEntities.filter { it.isControllable && it.entityId !in hiddenEntityIds }

    val allScopedControllableEntities: List<HaEntity>
        get() = scopedEntities.filter { it.isControllable }

    val heroEntities: List<HaEntity>
        get() {
            val all = controllableEntities
            if (all.isEmpty()) return emptyList()
            val byId = all.associateBy { it.entityId }
            val pinned = pinnedIds.mapNotNull { byId[it] }
            if (pinned.isNotEmpty()) return pinned.take(8)
            if (viewEntityIds.isNotEmpty()) return all.take(8)
            val priority = listOf("scene", "light", "climate", "vacuum", "cover", "switch", "fan", "script")
            return all
                .sortedWith(compareBy<HaEntity>({ priority.indexOf(it.domain).let { i -> if (i < 0) 99 else i } }, { !it.isActive }, { it.name }))
                .take(8)
        }

    fun sizeOf(entityId: String): WidgetSize = widgetSizes[entityId] ?: WidgetSize.Medium

    fun setWidgetSize(entityId: String, size: WidgetSize) {
        if (!started) return
        val next = widgetSizes.toMutableMap()
        if (size == WidgetSize.Medium) next.remove(entityId) else next[entityId] = size
        widgetSizes = next
        val serialized = next.entries.joinToString(";") { "${it.key}=${it.value.key}" }
        prefs.edit().putString("ha_widget_sizes", serialized).apply()
        version++
    }

    fun hideEntity(entityId: String) {
        if (!started) return
        val next = hiddenEntityIds + entityId
        hiddenEntityIds = next
        prefs.edit().putString("ha_hidden_ids", next.joinToString(",")).apply()
        version++
    }

    fun restoreHiddenEntities() {
        if (!started) return
        hiddenEntityIds = emptySet()
        prefs.edit().remove("ha_hidden_ids").apply()
        version++
    }

    @Synchronized
    fun init(context: Context) {
        if (started) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        url = normalizeUrl(prefs.getString("ha_url", "").orEmpty())
        token = prefs.getString("ha_token", "").orEmpty().trim()
        cameraId = prefs.getString("ha_camera", "").orEmpty().trim()
        pinnedIds = prefs.getString("ha_pinned", "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
        hiddenEntityIds = prefs.getString("ha_hidden_ids", "").orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        widgetSizes = prefs.getString("ha_widget_sizes", "").orEmpty()
            .split(';').mapNotNull { entry ->
                val parts = entry.split('=')
                if (parts.size == 2 && parts[0].isNotBlank()) parts[0].trim() to WidgetSize.of(parts[1].trim()) else null
            }.toMap()
        started = true
        if (isConfigured) refreshAsync()
    }

    fun update(
        url: String? = null,
        token: String? = null,
        pinnedIds: List<String>? = null,
        cameraId: String? = null,
    ) {
        if (!started) return
        if (url != null) this.url = normalizeUrl(url)
        if (token != null) this.token = token.trim()
        if (pinnedIds != null) this.pinnedIds = pinnedIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
        if (cameraId != null) this.cameraId = cameraId.trim()
        prefs.edit()
            .putString("ha_url", this.url)
            .putString("ha_token", this.token)
            .putString("ha_pinned", this.pinnedIds.joinToString(","))
            .putString("ha_camera", this.cameraId)
            .apply()
        version++
        if (isConfigured) {
            refreshAsync()
        } else {
            entities.clear()
            connected = false
            lastError = ""
            ambientTemp = ""
            ambientHumidity = ""
            activeLightCount = 0
        }
    }

    fun setLightBrightness(entity: HaEntity, pct: Int) {
        if (!isConfigured) return
        val clamped = pct.coerceIn(0, 100)
        val idx = entities.indexOfFirst { it.entityId == entity.entityId }
        if (idx >= 0) {
            entities[idx] = if (clamped <= 0) {
                entities[idx].copy(state = "off", brightnessPct = null)
            } else {
                entities[idx].copy(state = "on", brightnessPct = clamped)
            }
            activeLightCount = scopedEntities.count { it.domain == "light" && it.isActive }
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                if (clamped <= 0) {
                    callServiceSync("light", "turn_off", entity.entityId)
                } else {
                    callServiceSync("light", "turn_on", entity.entityId, mapOf("brightness_pct" to clamped))
                }
            }
            kotlinx.coroutines.delay(550)
            refreshAsync()
        }
    }

    fun setClimateTemperature(entity: HaEntity, targetTemp: Int) {
        if (!isConfigured) return
        val clamped = targetTemp.coerceIn(entity.minTemp, entity.maxTemp)
        val idx = entities.indexOfFirst { it.entityId == entity.entityId }
        if (idx >= 0) {
            entities[idx] = entities[idx].copy(targetTemp = clamped.toString())
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                callServiceSync("climate", "set_temperature", entity.entityId, mapOf("temperature" to clamped))
            }
            kotlinx.coroutines.delay(550)
            refreshAsync()
        }
    }

    fun setClimateMode(entity: HaEntity, mode: String) {
        if (!isConfigured) return
        val idx = entities.indexOfFirst { it.entityId == entity.entityId }
        if (idx >= 0) {
            entities[idx] = entities[idx].copy(state = mode)
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                callServiceSync("climate", "set_hvac_mode", entity.entityId, mapOf("hvac_mode" to mode))
            }
            kotlinx.coroutines.delay(550)
            refreshAsync()
        }
    }

    private fun normalizeUrl(raw: String): String {
        val t = raw.trim().trimEnd('/')
        if (t.isEmpty()) return ""
        return if (t.startsWith("http://") || t.startsWith("https://")) t else "http://$t"
    }

    fun refreshAsync() {
        if (!isConfigured || loading) return
        scope.launch {
            loading = true
            try {
                val curUrl = url
                val curToken = token
                val (viewMeta, res) = withContext(Dispatchers.IO) {
                    val meta = fetchDashboardEntitiesSync(curUrl, curToken, DEFAULT_DASHBOARD_PATH)
                    meta to fetchStatesSync(curUrl, curToken)
                }
                if (viewMeta != null) {
                    viewEntityIds = viewMeta.second
                }
                res.onSuccess { list ->
                    applyStates(list)
                    connected = true
                    lastError = ""
                    version++
                }.onFailure { e ->
                    connected = false
                    lastError = e.message ?: "无法连接到 Home Assistant"
                }
            } finally {
                loading = false
            }
        }
    }

    private fun applyStates(list: List<HaEntity>) {
        entities.clear()
        entities.addAll(list)
        val scopeList = scopedEntities
        activeLightCount = scopeList.count { it.domain == "light" && it.isActive }
        val tempSensor = scopeList.firstOrNull {
            it.domain == "sensor" &&
                (it.deviceClass == "temperature" || it.unit.contains("°C") || it.unit.contains("℃")) &&
                it.state.toDoubleOrNull() != null
        } ?: scopeList.firstOrNull { it.domain == "climate" && it.currentTemp.isNotBlank() }
            ?: list.firstOrNull {
                it.domain == "sensor" &&
                    (it.deviceClass == "temperature" || it.unit.contains("°C") || it.unit.contains("℃")) &&
                    it.state.toDoubleOrNull() != null
            }
            ?: list.firstOrNull { it.domain == "climate" && it.currentTemp.isNotBlank() }
        ambientTemp = when {
            tempSensor == null -> ""
            tempSensor.domain == "climate" -> "${tempSensor.currentTemp}°C"
            else -> "${tempSensor.state.toDoubleOrNull()?.let { String.format("%.1f", it).removeSuffix(".0") } ?: tempSensor.state}°C"
        }
        val humSensor = scopeList.firstOrNull {
            it.domain == "sensor" &&
                (it.deviceClass == "humidity" || (it.unit == "%" && it.name.contains("湿"))) &&
                (it.state.toDoubleOrNull()?.let { v -> v > 0.0 && v <= 100.0 } == true)
        } ?: list.firstOrNull {
            it.domain == "sensor" &&
                (it.deviceClass == "humidity" || (it.unit == "%" && it.name.contains("湿"))) &&
                (it.state.toDoubleOrNull()?.let { v -> v > 0.0 && v <= 100.0 } == true)
        }
        ambientHumidity = humSensor?.state?.toDoubleOrNull()?.let { "${it.toInt()}%" }.orEmpty()
    }

    private val entityIdRegex = Regex("^[a-z_]{2,24}\\.[a-z0-9_]{1,80}$")

    /**
     * Fetches the exact curated entity list from a Home Assistant Lovelace dashboard view
     * (e.g. `/map/0`) via the official HA WebSocket `lovelace/config` API.
     */
    private fun fetchDashboardEntitiesSync(
        baseUrl: String,
        bearer: String,
        rawPath: String,
    ): Pair<String, List<String>>? {
        val clean = rawPath.substringBefore('?').trim('/')
        val segs = clean.split('/').filter { it.isNotBlank() }
        val urlPath: String? = when {
            segs.isEmpty() -> null
            segs[0].equals("lovelace", ignoreCase = true) -> null
            segs[0].toIntOrNull() != null -> null
            else -> segs[0]
        }
        val viewSeg = when {
            segs.size >= 2 -> segs[1]
            segs.size == 1 && segs[0].toIntOrNull() != null -> segs[0]
            else -> "0"
        }
        val wsUrl = when {
            baseUrl.startsWith("https://") -> "wss://" + baseUrl.removePrefix("https://") + "/api/websocket"
            baseUrl.startsWith("http://") -> "ws://" + baseUrl.removePrefix("http://") + "/api/websocket"
            else -> "ws://$baseUrl/api/websocket"
        }

        val latch = java.util.concurrent.CountDownLatch(1)
        var result: Pair<String, List<String>>? = null
        var wsRef: HaWebSocket? = null
        val ws = HaWebSocket(
            url = wsUrl,
            onOpen = {},
            onText = { txt ->
                runCatching {
                    val obj = JSONObject(txt)
                    when (obj.optString("type")) {
                        "auth_required" -> {
                            wsRef?.sendText(
                                JSONObject()
                                    .put("type", "auth")
                                    .put("access_token", bearer)
                                    .toString(),
                            )
                        }
                        "auth_ok" -> {
                            val req = JSONObject()
                                .put("id", 1)
                                .put("type", "lovelace/config")
                            if (urlPath != null) req.put("url_path", urlPath)
                            wsRef?.sendText(req.toString())
                        }
                        "auth_invalid" -> {
                            latch.countDown()
                        }
                        "result" -> {
                            if (obj.optInt("id") == 1 && obj.optBoolean("success", false)) {
                                val cfg = obj.optJSONObject("result")
                                val views = cfg?.optJSONArray("views")
                                if (views != null && views.length() > 0) {
                                    val idx = viewSeg.toIntOrNull()
                                    val viewObj = if (idx != null && idx in 0 until views.length()) {
                                        views.optJSONObject(idx)
                                    } else {
                                        (0 until views.length()).mapNotNull { views.optJSONObject(it) }
                                            .firstOrNull { it.optString("path").equals(viewSeg, ignoreCase = true) }
                                            ?: views.optJSONObject(0)
                                    }
                                    if (viewObj != null) {
                                        val title = viewObj.optString("title", "").trim()
                                        val found = LinkedHashSet<String>()
                                        collectEntityIds(viewObj, found)
                                        result = title to found.toList()
                                        Log.i(TAG, "lovelace/config '$rawPath' -> ${found.size} entities: ${found.take(10)}")
                                    }
                                }
                            }
                            latch.countDown()
                        }
                    }
                }.onFailure {
                    Log.w(TAG, "lovelace ws parse error: ${it.message}")
                    latch.countDown()
                }
            },
            onClosed = { latch.countDown() },
        )
        wsRef = ws
        ws.connectAsync()
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        ws.close()
        return result
    }

    private fun collectEntityIds(node: Any?, out: LinkedHashSet<String>) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (v is String && (k == "entity" || k == "entity_id" || k == "camera_image")) {
                        val s = v.trim()
                        if (entityIdRegex.matches(s)) out.add(s)
                    } else {
                        collectEntityIds(v, out)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val item = node.opt(i)
                    if (item is String) {
                        val s = item.trim()
                        if (entityIdRegex.matches(s)) out.add(s)
                    } else {
                        collectEntityIds(item, out)
                    }
                }
            }
        }
    }

    fun toggleOrTrigger(entity: HaEntity) {
        if (!isConfigured) return
        val (service, nextState) = when (entity.domain) {
            "scene", "script" -> "turn_on" to entity.state
            "light", "switch", "fan", "input_boolean" -> "toggle" to (if (entity.isActive) "off" else "on")
            "cover" -> (if (entity.isActive) "close_cover" else "open_cover") to (if (entity.isActive) "closed" else "open")
            "climate" -> (if (entity.isActive) "turn_off" else "turn_on") to (if (entity.isActive) "off" else "auto")
            "vacuum" -> (if (entity.isActive) "return_to_base" else "start") to (if (entity.isActive) "returning" else "cleaning")
            "lock" -> (if (entity.isActive) "lock" else "unlock") to (if (entity.isActive) "locked" else "unlocked")
            else -> return
        }
        // Optimistic update for snappy TV feel
        val idx = entities.indexOfFirst { it.entityId == entity.entityId }
        if (idx >= 0 && nextState != entity.state) {
            entities[idx] = entity.copy(state = nextState)
            activeLightCount = entities.count { it.domain == "light" && it.isActive }
        }
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                callServiceSync(entity.domain, service, entity.entityId).isSuccess
            }
            if (ok) {
                // Re-sync real states shortly after action
                kotlinx.coroutines.delay(550)
                refreshAsync()
            } else {
                refreshAsync()
            }
        }
    }

    fun callServiceSync(
        domain: String,
        service: String,
        entityId: String,
        extra: Map<String, Any>? = null,
    ): Result<String> {
        if (!isConfigured) return Result.failure(IllegalStateException("尚未配置 Home Assistant"))
        return runCatching {
            val endpoint = "$url/api/services/$domain/$service"
            val payload = JSONObject().put("entity_id", entityId)
            extra?.forEach { (k, v) -> payload.put(k, v) }
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4_000
                readTimeout = 6_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            try {
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) error("HTTP $code")
                body
            } finally {
                conn.disconnect()
            }
        }
    }

    fun testConnectionSync(rawUrl: String, rawToken: String): Pair<Boolean, String> {
        val u = normalizeUrl(rawUrl)
        val t = rawToken.trim()
        if (u.isEmpty() || t.isEmpty()) return false to "请填写 Home Assistant 地址与长期访问令牌"
        return fetchStatesSync(u, t).fold(
            onSuccess = { list ->
                val ctrl = list.count { it.isControllable }
                val cams = list.count { it.domain == "camera" }
                true to "连接成功！发现 $ctrl 个可控设备/场景" + if (cams > 0) "、$cams 个摄像头" else ""
            },
            onFailure = { e -> false to "连接失败：${e.message ?: "请检查局域网地址与令牌"}" },
        )
    }

    fun fetchStatesSync(baseUrl: String = url, bearer: String = token): Result<List<HaEntity>> {
        if (baseUrl.isBlank() || bearer.isBlank()) return Result.failure(IllegalStateException("未配置"))
        return runCatching {
            val conn = (URL("$baseUrl/api/states").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 7_000
                setRequestProperty("Authorization", "Bearer $bearer")
                setRequestProperty("Accept", "application/json")
            }
            val code: Int
            val body: String
            try {
                code = conn.responseCode
                body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            } finally {
                conn.disconnect()
            }
            if (code == 401) error("令牌无效（HTTP 401）")
            if (code !in 200..299) error("HTTP $code")

            val arr = JSONArray(body)
            val keepDomains = HaEntity.CONTROLLABLE_DOMAINS + setOf("camera", "sensor")
            val out = ArrayList<HaEntity>(arr.length().coerceAtMost(200))
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val eid = obj.optString("entity_id").trim()
                val domain = eid.substringBefore('.', "")
                if (domain !in keepDomains) continue
                val state = obj.optString("state", "").trim()
                val attrs = obj.optJSONObject("attributes")
                val friendly = attrs?.optString("friendly_name", "").orEmpty().trim()
                    .ifBlank { eid.substringAfter('.') }
                val unit = attrs?.optString("unit_of_measurement", "").orEmpty().trim()
                val devClass = attrs?.optString("device_class", "").orEmpty().trim()
                val curTemp = attrs?.opt("current_temperature")?.toString()?.takeIf { it != "null" }.orEmpty()
                val tgtTemp = attrs?.opt("temperature")?.toString()?.takeIf { it != "null" }.orEmpty()
                val br = if (attrs != null && attrs.has("brightness") && !attrs.isNull("brightness")) {
                    ((attrs.optInt("brightness", 0) * 100) / 255).coerceIn(1, 100)
                } else null
                val modesArr = attrs?.optJSONArray("hvac_modes")
                val hvacModes = if (modesArr != null) {
                    List(modesArr.length()) { modesArr.optString(it) }.filter { it.isNotBlank() }
                } else emptyList()
                val minT = attrs?.optDouble("min_temp", 16.0)?.takeIf { !it.isNaN() }?.toInt()?.coerceIn(5, 30) ?: 16
                val maxT = attrs?.optDouble("max_temp", 32.0)?.takeIf { !it.isNaN() }?.toInt()?.coerceIn(20, 40) ?: 32
                out.add(
                    HaEntity(
                        entityId = eid,
                        domain = domain,
                        name = friendly,
                        state = state,
                        unit = unit,
                        deviceClass = devClass,
                        currentTemp = curTemp,
                        targetTemp = tgtTemp,
                        brightnessPct = br,
                        hvacModes = hvacModes,
                        minTemp = minT,
                        maxTemp = maxT,
                    ),
                )
            }
            out
        }.onFailure { Log.w(TAG, "fetchStates failed: ${it.message}") }
    }

    /**
     * Streams live MJPEG frames from Home Assistant's official `/api/camera_proxy_stream/<entity>`
     * endpoint for low-latency real-time video. Automatically falls back to snapshot polling if
     * the stream closes or is unsupported. Closes the TCP connection immediately when cancelled.
     */
    suspend fun streamCameraFrames(
        camEntityId: String,
        onFrame: (Bitmap) -> Unit,
    ) {
        if (!isConfigured || camEntityId.isBlank()) return
        withContext(Dispatchers.IO) {
            while (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true) {
                var streamedAny = false
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL("$url/api/camera_proxy_stream/$camEntityId").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 4_000
                        readTimeout = 8_000
                        setRequestProperty("Authorization", "Bearer $token")
                    }
                    if (conn.responseCode in 200..299) {
                        val input = java.io.BufferedInputStream(conn.inputStream, 32 * 1024)
                        val frameBuf = java.io.ByteArrayOutputStream(64 * 1024)
                        var prev = -1
                        var inJpeg = false
                        while (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true) {
                            val b = input.read()
                            if (b < 0) break
                            if (!inJpeg) {
                                if (prev == 0xFF && b == 0xD8) {
                                    inJpeg = true
                                    frameBuf.reset()
                                    frameBuf.write(0xFF)
                                    frameBuf.write(0xD8)
                                }
                            } else {
                                frameBuf.write(b)
                                if (prev == 0xFF && b == 0xD9) {
                                    inJpeg = false
                                    val bytes = frameBuf.toByteArray()
                                    decodeCameraBytes(bytes)?.let { bmp ->
                                        streamedAny = true
                                        withContext(Dispatchers.Main) { onFrame(bmp) }
                                    }
                                } else if (frameBuf.size() > 4 * 1024 * 1024) {
                                    inJpeg = false
                                    frameBuf.reset()
                                }
                            }
                            prev = b
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { conn?.disconnect() }
                }
                if (!streamedAny) {
                    // Fallback to fast snapshot refresh if MJPEG stream isn't supported by this camera
                    fetchCameraSnapshotSync(camEntityId)?.let { bmp ->
                        withContext(Dispatchers.Main) { onFrame(bmp) }
                    }
                    kotlinx.coroutines.delay(1_500L)
                } else {
                    kotlinx.coroutines.delay(400L)
                }
            }
        }
    }

    private fun decodeCameraBytes(bytes: ByteArray): Bitmap? {
        if (bytes.size < 256) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 960) sample *= 2
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            },
        )
    }

    fun fetchCameraSnapshotSync(camEntityId: String): Bitmap? {
        if (!isConfigured || camEntityId.isBlank()) return null
        return runCatching {
            val conn = (URL("$url/api/camera_proxy/$camEntityId").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 6_000
                setRequestProperty("Authorization", "Bearer $token")
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val bytes = conn.inputStream.use { it.readBytes() }
                decodeCameraBytes(bytes)
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /**
     * Generates the Apple HIG 2026 Liquid Glass Home tile banner (app-icons.md › Layer design):
     * - Full-bleed dark slate-to-obsidian radial backdrop so the foreground luminous layers pop
     * - Three crisp concentric overlapping translucent amber-gold house layers with defined edges
     *   and graduated opacity for authentic Apple Home optical depth.
     */
    fun buildSmartHomeTileBanner(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val wf = w.toFloat()
        val hf = h.toFloat()

        // 1. Background layer: deep obsidian-slate gradient (Apple Dark icon appearance)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, wf, hf,
                intArrayOf(0xFF242329.toInt(), 0xFF15161B.toInt(), 0xFF0C0D11.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, wf, hf, bg)

        // Subtle warm ambient aura behind the centered emblem
        val cx = wf * 0.5f
        val cy = hf * 0.52f
        val aura = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx, cy, hf * 0.58f,
                intArrayOf(0x52FF9F0A, 0x1EFF9F0A, 0x00000000),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawCircle(cx, cy, hf * 0.58f, aura)

        // Helper for crisp Apple Home house silhouette (rounded roof ridge + clean walls)
        fun housePath(scale: Float, yOff: Float): Path {
            val s = hf * 0.34f * scale
            val topY = cy - s * 0.88f + yOff
            val eaveY = cy - s * 0.08f + yOff
            val botY = cy + s * 0.86f + yOff
            val halfW = s * 0.84f
            val roofW = s * 1.02f
            return Path().apply {
                moveTo(cx, topY)
                lineTo(cx + roofW, eaveY)
                lineTo(cx + halfW, eaveY)
                lineTo(cx + halfW, botY)
                lineTo(cx - halfW, botY)
                lineTo(cx - halfW, eaveY)
                lineTo(cx - roofW, eaveY)
                close()
            }
        }

        // 2. Layer 1 (outer): rich warm amber-orange base with crisp edges
        val p1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cx, cy - hf * 0.34f, cx, cy + hf * 0.34f,
                intArrayOf(0xFFFFB340.toInt(), 0xFFFF8A00.toInt(), 0xFFD96500.toInt()),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawPath(housePath(1.00f, 0f), p1)

        // 3. Layer 2 (middle translucent Liquid Glass house): luminous gold
        val p2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cx, cy - hf * 0.24f, cx, cy + hf * 0.32f,
                intArrayOf(0xB8FFE066.toInt(), 0xA8FFB800.toInt()),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawPath(housePath(0.74f, hf * 0.075f), p2)

        // 4. Layer 3 (inner bright core): crisp warm ivory-amber heart
        val p3 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cx, cy - hf * 0.14f, cx, cy + hf * 0.30f,
                intArrayOf(0xD9FFF5CC.toInt(), 0xB8FFD60A.toInt()),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawPath(housePath(0.48f, hf * 0.15f), p3)

        // 5. Crisp 1.5px top specular edge highlight (Apple Liquid Glass discipline)
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (hf * 0.012f).coerceAtLeast(1.5f)
            shader = LinearGradient(
                cx, cy - hf * 0.34f, cx, cy + hf * 0.34f,
                intArrayOf(0x70FFFFFF, 0x18FFFFFF),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawPath(housePath(1.00f, 0f), rim)

        return bmp
    }
}
