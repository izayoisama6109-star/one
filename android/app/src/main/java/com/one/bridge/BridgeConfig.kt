package com.one.bridge

import android.content.Context
import android.util.Base64
import java.security.SecureRandom

/** 使用者設定，存在 SharedPreferences。 */
class BridgeConfig(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("one_bridge", Context.MODE_PRIVATE)

    /** 本機 MCP 伺服器（USB adb forward 或區網） */
    var localEnabled: Boolean
        get() = sp.getBoolean("local_enabled", true)
        set(v) = sp.edit().putBoolean("local_enabled", v).apply()

    var port: Int
        get() = sp.getInt("port", 8765)
        set(v) = sp.edit().putInt("port", v).apply()

    /** false = 只綁 127.0.0.1（需要 adb forward）；true = 綁 0.0.0.0 讓區網可連 */
    var allowLan: Boolean
        get() = sp.getBoolean("allow_lan", false)
        set(v) = sp.edit().putBoolean("allow_lan", v).apply()

    /** 中繼模式：手機主動以 WebSocket 連出到中繼伺服器，讓雲端的 Claude 也能連到手機 */
    var relayEnabled: Boolean
        get() = sp.getBoolean("relay_enabled", false)
        set(v) = sp.edit().putBoolean("relay_enabled", v).apply()

    var relayUrl: String
        get() = sp.getString("relay_url", "") ?: ""
        set(v) = sp.edit().putString("relay_url", v.trim()).apply()

    /** 使用者按下暫停後，Claude 無法截圖也無法操作 */
    var paused: Boolean
        get() = sp.getBoolean("paused", false)
        set(v) = sp.edit().putBoolean("paused", v).apply()

    /** 截圖長邊像素上限；Claude 使用的座標就是這個縮放後的截圖座標 */
    var maxSide: Int
        get() = sp.getInt("max_side", 1280)
        set(v) = sp.edit().putInt("max_side", v.coerceIn(480, 2560)).apply()

    /** 使用者自訂的封鎖 App（套件名稱），Claude 在這些 App 中不能截圖、不能讀取、不能操作 */
    var blockedPackages: Set<String>
        get() = (sp.getString("blocked", "") ?: "")
            .split(',', '\n', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        set(v) = sp.edit().putString("blocked", v.joinToString("\n")).apply()

    /** 連線金鑰：本機伺服器的 Bearer token，也是連到中繼伺服器的 DEVICE_TOKEN */
    val token: String
        get() = sp.getString("token", null) ?: regenerateToken()

    fun regenerateToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val t = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        sp.edit().putString("token", t).apply()
        return t
    }
}
