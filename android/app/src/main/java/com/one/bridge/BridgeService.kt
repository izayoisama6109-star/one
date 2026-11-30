package com.one.bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * 核心服務。Android 的無障礙服務（AccessibilityService）是一般 App 唯一能
 * 「看見其他 App 的畫面並代替使用者操作」的正式管道，不需要 root：
 *  - dispatchGesture()      → 點擊、長按、滑動
 *  - performGlobalAction()  → 返回、主畫面、多工、通知欄
 *  - windows / node tree    → 類似 Chrome 的 accessibility tree，讓 Claude 用元素 ref 操作
 *  - takeScreenshot()       → API 30 起可直接截圖，不需 MediaProjection 授權
 *
 * MCP 伺服器（本機 HTTP 與中繼 WebSocket）也跑在這個服務裡，服務被系統綁定時才存在，
 * 使用者在「設定 > 無障礙」關掉它，Claude 就立刻失去所有能力。
 */
class BridgeService : AccessibilityService() {

    companion object {
        private const val TAG = "OneBridge"

        @Volatile
        var instance: BridgeService? = null
            private set
    }

    lateinit var config: BridgeConfig
        private set
    lateinit var guard: SafetyGuard
        private set
    lateinit var uiTree: UiTree
        private set
    lateinit var tools: ToolRegistry
        private set
    private lateinit var router: McpRouter

    val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    private var localServer: LocalMcpServer? = null
    private var relay: RelayClient? = null
    var overlay: SessionOverlay? = null
        private set

    @Volatile
    private var lastEventPackage: String? = null

    val relayStatus: String get() = relay?.status ?: "未啟用"
    val localStatus: String
        get() = localServer?.let { if (it.isAlive) "執行中（port ${it.listeningPort}）" else "已停止" } ?: "未啟用"

    override fun onServiceConnected() {
        super.onServiceConnected()
        config = BridgeConfig(this)
        guard = SafetyGuard(this, config)
        uiTree = UiTree(this)
        tools = ToolRegistry(this)
        router = McpRouter(tools)
        Notifications.ensureChannel(this)
        instance = this
        overlay = SessionOverlay(this).also { it.show() }
        guard.log("無障礙服務已啟用")
        restartTransports()
    }

    /** 依照目前設定重新啟動本機伺服器 / 中繼連線 */
    fun restartTransports() {
        localServer?.stop()
        localServer = null
        relay?.stop()
        relay = null

        if (config.localEnabled) {
            val host = if (config.allowLan) "0.0.0.0" else "127.0.0.1"
            try {
                localServer = LocalMcpServer(host, config.port, config.token, router).also { it.begin() }
                guard.log("本機 MCP 伺服器啟動於 $host:${config.port}")
            } catch (e: Exception) {
                Log.e(TAG, "local server failed", e)
                guard.log("本機 MCP 伺服器啟動失敗：${e.message}")
            }
        }
        if (config.relayEnabled && config.relayUrl.isNotEmpty()) {
            relay = RelayClient(config.relayUrl, config.token, router, guard).also { it.start() }
        }
        overlay?.refresh()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.let { lastEventPackage = it }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        localServer?.stop()
        relay?.stop()
        overlay?.hide()
        screenshotExecutor.shutdownNow()
        if (::guard.isInitialized) guard.log("無障礙服務已停止")
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 畫面資訊

    /** 目前取得焦點的 App 套件名稱 */
    fun currentPackage(): String? =
        try {
            rootInActiveWindow?.packageName?.toString() ?: lastEventPackage
        } catch (_: Exception) {
            lastEventPackage
        }

    @Suppress("DEPRECATION")
    fun realSize(): Point {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return Point().also { display.getRealSize(it) }
    }

    /** 實際螢幕像素 → 截圖像素 的縮放比例。Claude 看到與使用的座標都是截圖座標。 */
    fun scale(): Double {
        val p = realSize()
        return min(1.0, config.maxSide.toDouble() / max(p.x, p.y))
    }

    fun toReal(v: Double): Float = (v / scale()).toFloat()
    fun toShot(v: Int): Int = Math.round(v * scale()).toInt()

    // ---------------------------------------------------------------- 截圖

    /** 以無障礙 API 截取整個螢幕（不含 FLAG_SECURE 視窗，例如部分銀行 App） */
    fun captureBitmap(): Bitmap {
        repeat(3) { attempt ->
            val future = CompletableFuture<Bitmap>()
            takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        val copy = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        if (copy == null) future.completeExceptionally(ToolError("Could not decode screenshot"))
                        else future.complete(copy)
                    } finally {
                        buffer.close()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    future.completeExceptionally(ScreenshotFailure(errorCode))
                }
            })
            try {
                return future.get(5, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                val cause = e.cause
                // 系統限制截圖頻率（約每秒 3 張），稍等後重試
                if (cause is ScreenshotFailure &&
                    cause.code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && attempt < 2
                ) {
                    Thread.sleep(350)
                } else {
                    throw ToolError(describeScreenshotError(cause))
                }
            }
        }
        throw ToolError("Screenshot failed")
    }

    private class ScreenshotFailure(val code: Int) : Exception("screenshot error $code")

    private fun describeScreenshotError(e: Throwable?): String = when {
        e is ToolError -> e.message ?: "Screenshot failed"
        e is ScreenshotFailure && e.code == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
            "The screen shows a secure window (FLAG_SECURE) that Android does not allow to be captured. " +
                "Use read_screen instead, or ask the user."
        e is ScreenshotFailure && e.code == ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
            "Screenshot permission is missing; re-enable the One Bridge accessibility service."
        e is ScreenshotFailure -> "Screenshot failed (Android error code ${e.code})"
        else -> "Screenshot failed: ${e?.message}"
    }

    // ---------------------------------------------------------------- 手勢（座標皆為實際螢幕像素）

    private fun dispatch(path: Path, durationMs: Long) {
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 10_000))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val done = CompletableFuture<Boolean>()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                done.complete(true)
            }

            override fun onCancelled(g: GestureDescription?) {
                done.complete(false)
            }
        }, mainHandler)
        if (!accepted) throw ToolError("Android rejected the gesture")
        val ok = try {
            done.get(durationMs + 5_000, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            false
        }
        if (!ok) throw ToolError("The gesture was cancelled (the screen may have changed)")
    }

    fun tapReal(x: Float, y: Float, durationMs: Long = 60) {
        checkInside(x, y)
        dispatch(Path().apply { moveTo(x, y) }, durationMs)
    }

    fun swipeReal(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        checkInside(x1, y1)
        checkInside(x2, y2)
        dispatch(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, durationMs)
    }

    private fun checkInside(x: Float, y: Float) {
        val p = realSize()
        if (x < 0 || y < 0 || x >= p.x || y >= p.y) {
            throw ToolError("Coordinate is outside the screen. Use screenshot coordinates (see device_info).")
        }
    }

    fun globalAction(action: Int) {
        if (!performGlobalAction(action)) throw ToolError("Android rejected the key action")
    }
}
