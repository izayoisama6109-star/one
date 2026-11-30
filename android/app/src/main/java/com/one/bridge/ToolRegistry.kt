package com.one.bridge

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.roundToInt

/** MCP 工具結果：content 為 text / image 區塊 */
class ToolResult(val isError: Boolean = false) {
    val content = JSONArray()

    fun text(s: String) = apply {
        content.put(JSONObject().put("type", "text").put("text", s))
    }

    fun image(base64: String, mime: String = "image/jpeg") = apply {
        content.put(JSONObject().put("type", "image").put("data", base64).put("mimeType", mime))
    }

    fun toJson(): JSONObject = JSONObject().put("content", content).put("isError", isError)
}

/**
 * Claude 可使用的工具。名稱與用法刻意比照 Chrome 版 Claude（screenshot / read_page / find /
 * computer 動作 / navigate / gif 錄製），讓 Claude 在手機上用一樣的方式工作。
 */
class ToolRegistry(private val svc: BridgeService) {

    private enum class Kind { INFO, READ, ACTION }

    private class Tool(
        val name: String,
        val description: String,
        val schema: JSONObject,
        val kind: Kind,
        val handler: (JSONObject) -> ToolResult,
    )

    private val tools = LinkedHashMap<String, Tool>()
    private val lock = Any()

    init {
        registerAll()
    }

    fun listJson(): JSONArray = JSONArray().also { arr ->
        tools.values.forEach {
            arr.put(
                JSONObject()
                    .put("name", it.name)
                    .put("description", it.description)
                    .put("inputSchema", it.schema)
            )
        }
    }

    /** 一次只執行一個工具，避免兩個 Claude 用戶端同時操作造成混亂 */
    fun call(name: String, args: JSONObject): ToolResult {
        val tool = tools[name] ?: return ToolResult(true).text("Unknown tool: $name")
        synchronized(lock) {
            return try {
                when (tool.kind) {
                    Kind.INFO -> Unit
                    Kind.READ -> svc.guard.checkCapture(svc.currentPackage())
                    Kind.ACTION -> svc.guard.checkAction(svc.currentPackage())
                }
                svc.guard.audit(name, args)
                svc.overlay?.pulse()
                val result = tool.handler(args)
                if (tool.kind == Kind.ACTION && args.optBoolean("screenshot_after", false) && !result.isError) {
                    Thread.sleep(args.optLong("settle_ms", 700).coerceIn(0, 5000))
                    appendScreenshot(result)
                }
                result
            } catch (e: ToolError) {
                ToolResult(true).text(e.message ?: "Error")
            } catch (e: Exception) {
                ToolResult(true).text("Internal error: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    // ===================================================================== 工具定義

    private fun registerAll() {
        add(
            "device_info", Kind.INFO,
            "Get phone model, Android version, screen size, the screenshot coordinate space, " +
                "the foreground app, and whether the owner has paused access.",
            schema(),
        ) {
            val p = svc.realSize()
            val s = svc.scale()
            ToolResult().text(
                JSONObject()
                    .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .put("android", Build.VERSION.RELEASE)
                    .put("sdk", Build.VERSION.SDK_INT)
                    .put("screen_px", "${p.x}x${p.y}")
                    .put("screenshot_px", "${(p.x * s).roundToInt()}x${(p.y * s).roundToInt()}")
                    .put("coordinate_space", "screenshot_px")
                    .put("foreground_app", svc.currentPackage())
                    .put("paused", svc.guard.paused)
                    .put("recording", RecordingManager.state.name)
                    .toString(2)
            )
        }

        add(
            "screenshot", Kind.READ,
            "Capture the phone screen as a JPEG. All tap/swipe coordinates use this image's pixel space. " +
                "Call this (or read_screen) before acting and after acting to verify the result.",
            schema(),
        ) { appendScreenshot(ToolResult()) }

        add(
            "read_screen", Kind.READ,
            "Read the on-screen UI as an accessibility tree (like read_page in a browser). Each element has a ref " +
                "(e1, e2, ...) usable by tap/long_press/type_text/scroll, plus its center and size in screenshot " +
                "pixels. Cheaper and more precise than screenshots for text-heavy screens. Refs reset on each call.",
            schema(
                "interactive_only" to prop("boolean", "Only list clickable/editable/scrollable elements. Default false."),
                "max_nodes" to prop("integer", "Maximum elements to list. Default 300."),
            ),
        ) { a ->
            ToolResult().text(
                "Foreground app: ${svc.currentPackage()}\n" +
                    svc.uiTree.snapshot(a.optBoolean("interactive_only", false), a.optInt("max_nodes", 300).coerceIn(20, 2000))
            )
        }

        add(
            "find", Kind.READ,
            "Find on-screen elements whose text, description, hint or resource id contains the query " +
                "(case-insensitive). Returns refs usable by other tools.",
            schema(
                "query" to prop("string", "Text to look for, e.g. 'Sign in' or 'search'."),
                "max_results" to prop("integer", "Default 20."),
                required = listOf("query"),
            ),
        ) { a -> ToolResult().text(svc.uiTree.find(a.getString("query"), a.optInt("max_results", 20).coerceIn(1, 100))) }

        add(
            "tap", Kind.ACTION,
            "Tap an element by ref (preferred) or at x,y in screenshot pixels.",
            schema(*target(), *after()),
        ) { a ->
            val ref = a.optString("ref").ifEmpty { null }
            val msg = if (ref != null) svc.uiTree.click(ref) else {
                val (x, y) = point(a, "x", "y")
                svc.tapReal(x, y)
                "Tapped (${a.getDouble("x")}, ${a.getDouble("y")})."
            }
            ToolResult().text(msg)
        }

        add(
            "long_press", Kind.ACTION,
            "Long-press an element by ref or at x,y in screenshot pixels.",
            schema(*target(), "duration_ms" to prop("integer", "Default 700."), *after()),
        ) { a ->
            val ref = a.optString("ref").ifEmpty { null }
            val msg = if (ref != null) svc.uiTree.longClick(ref) else {
                val (x, y) = point(a, "x", "y")
                svc.tapReal(x, y, a.optLong("duration_ms", 700).coerceIn(300, 5000))
                "Long-pressed (${a.getDouble("x")}, ${a.getDouble("y")})."
            }
            ToolResult().text(msg)
        }

        add(
            "swipe", Kind.ACTION,
            "Swipe/drag from (x1,y1) to (x2,y2) in screenshot pixels. Use a long duration_ms (>=800) for drag-and-drop.",
            schema(
                "x1" to prop("number", "Start x"), "y1" to prop("number", "Start y"),
                "x2" to prop("number", "End x"), "y2" to prop("number", "End y"),
                "duration_ms" to prop("integer", "Default 300."),
                *after(),
                required = listOf("x1", "y1", "x2", "y2"),
            ),
        ) { a ->
            val (x1, y1) = point(a, "x1", "y1")
            val (x2, y2) = point(a, "x2", "y2")
            svc.swipeReal(x1, y1, x2, y2, a.optLong("duration_ms", 300).coerceIn(50, 5000))
            ToolResult().text("Swiped.")
        }

        add(
            "scroll", Kind.ACTION,
            "Scroll the screen (or the element given by ref) in a direction. 'down' reveals content further down.",
            schema(
                "direction" to prop("string", "Direction to scroll.", listOf("up", "down", "left", "right")),
                "ref" to prop("string", "Optional scrollable element ref."),
                "amount" to prop("number", "Fraction of the area to scroll, 0.1-0.9. Default 0.6."),
                *after(),
                required = listOf("direction"),
            ),
        ) { a -> ToolResult().text(scroll(a)) }

        add(
            "type_text", Kind.ACTION,
            "Type text into the focused input, or into the input given by ref. Works for any language/emoji. " +
                "Set submit=true to press the keyboard's enter/search/send action.",
            schema(
                "text" to prop("string", "Text to enter."),
                "ref" to prop("string", "Optional editable element ref."),
                "mode" to prop("string", "replace (default) or append.", listOf("replace", "append")),
                "submit" to prop("boolean", "Press IME enter afterwards. Default false."),
                *after(),
                required = listOf("text"),
            ),
        ) { a ->
            ToolResult().text(
                svc.uiTree.setText(
                    a.optString("ref").ifEmpty { null }, a.getString("text"),
                    a.optString("mode") == "append", a.optBoolean("submit", false),
                )
            )
        }

        add(
            "press_key", Kind.ACTION,
            "Press a system navigation key.",
            schema(
                "key" to prop(
                    "string", "Key to press.",
                    listOf("back", "home", "recents", "notifications", "quick_settings", "lock_screen", "power_dialog"),
                ),
                *after(),
                required = listOf("key"),
            ),
        ) { a ->
            val action = when (a.getString("key")) {
                "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                "lock_screen" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                "power_dialog" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
                else -> throw ToolError("Unknown key")
            }
            svc.globalAction(action)
            ToolResult().text("Pressed ${a.getString("key")}.")
        }

        add(
            "list_apps", Kind.INFO,
            "List launchable apps (label and package name), optionally filtered.",
            schema("query" to prop("string", "Optional filter on label or package.")),
        ) { a ->
            svc.guard.checkNotPaused()
            val q = a.optString("query").lowercase()
            val pm = svc.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(intent, 0)
                .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                .distinctBy { it.second }
                .filter { q.isEmpty() || it.first.lowercase().contains(q) || it.second.lowercase().contains(q) }
                .sortedBy { it.first.lowercase() }
            ToolResult().text(apps.joinToString("\n") { "${it.first} — ${it.second}" }.ifEmpty { "No matching apps." })
        }

        add(
            "open_app", Kind.ACTION,
            "Launch an app by package name (see list_apps).",
            schema("package" to prop("string", "e.g. com.android.chrome"), *after(), required = listOf("package")),
        ) { a ->
            val pkg = a.getString("package")
            if (svc.guard.isBlocked(pkg)) throw ToolError("$pkg is on the user's block list.")
            val launch = svc.packageManager.getLaunchIntentForPackage(pkg)
                ?: throw ToolError("No launchable app with package $pkg.")
            svc.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ToolResult().text("Opened $pkg.")
        }

        add(
            "open_url", Kind.ACTION,
            "Open an http(s) URL on the phone, like navigate in a browser. Optionally force a browser package " +
                "such as com.android.chrome.",
            schema(
                "url" to prop("string", "http:// or https:// URL"),
                "package" to prop("string", "Optional app to open it with."),
                *after(),
                required = listOf("url"),
            ),
        ) { a ->
            val uri = Uri.parse(a.getString("url"))
            if (uri.scheme != "https" && uri.scheme != "http") throw ToolError("Only http(s) URLs are allowed.")
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            a.optString("package").ifEmpty { null }?.let {
                if (svc.guard.isBlocked(it)) throw ToolError("$it is on the user's block list.")
                intent.setPackage(it)
            }
            try {
                svc.startActivity(intent)
            } catch (e: Exception) {
                throw ToolError("No app can open this URL: ${e.message}")
            }
            ToolResult().text("Opened $uri.")
        }

        add(
            "wait", Kind.INFO,
            "Wait for the screen to settle (max 10000 ms).",
            schema("ms" to prop("integer", "Milliseconds."), required = listOf("ms")),
        ) { a ->
            Thread.sleep(a.getLong("ms").coerceIn(0, 10_000))
            ToolResult().text("Waited.")
        }

        add(
            "record_frames", Kind.READ,
            "Record the screen as a sequence of frames for you to watch (like a short GIF): takes a screenshot " +
                "every 1/fps seconds. Use it to observe animations, videos or loading. Needs no extra permission.",
            schema(
                "seconds" to prop("number", "Duration, max 15. Default 4."),
                "fps" to prop("number", "Frames per second, max 3. Default 1."),
                "max_side" to prop("integer", "Long side of each frame in px. Default 720."),
            ),
        ) { a -> recordFrames(a) }

        add(
            "start_recording", Kind.INFO,
            "Start a real screen recording (MP4) with Android's MediaProjection. The phone owner must tap " +
                "'Start' on the system consent dialog. Stop it with stop_recording to receive sampled frames.",
            schema("max_seconds" to prop("integer", "Auto-stop after this many seconds (max 600). Default 120.")),
        ) { a ->
            svc.guard.checkCapture(svc.currentPackage())
            val maxSec = a.optInt("max_seconds", 120).coerceIn(5, 600)
            val future = RecordingManager.requestStart(svc, maxSec)
            try {
                val file = future.get(60, TimeUnit.SECONDS)
                ToolResult().text("Recording started (auto-stops after ${maxSec}s): ${file.name}")
            } catch (e: TimeoutException) {
                RecordingManager.cancelConsent()
                throw ToolError("The phone owner did not approve the recording within 60 seconds.")
            } catch (e: java.util.concurrent.ExecutionException) {
                throw ToolError(e.cause?.message ?: "Recording could not start.")
            }
        }

        add(
            "stop_recording", Kind.INFO,
            "Stop the screen recording. Returns evenly sampled frames as images and the MP4 path on the phone.",
            schema(
                "frames" to prop("integer", "How many frames to return, 0-20. Default 8."),
                "max_side" to prop("integer", "Long side of each frame in px. Default 720."),
            ),
        ) { a ->
            val file = try {
                RecordingManager.requestStop().get(15, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.ExecutionException) {
                throw ToolError(e.cause?.message ?: "Could not stop recording.")
            }
            val n = a.optInt("frames", 8).coerceIn(0, 20)
            val frames = FrameSampler.sample(file, n, a.optInt("max_side", 720).coerceIn(240, 1600))
            val r = ToolResult().text(
                "Saved ${file.absolutePath} (${file.length() / 1024} KB, ${frames.durationMs / 1000.0}s). " +
                    "${frames.items.size} frames follow in time order."
            )
            frames.items.forEach { (t, b64) -> r.text("t=${t / 1000.0}s").image(b64) }
            r
        }
    }

    // ===================================================================== 實作細節

    private fun appendScreenshot(r: ToolResult): ToolResult {
        val pkg = svc.currentPackage()
        svc.guard.checkCapture(pkg)
        val full = svc.captureBitmap()
        val shot = Images.scaleBy(full, svc.scale())
        r.image(Images.jpegBase64(shot, 75))
        r.text("Screenshot ${shot.width}x${shot.height} px (device ${full.width}x${full.height}). Foreground app: $pkg.")
        return r
    }

    private fun recordFrames(a: JSONObject): ToolResult {
        val seconds = a.optDouble("seconds", 4.0).coerceIn(0.5, 15.0)
        val fps = a.optDouble("fps", 1.0).coerceIn(0.2, 3.0)
        val maxSide = a.optInt("max_side", 720).coerceIn(240, 1600)
        val count = (seconds * fps).roundToInt().coerceIn(1, 30)
        val interval = (1000 / fps).toLong()
        val r = ToolResult().text("$count frames over ${seconds}s at ${fps}fps follow in time order.")
        val t0 = System.currentTimeMillis()
        for (i in 0 until count) {
            val due = t0 + i * interval
            val wait = due - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            svc.guard.checkCapture(svc.currentPackage())
            val bmp = Images.scaleToMaxSide(svc.captureBitmap(), maxSide)
            r.text("t=${(System.currentTimeMillis() - t0) / 1000.0}s").image(Images.jpegBase64(bmp, 60))
        }
        return r
    }

    private fun scroll(a: JSONObject): String {
        val dir = a.getString("direction")
        val amount = a.optDouble("amount", 0.6).coerceIn(0.1, 0.9).toFloat()
        val ref = a.optString("ref").ifEmpty { null }
        val area = if (ref != null) svc.uiTree.resolve(ref).bounds else {
            val p = svc.realSize()
            // 避開狀態列與導覽列
            android.graphics.Rect(0, (p.y * 0.15).toInt(), p.x, (p.y * 0.85).toInt())
        }
        val cx = area.exactCenterX()
        val cy = area.exactCenterY()
        val dx = area.width() * amount / 2
        val dy = area.height() * amount / 2
        // 手指移動方向與內容捲動方向相反
        when (dir) {
            "down" -> svc.swipeReal(cx, cy + dy, cx, cy - dy, 350)
            "up" -> svc.swipeReal(cx, cy - dy, cx, cy + dy, 350)
            "right" -> svc.swipeReal(cx + dx, cy, cx - dx, cy, 350)
            "left" -> svc.swipeReal(cx - dx, cy, cx + dx, cy, 350)
            else -> throw ToolError("direction must be up/down/left/right")
        }
        return "Scrolled $dir."
    }

    /** 截圖座標 → 實際螢幕座標 */
    private fun point(a: JSONObject, xKey: String, yKey: String): Pair<Float, Float> {
        if (!a.has(xKey) || !a.has(yKey)) throw ToolError("Provide ref, or both $xKey and $yKey.")
        return svc.toReal(a.getDouble(xKey)) to svc.toReal(a.getDouble(yKey))
    }

    // ===================================================================== JSON Schema helpers

    private fun add(name: String, kind: Kind, description: String, schema: JSONObject, handler: (JSONObject) -> ToolResult) {
        tools[name] = Tool(name, description, schema, kind, handler)
    }

    private fun prop(type: String, description: String, enum: List<String>? = null): JSONObject =
        JSONObject().put("type", type).put("description", description).also {
            if (enum != null) it.put("enum", JSONArray(enum))
        }

    private fun schema(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val p = JSONObject()
        props.forEach { p.put(it.first, it.second) }
        return JSONObject()
            .put("type", "object")
            .put("properties", p)
            .put("required", JSONArray(required))
            .put("additionalProperties", false)
    }

    private fun target() = arrayOf(
        "ref" to prop("string", "Element ref from read_screen/find (preferred)."),
        "x" to prop("number", "X in screenshot pixels (if no ref)."),
        "y" to prop("number", "Y in screenshot pixels (if no ref)."),
    )

    private fun after() = arrayOf(
        "screenshot_after" to prop("boolean", "Return a screenshot after the action. Default false."),
        "settle_ms" to prop("integer", "Wait before that screenshot. Default 700."),
    )
}
