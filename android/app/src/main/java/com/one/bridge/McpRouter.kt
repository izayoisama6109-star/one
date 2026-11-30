package com.one.bridge

import org.json.JSONArray
import org.json.JSONObject

/**
 * 最小可用的 MCP（Model Context Protocol）伺服器邏輯：JSON-RPC 2.0，
 * 支援 initialize / ping / tools/list / tools/call。與傳輸層無關，
 * 本機 HTTP 與中繼 WebSocket 都把訊息丟進 handle()。
 */
class McpRouter(private val tools: ToolRegistry) {

    companion object {
        val SUPPORTED_VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
        const val SERVER_VERSION = "0.1.0"

        const val INSTRUCTIONS =
            "You are controlling the user's real Android phone through One Bridge.\n" +
                "- Look before you act: call screenshot or read_screen first. read_screen gives element refs " +
                "(e1, e2, ...); prefer ref-based tap/type_text over raw coordinates.\n" +
                "- Coordinates are in screenshot pixels (see device_info), not device pixels.\n" +
                "- Verify after each meaningful action (pass screenshot_after=true to save a round trip).\n" +
                "- Use open_app / open_url to navigate; press_key back/home to move around.\n" +
                "- To watch something change over time use record_frames; for a full MP4 use start_recording " +
                "and stop_recording (the owner must approve recording on the phone).\n" +
                "- The owner can pause you at any time and some apps are blocked; if a tool says so, stop and " +
                "tell the user. Never enter passwords or payment details, and never confirm purchases, " +
                "transfers, deletions or messages to other people without the user's explicit confirmation in chat."
    }

    /** 處理一則 JSON-RPC 訊息；通知（沒有 id）回傳 null */
    fun handle(msg: JSONObject): JSONObject? {
        if (!msg.has("id")) return null // notifications/initialized 等通知不需回覆
        val id = msg.get("id")
        val params = msg.optJSONObject("params") ?: JSONObject()
        return try {
            val result = when (val method = msg.optString("method")) {
                "initialize" -> initialize(params)
                "ping" -> JSONObject()
                "tools/list" -> JSONObject().put("tools", tools.listJson())
                "tools/call" -> {
                    val name = params.optString("name")
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    tools.call(name, args).toJson()
                }
                else -> return error(id, -32601, "Method not found: $method")
            }
            JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
        } catch (e: Exception) {
            error(id, -32603, "Internal error: ${e.message}")
        }
    }

    /** 處理原始字串，回傳要送回的 JSON 字串；null 代表不需回覆（HTTP 202） */
    fun handleRaw(body: String): String? {
        val trimmed = body.trim()
        return try {
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                val out = JSONArray()
                for (i in 0 until arr.length()) handle(arr.getJSONObject(i))?.let { out.put(it) }
                if (out.length() == 0) null else out.toString()
            } else {
                handle(JSONObject(trimmed))?.toString()
            }
        } catch (e: Exception) {
            error(JSONObject.NULL, -32700, "Parse error").toString()
        }
    }

    private fun initialize(params: JSONObject): JSONObject {
        val requested = params.optString("protocolVersion")
        val version = if (requested in SUPPORTED_VERSIONS) requested else SUPPORTED_VERSIONS.first()
        return JSONObject()
            .put("protocolVersion", version)
            .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
            .put("serverInfo", JSONObject().put("name", "one-bridge").put("version", SERVER_VERSION))
            .put("instructions", INSTRUCTIONS)
    }

    private fun error(id: Any, code: Int, message: String): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
}
