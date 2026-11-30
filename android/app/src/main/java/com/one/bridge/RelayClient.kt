package com.one.bridge

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 中繼模式：手機在 NAT / 行動網路後面，外部連不進來，所以由手機「主動」以 WebSocket
 * 連到中繼伺服器（relay/），中繼伺服器再對外提供 MCP 端點給 Claude（claude.ai 自訂連接器、
 * Claude Code、或你自己用 Claude API 寫的 agent）。
 *
 * 訊息格式：
 *   relay → phone : {"id": "<request id>", "message": <JSON-RPC 訊息>}
 *   phone → relay : {"id": "<request id>", "message": <JSON-RPC 回覆 或 null>}
 */
class RelayClient(
    private val url: String,
    private val token: String,
    private val router: McpRouter,
    private val guard: SafetyGuard,
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val workers = Executors.newCachedThreadPool()
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var closed = false
    @Volatile
    private var socket: WebSocket? = null
    private var backoffMs = 1_000L

    @Volatile
    var status: String = "連線中…"
        private set

    fun start() {
        if (!url.startsWith("wss://")) {
            status = "錯誤：中繼網址必須是 wss://"
            return
        }
        connect()
    }

    private fun connect() {
        if (closed) return
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                status = "已連線"
                backoffMs = 1_000L
                guard.log("已連上中繼伺服器")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                workers.execute {
                    val envelope = try {
                        JSONObject(text)
                    } catch (_: Exception) {
                        return@execute
                    }
                    val id = envelope.optString("id")
                    val msg = envelope.optJSONObject("message") ?: return@execute
                    val reply = router.handle(msg)
                    webSocket.send(
                        JSONObject().put("id", id).put("message", reply ?: JSONObject.NULL).toString()
                    )
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                status = "已中斷（$code）"
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                status = if (response?.code == 401) "金鑰錯誤（401）" else "連線失敗：${t.message}"
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (closed) return
        val delay = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        handler.postDelayed({ connect() }, delay)
    }

    fun stop() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        socket?.close(1000, "bye")
        workers.shutdown()
        client.dispatcher.executorService.shutdown()
        status = "未啟用"
    }
}
