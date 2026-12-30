package com.acplus.tv.voice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.acplus.tv.LocalAdbGrants
import com.acplus.tv.system.SystemProbe
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Global AccessibilityService for AC+ Voice Assistant:
 * 1) Intercepts the TV remote Voice / Search key inside ANY foreground app (YouTube, Bilibili, etc.)
 * 2) Reads the live UI hierarchy in ~5ms so commands like "打开第二个视频", "点击xxx", "向下翻"
 *    work inside third-party TV apps without slow uiautomator dumps.
 */
class VoiceAccessibilityService : AccessibilityService() {

    data class ScreenItem(
        val index: Int,
        val label: String,
        val bounds: Rect,
        val focused: Boolean,
        val node: AccessibilityNodeInfo,
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "VoiceAccessibilityService connected")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var volRepeatDir = 0
    private var volRepeatUntil = 0L
    private var volRepeatFirstTick = false
    private var volAfterInitial: Int? = null

    private fun currentMusicVolume(): Int? = runCatching {
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
            ?.getStreamVolume(AudioManager.STREAM_MUSIC)
    }.getOrNull()

    private val volSnapshotRunnable = Runnable {
        if (volRepeatDir != 0) {
            volAfterInitial = currentMusicVolume()
        }
    }

    private val volRepeatRunnable: Runnable = object : Runnable {
        override fun run() {
            val dir = volRepeatDir
            if (dir == 0 || SystemClock.uptimeMillis() > volRepeatUntil) {
                cancelVolumeRepeat()
                return
            }
            if (volRepeatFirstTick) {
                volRepeatFirstTick = false
                val now = currentMusicVolume()
                if (volAfterInitial != null && now != null && now != volAfterInitial) {
                    // System or HomeGuardService is already repeating volume natively.
                    cancelVolumeRepeat()
                    return
                }
            }
            SystemProbe.adjustVolume(this@VoiceAccessibilityService, dir, fromKey = true, showUi = true)
            val delay = ViewConfiguration.getKeyRepeatDelay().toLong().coerceAtLeast(50L)
            mainHandler.postDelayed(this, delay)
        }
    }

    private fun cancelVolumeRepeat() {
        volRepeatDir = 0
        volRepeatFirstTick = false
        volAfterInitial = null
        mainHandler.removeCallbacks(volSnapshotRunnable)
        mainHandler.removeCallbacks(volRepeatRunnable)
    }

    override fun onDestroy() {
        cancelVolumeRepeat()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            com.acplus.tv.apps.AppSnapshotStore.onWindowChanged(this, event.packageName?.toString())
        }
    }

    override fun onInterrupt() {
        cancelVolumeRepeat()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                cancelVolumeRepeat()
                volRepeatDir = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1
                volRepeatFirstTick = true
                volRepeatUntil = SystemClock.uptimeMillis() + VOLUME_REPEAT_MAX_MS
                val repeatTimeout = ViewConfiguration.getKeyRepeatTimeout().toLong().coerceAtLeast(350L)
                mainHandler.postDelayed(volSnapshotRunnable, 150L)
                mainHandler.postDelayed(volRepeatRunnable, repeatTimeout)
            } else if (event.action == KeyEvent.ACTION_UP) {
                cancelVolumeRepeat()
            }
            return false
        }
        if (volRepeatDir != 0) cancelVolumeRepeat()
        if (event.keyCode == KeyEvent.KEYCODE_HOME && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            com.acplus.tv.apps.AppSnapshotStore.onHomePressedFromApp(this)
        }
        if (VoiceAssistant.showCapsule && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                VoiceAssistant.stopSession()
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_SEARCH ||
            event.keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
            event.keyCode == KeyEvent.KEYCODE_ASSIST
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                VoiceAssistant.toggleSession()
            }
            return true
        }
        return super.onKeyEvent(event)
    }

    companion object {
        private const val TAG = "VoiceA11y"
        private const val VOLUME_REPEAT_MAX_MS = 8_000L

        @Volatile
        var instance: VoiceAccessibilityService? = null
            private set

        val isConnected: Boolean get() = instance != null

        fun activePackage(): String =
            instance?.rootInActiveWindow?.packageName?.toString().orEmpty()

        /**
         * Collects visible clickable/focusable content cards & buttons on the current screen,
         * sorted top-to-bottom, left-to-right (row-major reading order).
         */
        fun collectScreenItems(preferContentCards: Boolean = false): List<ScreenItem> {
            val svc = instance ?: return emptyList()
            val root = svc.rootInActiveWindow ?: return emptyList()
            val raw = ArrayList<Pair<Rect, AccessibilityNodeInfo>>()
            val seenBounds = HashSet<String>()

            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 24) return
                if (!node.isVisibleToUser) return
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val w = rect.width()
                val h = rect.height()
                if (w >= 40 && h >= 40 && rect.left >= 0 && rect.top >= 0) {
                    val interactive = node.isClickable || node.isFocusable
                    val text = extractLabel(node)
                    val isCard = preferContentCards && w >= 180 && h >= 100
                    if (interactive && (text.isNotEmpty() || isCard)) {
                        // Avoid tiny sidebar nav icons when user asks for "第N个视频"
                        val keep = !preferContentCards || (w >= 160 && h >= 90)
                        if (keep) {
                            val key = "${rect.left / 16},${rect.top / 16},${rect.right / 16},${rect.bottom / 16}"
                            if (seenBounds.add(key)) {
                                raw.add(rect to node)
                                // Don't descend into a card once captured as a single clickable tile
                                if (preferContentCards && isCard) return
                            }
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    walk(node.getChild(i), depth + 1)
                }
            }
            walk(root, 0)

            // Sort in natural TV grid reading order: row bands (~120px) top-to-bottom, then left-to-right
            raw.sortWith(compareBy<Pair<Rect, AccessibilityNodeInfo>> { it.first.top / 120 }.thenBy { it.first.left })

            return raw.take(30).mapIndexed { idx, (rect, node) ->
                ScreenItem(
                    index = idx + 1,
                    label = extractLabel(node).ifBlank { "项目 ${idx + 1}" },
                    bounds = rect,
                    focused = node.isFocused || node.isAccessibilityFocused,
                    node = node,
                )
            }
        }

        private fun extractLabel(node: AccessibilityNodeInfo): String {
            val parts = ArrayList<String>(3)
            fun gather(n: AccessibilityNodeInfo?, d: Int) {
                if (n == null || d > 4 || parts.size >= 3) return
                val t = n.text?.toString()?.trim().orEmpty()
                val cd = n.contentDescription?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() && t !in parts) parts.add(t)
                if (cd.isNotEmpty() && cd !in parts) parts.add(cd)
                if (parts.isEmpty()) {
                    for (i in 0 until n.childCount) gather(n.getChild(i), d + 1)
                }
            }
            gather(node, 0)
            return parts.joinToString(" · ").take(80)
        }

        /** Click the Nth (1-based) visible video/content card or item on screen. */
        fun clickNthItem(n: Int, preferCards: Boolean = true): String {
            val svc = instance ?: return "无障碍服务未开启，无法识别当前应用画面"
            var items = collectScreenItems(preferContentCards = preferCards)
            if (items.size < n && preferCards) {
                items = collectScreenItems(preferContentCards = false)
            }
            if (items.isEmpty()) {
                // Cobalt / WebGL canvas TV apps (e.g. YouTube TV, Netflix) do not expose Android view nodes:
                // navigate via D-pad right (n - 1) times and press OK.
                val cmds = ArrayList<String>(n * 2)
                repeat((n - 1).coerceAtLeast(0)) {
                    cmds.add("input keyevent 22") // DPAD_RIGHT
                    cmds.add("sleep 0.12")
                }
                cmds.add("input keyevent 23") // DPAD_CENTER (OK)
                val ok = runCatching {
                    LocalAdbGrants.runShellSync(svc.applicationContext, cmds.joinToString(" && "))
                    true
                }.getOrDefault(false)
                return if (ok) "已为你打开第 $n 个" else "当前页面未检测到可点击内容"
            }
            val target = items.getOrNull(n - 1) ?: return "当前画面只看到 ${items.size} 个项目，没有第 $n 个"
            val ok = performClickOrTap(svc, target)
            return if (ok) "已打开第 $n 个：${target.label.take(24)}" else "点击第 $n 个失败"
        }

        /** Click the first visible screen item whose text/description matches [query] (including Chinese homophones via Pinyin). */
        fun clickByText(query: String): String {
            val svc = instance ?: return "无障碍服务未开启，无法识别当前应用画面"
            val q = query.trim().lowercase()
            if (q.isEmpty()) return "请告诉我要点什么"
            val allItems = collectScreenItems(preferContentCards = false)
            // Prefer non-editable nodes (e.g. movie cards / buttons) over the search EditText itself,
            // which sits at the top of the screen and contains the exact same search query text!
            val nonEdit = allItems.filterNot { isEditableNode(it.node) }
            val qPy = toPinyinKey(q)
            fun findMatch(list: List<ScreenItem>): ScreenItem? =
                list.firstOrNull { it.label.lowercase() == q }
                    ?: list.firstOrNull { it.label.lowercase().contains(q) }
                    ?: (if (qPy.length >= 2) {
                        list.firstOrNull { toPinyinKey(it.label) == qPy }
                            ?: list.firstOrNull { toPinyinKey(it.label).contains(qPy) }
                    } else null)
            val match = findMatch(nonEdit) ?: findMatch(allItems)
                ?: return "当前画面没找到「$query」"
            val ok = performClickOrTap(svc, match)
            return if (ok) "已点击「${match.label.take(24)}」" else "点击「$query」失败"
        }

        private val pinyinTrans by lazy {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { android.icu.text.Transliterator.getInstance("Han-Latin; NFD; [\\p{Mn}] Remove") }.getOrNull()
            } else null
        }

        /** Converts Chinese text to tone-stripped lowercase Pinyin key (e.g. "谷雨"/"骨雨" -> "guyu") with zero extra dependencies. */
        private fun toPinyinKey(text: String): String {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
            val tr = pinyinTrans ?: return ""
            return runCatching {
                tr.transliterate(text).lowercase().replace(Regex("[^a-z0-9]"), "")
            }.getOrDefault("")
        }

        /** Type text into the currently focused EditText (e.g. YouTube/Bilibili search box). */
        private fun isEditableNode(node: AccessibilityNodeInfo?): Boolean {
            if (node == null || !node.isVisibleToUser) return false
            val supportsSetText = node.actionList?.any {
                it.id == AccessibilityNodeInfo.ACTION_SET_TEXT
            } == true
            val isEditClass = node.className?.toString()?.contains("EditText", ignoreCase = true) == true
            return node.isEditable || supportsSetText || isEditClass
        }

        fun inputText(text: String): String {
            val svc = instance ?: return "无障碍服务未开启"
            val root = svc.rootInActiveWindow ?: return "无法读取当前页面"
            // On Android TV, FOCUS_INPUT is often a regular D-pad focused button (NOT an EditText!).
            // Only accept FOCUS_INPUT if it is actually editable; otherwise search the tree for a real EditText.
            val focusedInput = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { isEditableNode(it) }
            val editable = focusedInput ?: findEditable(root, 0)
                ?: return "当前画面没有搜索输入框（尚未进入搜索页），请先关闭弹窗或点击搜索图标打开搜索页"

            // Do NOT call ACTION_CLICK before ACTION_SET_TEXT — clicking an EditText pops up the TV
            // soft keyboard! ACTION_SET_TEXT injects text directly without any keyboard.
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            var ok = runCatching { editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
            if (ok) {
                // Some TV apps (Flutter / custom Compose EditTexts) return true from ACTION_SET_TEXT
                // without actually updating the field! Refresh & verify the text really landed.
                runCatching { Thread.sleep(70) }
                runCatching { editable.refresh() }
                val actual = editable.text?.toString().orEmpty()
                if (!actual.contains(text.take(2))) {
                    Log.i(TAG, "inputText ACTION_SET_TEXT returned true but node text='$actual', retrying via clipboard+paste")
                    ok = false
                }
            }

            // Fallback for Flutter / Compose TV / custom TextFields: put text into clipboard and PASTE!
            if (!ok) {
                val pasted = runCatching {
                    val latch = CountDownLatch(1)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        runCatching {
                            val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("acplus_voice", text))
                        }
                        latch.countDown()
                    }
                    latch.await(500, TimeUnit.MILLISECONDS)
                    runCatching { editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                    runCatching { Thread.sleep(60) }
                    val a11yPaste = runCatching { editable.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
                    runCatching { Thread.sleep(80) }
                    runCatching { editable.refresh() }
                    val afterA11y = editable.text?.toString().orEmpty()
                    if (!a11yPaste || !afterA11y.contains(text.take(2))) {
                        LocalAdbGrants.runShellSync(svc, "input keyevent 279")
                        runCatching { Thread.sleep(80) }
                    }
                    true
                }.getOrDefault(false)
                ok = pasted
                Log.i(TAG, "inputText '$text' used clipboard+paste fallback (ok=$ok)")
            }
            if (!ok) return "输入文字失败，请先点击搜索输入框让其获得焦点"

            // Submit search automatically via IME_ENTER or KEYCODE_ENTER
            val imeSubmitted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }.getOrDefault(false)
            } else {
                false
            }
            if (!imeSubmitted) {
                runCatching { Thread.sleep(120) }
                runCatching { LocalAdbGrants.runShellSync(svc, "input keyevent 66") }
            }
            // If the app auto-opened the TV soft keyboard, dismiss it cleanly so results are unobstructed
            // and subsequent D-pad/OK clicks never type stray letters into the search box!
            runCatching { Thread.sleep(120) }
            dismissSoftKeyboardIfOpen(svc)
            Log.i(TAG, "inputText '$text' submitted (imeEnter=$imeSubmitted)")
            return "已输入「$text」并已回车提交搜索（若页面未刷新出结果，请点击输入框右侧的「搜索」确认按钮）"
        }

        private fun isSoftKeyboardOpen(svc: VoiceAccessibilityService): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return false
            return runCatching {
                svc.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            }.getOrDefault(false)
        }

        private fun dismissSoftKeyboardIfOpen(svc: VoiceAccessibilityService): Boolean {
            if (!isSoftKeyboardOpen(svc)) return false
            Log.i(TAG, "soft keyboard is open -> dismissing with GLOBAL_ACTION_BACK")
            runCatching { svc.performGlobalAction(GLOBAL_ACTION_BACK) }
            runCatching { Thread.sleep(160) }
            return true
        }

        private fun findEditable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 20) return null
            if (isEditableNode(node)) return node
            for (i in 0 until node.childCount) {
                findEditable(node.getChild(i), depth + 1)?.let { return it }
            }
            return null
        }

        fun globalBack(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_BACK) == true
        fun globalHome(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_HOME) == true

        /**
         * Captures the current TV screen in ~50ms via AccessibilityService.takeScreenshot (API 30+),
         * falling back to Local ADB screencap on older Android TV versions.
         */
        fun captureScreenBitmap(context: Context): Bitmap? {
            val svc = instance
            if (svc != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val ref = AtomicReference<Bitmap?>(null)
                val latch = CountDownLatch(1)
                runCatching {
                    svc.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        svc.mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                runCatching {
                                    val hb = screenshot.hardwareBuffer
                                    val cs = screenshot.colorSpace
                                    val hw = Bitmap.wrapHardwareBuffer(hb, cs)
                                    val sw = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                    hw?.recycle()
                                    hb.close()
                                    ref.set(sw)
                                }
                                latch.countDown()
                            }

                            override fun onFailure(errorCode: Int) {
                                Log.w(TAG, "takeScreenshot failed code=$errorCode")
                                latch.countDown()
                            }
                        },
                    )
                    latch.await(2500, TimeUnit.MILLISECONDS)
                }
                ref.get()?.let { return it }
            }
            // Fallback: Local ADB screencap
            return runCatching {
                val tmp = File(context.cacheDir, "ac_vision_cap.png")
                val path = tmp.absolutePath
                LocalAdbGrants.runShellSync(context, "screencap -p \"$path\" && chmod 644 \"$path\"")
                if (tmp.exists() && tmp.length() > 1024) {
                    BitmapFactory.decodeFile(path).also { tmp.delete() }
                } else null
            }.getOrNull()
        }

        private fun findClickableAt(node: AccessibilityNodeInfo?, px: Int, py: Int, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 24 || !node.isVisibleToUser) return null
            val r = Rect()
            node.getBoundsInScreen(r)
            if (!r.contains(px, py)) return null
            // Prefer the deepest/smallest matching child node first
            var best: AccessibilityNodeInfo? = null
            for (i in 0 until node.childCount) {
                findClickableAt(node.getChild(i), px, py, depth + 1)?.let { best = it }
            }
            if (best != null) return best
            return if (node.isClickable || node.isFocusable) node else null
        }

        /**
         * Clicks screen coordinates (px, py) reliably on Android TV:
         * 1) Finds the underlying AccessibilityNodeInfo at (px, py). On Android TV (Compose TV /
         *    Leanback / Flutter), ACTION_CLICK often returns true without triggering playback,
         *    whereas focus + hardware KEYCODE_DPAD_CENTER (23) activates TV buttons reliably.
         * 2) Falls back to ACTION_CLICK, then hardware `input tap` via Local ADB.
         */
        fun tapAt(context: Context, px: Int, py: Int): Boolean {
            val svc = instance
            if (svc != null) dismissSoftKeyboardIfOpen(svc)
            val root = svc?.rootInActiveWindow
            if (root != null) {
                val target = findClickableAt(root, px, py, 0)
                if (target != null) {
                    var cur: AccessibilityNodeInfo? = target
                    var hops = 0
                    var clickableNode: AccessibilityNodeInfo? = null
                    var focusableNode: AccessibilityNodeInfo? = null
                    while (cur != null && hops < 4) {
                        if (cur.isFocused) {
                            runCatching { LocalAdbGrants.runShellSync(context, "input keyevent 23") }
                            Log.i(TAG, "tapAt ($px,$py) node already focused -> DPAD_CENTER: ${extractLabel(cur)}")
                            return true
                        }
                        if (focusableNode == null && cur.isFocusable) focusableNode = cur
                        if (clickableNode == null && cur.isClickable) clickableNode = cur
                        cur = cur.parent
                        hops++
                    }
                    // Try focusing the TV button and confirming with hardware DPAD_CENTER (23)
                    val toFocus = focusableNode ?: clickableNode
                    if (toFocus != null && runCatching { toFocus.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }.getOrDefault(false)) {
                        runCatching { Thread.sleep(70) }
                        runCatching { toFocus.refresh() }
                        if (toFocus.isFocused) {
                            runCatching { LocalAdbGrants.runShellSync(context, "input keyevent 23") }
                            Log.i(TAG, "tapAt ($px,$py) focused node -> DPAD_CENTER: ${extractLabel(toFocus)}")
                            return true
                        }
                    }
                    if (clickableNode != null && runCatching { clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                        Log.i(TAG, "tapAt ($px,$py) ACTION_CLICK node: ${extractLabel(clickableNode)}")
                        return true
                    }
                }
            }
            // Fallback for canvas/game/WebGL apps with no Accessibility tree: direct hardware ADB tap
            val adbOk = runCatching {
                LocalAdbGrants.runShellSync(context, "input tap $px $py")
                true
            }.getOrDefault(false)
            if (adbOk) return true
            return if (svc != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val path = Path().apply { moveTo(px.toFloat(), py.toFloat()) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                runCatching { svc.dispatchGesture(gesture, null, null) }.getOrDefault(false)
            } else false
        }

        private fun performClickOrTap(svc: VoiceAccessibilityService, item: ScreenItem): Boolean {
            dismissSoftKeyboardIfOpen(svc)
            var cur: AccessibilityNodeInfo? = item.node
            var hops = 0
            var clickableNode: AccessibilityNodeInfo? = null
            var focusableNode: AccessibilityNodeInfo? = null
            while (cur != null && hops < 4) {
                if (cur.isFocused) {
                    return runCatching {
                        LocalAdbGrants.runShellSync(svc.applicationContext, "input keyevent 23")
                        true
                    }.getOrDefault(false)
                }
                if (focusableNode == null && cur.isFocusable) focusableNode = cur
                if (clickableNode == null && cur.isClickable) clickableNode = cur
                cur = cur.parent
                hops++
            }
            val toFocus = focusableNode ?: clickableNode
            if (toFocus != null && runCatching { toFocus.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }.getOrDefault(false)) {
                runCatching { Thread.sleep(70) }
                runCatching { toFocus.refresh() }
                if (toFocus.isFocused) {
                    return runCatching {
                        LocalAdbGrants.runShellSync(svc.applicationContext, "input keyevent 23")
                        true
                    }.getOrDefault(false)
                }
            }
            if (clickableNode != null && runCatching { clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                return true
            }
            // Fallback: tap exact center via local ADB
            val cx = item.bounds.centerX()
            val cy = item.bounds.centerY()
            return runCatching {
                LocalAdbGrants.runShellSync(svc.applicationContext, "input tap $cx $cy")
                true
            }.getOrDefault(false)
        }
    }
}
