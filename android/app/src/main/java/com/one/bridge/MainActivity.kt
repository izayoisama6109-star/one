package com.one.bridge

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address

/** 設定畫面（純程式碼建構，不依賴 AndroidX） */
class MainActivity : Activity() {

    private lateinit var cfg: BridgeConfig
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var guide: TextView
    private lateinit var localSwitch: Switch
    private lateinit var lanSwitch: Switch
    private lateinit var portInput: EditText
    private lateinit var relaySwitch: Switch
    private lateinit var relayInput: EditText
    private lateinit var pauseSwitch: Switch
    private lateinit var blockedInput: EditText
    private lateinit var tokenView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = BridgeConfig(this)

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(32))
        }
        val scroll = ScrollView(this).apply { addView(root) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)

        title("One Bridge", 24f)
        note("讓 Claude 像在電腦上操作 Chrome 一樣操作這支手機：截圖、讀取畫面元素、點擊、滑動、輸入、錄影。")

        status = note("")
        button("① 開啟無障礙設定，啟用「One Bridge」") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        if (Build.VERSION.SDK_INT >= 33) {
            button("② 允許通知（錄影時顯示停止按鈕）") {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }

        section("安全")
        pauseSwitch = switch("暫停 Claude（無法截圖、無法操作）", cfg.paused)
        note("封鎖的 App（每行一個套件名稱，例如銀行、密碼管理器）。Claude 在這些 App 中看不到畫面也不能操作：")
        blockedInput = input(cfg.blockedPackages.joinToString("\n"), multiLine = true)

        section("連線方式 A：本機（USB / 同一個 Wi-Fi）")
        localSwitch = switch("啟用本機 MCP 伺服器", cfg.localEnabled)
        note("連接埠：")
        portInput = input(cfg.port.toString(), number = true)
        lanSwitch = switch("允許區網連線（不勾則只能透過 USB adb forward）", cfg.allowLan)

        section("連線方式 B：中繼伺服器（雲端 Claude / 外出時）")
        relaySwitch = switch("啟用中繼連線", cfg.relayEnabled)
        note("中繼網址（wss://…/phone）：")
        relayInput = input(cfg.relayUrl)

        section("連線金鑰")
        tokenView = note(cfg.token).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        row(
            "複製金鑰" to { copy(cfg.token) },
            "重新產生" to {
                cfg.regenerateToken()
                tokenView.text = cfg.token
                apply()
            },
        )

        button("儲存並套用") { apply() }
        button("查看 Claude 操作紀錄") { showLog() }

        section("如何連接 Claude")
        guide = note("").apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            textSize = 12f
        }
        button("複製 Claude Code 連線指令") { copy(claudeCodeCommand()) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun apply() {
        cfg.localEnabled = localSwitch.isChecked
        cfg.allowLan = lanSwitch.isChecked
        cfg.port = portInput.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: 8765
        cfg.relayEnabled = relaySwitch.isChecked
        cfg.relayUrl = relayInput.text.toString()
        cfg.blockedPackages = blockedInput.text.toString().split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val svc = BridgeService.instance
        if (svc != null) {
            svc.guard.setPaused(pauseSwitch.isChecked)
            svc.restartTransports()
        } else {
            cfg.paused = pauseSwitch.isChecked
        }
        Toast.makeText(this, "已套用", Toast.LENGTH_SHORT).show()
        root.postDelayed({ refresh() }, 800)
    }

    private fun refresh() {
        val svc = BridgeService.instance
        status.text = if (svc == null) {
            "狀態：⚠️ 無障礙服務未啟用 — Claude 目前無法使用這支手機"
        } else {
            "狀態：✅ 無障礙服務已啟用\n本機伺服器：${svc.localStatus}\n中繼：${svc.relayStatus}" +
                (if (cfg.paused) "\n⏸ Claude 已暫停" else "")
        }
        val lanIp = lanAddress()
        guide.text = buildString {
            append("【USB + Claude Code】\n")
            append("adb forward tcp:${cfg.port} tcp:${cfg.port}\n")
            append(claudeCodeCommand()).append("\n\n")
            if (cfg.allowLan && lanIp != null) {
                append("【同一個 Wi-Fi】網址改成 http://$lanIp:${cfg.port}/mcp\n\n")
            }
            append("【中繼伺服器】在 relay/ 設定 DEVICE_TOKEN=上面的金鑰，\n")
            append("Claude 連 https://<relay>/mcp ，使用 CLIENT_TOKEN。")
        }
    }

    private fun claudeCodeCommand() =
        "claude mcp add --transport http phone http://127.0.0.1:${cfg.port}/mcp " +
            "--header \"Authorization: Bearer ${cfg.token}\""

    private fun lanAddress(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }

    private fun showLog() {
        val text = BridgeService.instance?.guard?.tail() ?: SafetyGuard(this, cfg).tail()
        AlertDialog.Builder(this)
            .setTitle("操作紀錄（最近 80 筆）")
            .setMessage(text)
            .setPositiveButton("關閉", null)
            .show()
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("One Bridge", text))
        Toast.makeText(this, "已複製", Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- 簡易 UI 工具

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun add(v: View) = v.also {
        root.addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
    }

    private fun title(text: String, size: Float) = add(TextView(this).apply {
        this.text = text
        textSize = size
        setTypeface(typeface, Typeface.BOLD)
    }) as TextView

    private fun section(text: String) = title(text, 17f).also {
        (it.layoutParams as LinearLayout.LayoutParams).topMargin = dp(20)
    }

    private fun note(text: String) = add(TextView(this).apply { this.text = text; textSize = 14f }) as TextView

    private fun button(text: String, onClick: () -> Unit) =
        add(Button(this).apply { this.text = text; isAllCaps = false; setOnClickListener { onClick() } })

    private fun switch(text: String, checked: Boolean) =
        add(Switch(this).apply { this.text = text; isChecked = checked; textSize = 14f }) as Switch

    private fun input(value: String, multiLine: Boolean = false, number: Boolean = false) = add(EditText(this).apply {
        setText(value)
        inputType = when {
            number -> InputType.TYPE_CLASS_NUMBER
            multiLine -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        if (multiLine) minLines = 2
    }) as EditText

    private fun row(vararg buttons: Pair<String, () -> Unit>) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.forEach { (label, action) ->
            r.addView(
                Button(this).apply { text = label; isAllCaps = false; setOnClickListener { action() } },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        add(r)
    }
}
