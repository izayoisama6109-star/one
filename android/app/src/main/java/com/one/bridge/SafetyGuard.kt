package com.one.bridge

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ToolError(message: String) : Exception(message)

/**
 * 安全防護：
 *  - 暫停開關（Kill switch）：使用者隨時可讓 Claude 失去所有能力
 *  - 受保護的 App：本 App 自己、權限授予畫面、安裝程式 → Claude 不能代替使用者授權或關掉防護
 *  - 使用者封鎖清單：例如銀行、密碼管理器 → 不能截圖、不能讀取、不能操作
 *  - 錄影授權等待中：Claude 不能自己按下系統的「開始錄影」
 *  - 操作紀錄：每個工具呼叫都寫進 audit.log，使用者可在 App 內查看
 */
class SafetyGuard(private val context: Context, private val config: BridgeConfig) {

    private val alwaysProtected = setOf(
        context.packageName,
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
    )

    private val logFile = File(context.filesDir, "audit.log")
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    val paused: Boolean get() = config.paused

    fun setPaused(v: Boolean) {
        config.paused = v
        log(if (v) "使用者暫停 Claude" else "使用者恢復 Claude")
    }

    fun checkNotPaused() {
        if (config.paused) throw ToolError(
            "The phone owner has paused Claude's access (One Bridge is paused). " +
                "Ask the user to resume it on the phone."
        )
    }

    fun isBlocked(pkg: String?): Boolean =
        pkg != null && (pkg in config.blockedPackages)

    /** 讀取畫面（截圖、元素樹）前呼叫 */
    fun checkCapture(foregroundPkg: String?) {
        checkNotPaused()
        if (isBlocked(foregroundPkg)) throw ToolError(
            "The foreground app ($foregroundPkg) is on the user's block list; " +
                "screen content is hidden. Ask the user to leave this app or handle it themselves."
        )
    }

    /** 執行會改變手機狀態的操作前呼叫 */
    fun checkAction(foregroundPkg: String?) {
        checkNotPaused()
        if (RecordingManager.state == RecordingManager.State.AWAITING_CONSENT) throw ToolError(
            "A screen-recording consent dialog is open. Only the phone owner may answer it; " +
                "wait for them instead of tapping it."
        )
        if (foregroundPkg != null && foregroundPkg in alwaysProtected) throw ToolError(
            "Actions are not allowed in $foregroundPkg (permission prompts, installers and " +
                "One Bridge itself must be handled by the phone owner)."
        )
        if (isBlocked(foregroundPkg)) throw ToolError(
            "The foreground app ($foregroundPkg) is on the user's block list; actions are not allowed."
        )
    }

    fun audit(tool: String, args: JSONObject) {
        // 不記錄輸入的文字內容本身，只記長度
        val safe = JSONObject(args.toString())
        if (safe.has("text")) safe.put("text", "<${safe.optString("text").length} chars>")
        log("$tool $safe")
    }

    @Synchronized
    fun log(line: String) {
        try {
            if (logFile.length() > 512 * 1024) {
                logFile.renameTo(File(context.filesDir, "audit.log.1"))
            }
            logFile.appendText("${timeFmt.format(Date())}  $line\n")
        } catch (_: Exception) {
            // 紀錄失敗不影響主流程
        }
    }

    fun tail(lines: Int = 80): String =
        try {
            logFile.readLines().takeLast(lines).joinToString("\n").ifEmpty { "（尚無紀錄）" }
        } catch (_: Exception) {
            "（尚無紀錄）"
        }
}
