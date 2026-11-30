package com.one.bridge

import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.security.MessageDigest

/**
 * MCP Streamable HTTP 傳輸（僅 POST + JSON 回應，不使用 SSE）。
 *
 *   POST /mcp   Authorization: Bearer <token>
 *
 * 預設只綁 127.0.0.1：電腦用 `adb forward tcp:8765 tcp:8765` 後，
 * Claude Code 即可連 http://127.0.0.1:8765/mcp。
 */
class LocalMcpServer(
    host: String,
    port: Int,
    private val token: String,
    private val router: McpRouter,
) : NanoHTTPD(host, port) {

    fun begin() = start(SOCKET_READ_TIMEOUT, true)

    override fun serve(session: IHTTPSession): Response {
        if (session.uri != "/mcp" && session.uri != "/mcp/") {
            return text(Response.Status.NOT_FOUND, "Not found")
        }
        // NanoHTTPD 會把標頭名稱轉成小寫
        if (!authorized(session.headers["authorization"])) {
            return text(Response.Status.UNAUTHORIZED, "Missing or invalid bearer token").also {
                it.addHeader("WWW-Authenticate", "Bearer")
            }
        }
        // 防 DNS rebinding：瀏覽器送來的跨站請求一律拒絕（MCP 規範建議驗證 Origin）
        val origin = session.headers["origin"]
        if (origin != null && origin != "null") {
            return text(Response.Status.FORBIDDEN, "Browser origins are not allowed")
        }
        if (session.method != Method.POST) {
            return text(Response.Status.METHOD_NOT_ALLOWED, "Use POST").also { it.addHeader("Allow", "POST") }
        }

        val length = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (length <= 0 || length > 1_000_000) return text(Response.Status.BAD_REQUEST, "Bad body length")
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = session.inputStream.read(buf, read, length - read)
            if (n < 0) break
            read += n
        }
        val reply = router.handleRaw(String(buf, 0, read, Charsets.UTF_8))
            ?: return newFixedLengthResponse(Response.Status.ACCEPTED, "text/plain", "")

        val bytes = reply.toByteArray(Charsets.UTF_8)
        return newFixedLengthResponse(
            Response.Status.OK, "application/json; charset=utf-8",
            ByteArrayInputStream(bytes), bytes.size.toLong(),
        )
    }

    private fun authorized(header: String?): Boolean {
        if (header == null) return false
        val expected = "Bearer $token".toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(header.trim().toByteArray(Charsets.UTF_8), expected)
    }

    private fun text(status: Response.Status, msg: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", msg)
}
