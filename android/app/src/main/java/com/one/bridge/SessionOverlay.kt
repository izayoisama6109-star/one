package com.one.bridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

object Notifications {
    const val CHANNEL = "one_bridge"

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "One Bridge", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }
}

/**
 * 畫面右上角常駐的小標籤（類似 Chrome 的「Claude 正在控制此分頁」）：
 *  - 綠色「Claude 連線中 ‖」：Claude 可以操作；點一下暫停
 *  - 灰色「Claude 已暫停 ▶」：Claude 什麼都做不了；點一下恢復
 *  - Claude 每次呼叫工具時會閃一下，讓使用者知道正在被操作
 *
 * 使用 TYPE_ACCESSIBILITY_OVERLAY，不需要「顯示在其他應用程式上層」權限。
 */
class SessionOverlay(private val svc: BridgeService) {
    private var view: TextView? = null
    private val bg = GradientDrawable().apply { cornerRadius = 40f }

    fun show() {
        val wm = svc.getSystemService(WindowManager::class.java)
        val tv = TextView(svc).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(28, 10, 28, 10)
            background = bg
            setOnClickListener {
                svc.guard.setPaused(!svc.guard.paused)
                refresh()
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 140
        }
        wm.addView(tv, lp)
        view = tv
        refresh()
    }

    fun refresh() {
        svc.mainHandler.post {
            val tv = view ?: return@post
            if (svc.guard.paused) {
                tv.text = "Claude 已暫停 ▶"
                bg.setColor(Color.argb(200, 90, 90, 90))
            } else {
                tv.text = "Claude 連線中 ‖"
                bg.setColor(Color.argb(210, 20, 140, 80))
            }
        }
    }

    /** Claude 使用工具時閃一下 */
    fun pulse() {
        svc.mainHandler.post {
            val tv = view ?: return@post
            tv.animate().cancel()
            tv.alpha = 0.3f
            tv.animate().alpha(1f).setDuration(400).start()
        }
    }

    fun hide() {
        val tv = view ?: return
        view = null
        try {
            svc.getSystemService(WindowManager::class.java).removeView(tv)
        } catch (_: Exception) {
        }
    }
}
