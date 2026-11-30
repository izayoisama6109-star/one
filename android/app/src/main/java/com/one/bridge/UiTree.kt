package com.one.bridge

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.ConcurrentHashMap

/**
 * 把畫面上的無障礙節點樹轉成精簡文字，類似 Chrome 版 Claude 的 read_page：
 *
 *   ## window: Chrome (application, com.android.chrome)
 *   [e3] EditText "搜尋或輸入網址" @(288,96 520x56) [click,edit,focused] id=url_bar
 *     [e4] Button "分頁" @(620,96 48x48) [click]
 *
 * 每個元素有 ref（e1, e2…），Claude 可以用 ref 點擊或輸入，比座標更穩定。
 * 座標與尺寸都換算成截圖座標。ref 在下一次 read_screen 時重新編號。
 */
class UiTree(private val svc: BridgeService) {

    class Ref(val node: AccessibilityNodeInfo, val bounds: Rect)

    private val refs = ConcurrentHashMap<String, Ref>()
    @Volatile
    private var counter = 0

    fun snapshot(interactiveOnly: Boolean, maxNodes: Int): String {
        refs.clear()
        counter = 0
        val sb = StringBuilder()
        var emitted = 0
        var truncated = false

        fun walk(n: AccessibilityNodeInfo, depth: Int, indent: Int) {
            if (emitted >= maxNodes) {
                truncated = true
                return
            }
            if (depth > 60 || !n.isVisibleToUser) return
            val interactive = isInteractive(n)
            val label = label(n, interactive)
            val emit = interactive || (!interactiveOnly && label.isNotEmpty())
            var childIndent = indent
            if (emit) {
                sb.append("  ".repeat(indent)).append(line(register(n), n, label)).append('\n')
                emitted++
                childIndent = indent + 1
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { walk(it, depth + 1, childIndent) }
            }
        }

        for ((window, root) in roots()) {
            val pkg = root.packageName?.toString()
            sb.append("## window: ").append(window?.title ?: pkg ?: "?")
                .append(" (").append(windowType(window)).append(", ").append(pkg).append(")\n")
            if (svc.guard.isBlocked(pkg)) {
                sb.append("  [hidden: app is on the user's block list]\n")
                continue
            }
            walk(root, 0, 0)
        }
        if (truncated) sb.append("… truncated at $maxNodes elements; use find or interactive_only=true\n")
        if (emitted == 0) sb.append("(no readable elements — the app may draw its own UI, e.g. a game or canvas; use screenshot)\n")
        return sb.toString()
    }

    /** 依文字、說明、提示或 resource id 搜尋元素（不分大小寫） */
    fun find(query: String, max: Int): String {
        val q = query.lowercase()
        val sb = StringBuilder()
        var found = 0

        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (found >= max || depth > 60 || !n.isVisibleToUser) return
            val hay = listOfNotNull(
                n.text?.toString(), n.contentDescription?.toString(),
                n.hintText?.toString(), n.viewIdResourceName,
            ).joinToString(" ").lowercase()
            if (hay.contains(q)) {
                sb.append(line(register(n), n, label(n, isInteractive(n)))).append('\n')
                found++
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }

        for ((_, root) in roots()) {
            if (svc.guard.isBlocked(root.packageName?.toString())) continue
            walk(root, 0)
        }
        return if (found == 0) "No element matches \"$query\"." else sb.toString()
    }

    fun resolve(ref: String): Ref {
        val r = refs[ref] ?: throw ToolError("Unknown ref \"$ref\". Call read_screen or find again; refs reset on each read.")
        r.node.refresh()
        r.node.getBoundsInScreen(r.bounds)
        return r
    }

    /** 點擊元素：優先用無障礙動作 ACTION_CLICK（不受遮擋影響），失敗時點擊中心座標 */
    fun click(ref: String): String {
        val r = resolve(ref)
        var cur: AccessibilityNodeInfo? = r.node
        var hops = 0
        while (cur != null && !cur.isClickable && hops < 6) {
            cur = cur.parent
            hops++
        }
        if (cur != null && cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return "Clicked $ref."
        }
        svc.tapReal(r.bounds.exactCenterX(), r.bounds.exactCenterY())
        return "Tapped the center of $ref."
    }

    fun longClick(ref: String): String {
        val r = resolve(ref)
        if (r.node.isLongClickable && r.node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
            return "Long-pressed $ref."
        }
        svc.tapReal(r.bounds.exactCenterX(), r.bounds.exactCenterY(), 700)
        return "Long-pressed the center of $ref."
    }

    /** 輸入文字：使用 ACTION_SET_TEXT，因此中文、emoji 都不受輸入法影響 */
    fun setText(ref: String?, text: String, append: Boolean, submit: Boolean): String {
        val node = if (ref != null) resolve(ref).node else svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null) throw ToolError("No focused input field. Tap a text field first or pass its ref.")
        if (!node.isEditable) throw ToolError("The target element is not an editable text field.")
        if (!node.isFocused) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val value = if (append) existing + text else text
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            throw ToolError("The app refused the text input.")
        }
        var msg = "Entered ${text.length} characters."
        if (submit) {
            val ok = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            msg += if (ok) " Submitted (IME enter)." else " Submit failed; try tapping the send/search button."
        }
        return msg
    }

    // ------------------------------------------------------------------ helpers

    private fun roots(): List<Pair<AccessibilityWindowInfo?, AccessibilityNodeInfo>> {
        val list = svc.windows
            .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .mapNotNull { w -> w.root?.let { w to it } }
        if (list.isNotEmpty()) return list
        return listOfNotNull(svc.rootInActiveWindow?.let { null as AccessibilityWindowInfo? to it })
    }

    private fun register(n: AccessibilityNodeInfo): String {
        val id = "e${++counter}"
        val rect = Rect().also { n.getBoundsInScreen(it) }
        refs[id] = Ref(n, rect)
        return id
    }

    private fun isInteractive(n: AccessibilityNodeInfo) =
        n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable

    private fun label(n: AccessibilityNodeInfo, interactive: Boolean): String {
        val own = (n.text ?: n.contentDescription ?: n.hintText)?.toString()?.trim().orEmpty()
        if (own.isNotEmpty() || !interactive) return clean(own)
        // 可點擊的容器本身沒有文字時，用子元素的文字當標籤
        val parts = ArrayList<String>()
        fun collect(c: AccessibilityNodeInfo, depth: Int) {
            if (depth > 3 || parts.size >= 3) return
            (c.text ?: c.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
            for (i in 0 until c.childCount) c.getChild(i)?.let { collect(it, depth + 1) }
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, 1) }
        return clean(parts.joinToString(" / "))
    }

    private fun clean(s: String): String {
        val one = s.replace(Regex("\\s+"), " ").replace("\"", "'")
        return if (one.length > 80) one.take(79) + "…" else one
    }

    private fun line(id: String, n: AccessibilityNodeInfo, label: String): String {
        val r = Rect().also { n.getBoundsInScreen(it) }
        val role = n.className?.toString()?.substringAfterLast('.') ?: "View"
        val flags = buildList {
            if (n.isClickable) add("click")
            if (n.isLongClickable) add("longclick")
            if (n.isEditable) add("edit")
            if (n.isScrollable) add("scroll")
            if (n.isCheckable) add(if (n.isChecked) "checked" else "unchecked")
            if (n.isFocused) add("focused")
            if (n.isSelected) add("selected")
            if (!n.isEnabled) add("disabled")
            if (n.isPassword) add("password")
        }
        val sb = StringBuilder("[").append(id).append("] ").append(role)
        if (label.isNotEmpty()) sb.append(" \"").append(label).append('"')
        sb.append(" @(").append(svc.toShot(r.centerX())).append(',').append(svc.toShot(r.centerY()))
            .append(' ').append(svc.toShot(r.width())).append('x').append(svc.toShot(r.height())).append(')')
        if (flags.isNotEmpty()) sb.append(" [").append(flags.joinToString(",")).append(']')
        n.viewIdResourceName?.substringAfter(":id/")?.let { sb.append(" id=").append(it) }
        return sb.toString()
    }

    private fun windowType(w: AccessibilityWindowInfo?) = when (w?.type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "divider"
        null -> "active"
        else -> "other"
    }
}
