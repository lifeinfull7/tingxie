package com.local.pureime.ime

import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import java.text.BreakIterator
import java.util.Locale

data class CursorSnapshot(
    val beforeSnippet: String,
    val afterSnippet: String,
    val cursorPos: Int,
    val totalLen: Int,
    val selectedLen: Int
)

/**
 * 精准光标控制器（v1.0.15 强化选区稳定性）：
 * 1. 同时追踪 selectionAnchor 与 selectionFocus，彻底修复向左选择时选区回弹失灵的问题
 * 2. 上下移动选区时发送完整 SHIFT 按下/抬起事件，并在宿主支持 ExtractedText 时精准维护锚点选区
 * 3. 支持按词移动、一键文首/文尾与手写式 2D 滑控
 */
object CursorController {

    private const val LOCAL_PENDING_WINDOW_MS = 220L
    private const val CUT_FALLBACK_WINDOW_MS = 450L

    private var selectionAnchor: Int = -1
    private var selectionFocus: Int = -1
    private var lastKnownSelStart: Int = -1
    private var lastKnownSelEnd: Int = -1
    private var pendingVerticalSelect: Boolean = false
    private var hasLocalSelectionPending: Boolean = false
    private var lastSelectionSentAtMs: Long = 0L

    fun resetAnchor() {
        selectionAnchor = -1
        selectionFocus = -1
        lastKnownSelStart = -1
        lastKnownSelEnd = -1
        pendingVerticalSelect = false
        hasLocalSelectionPending = false
        lastSelectionSentAtMs = 0L
    }

    fun hasPendingSelection(): Boolean {
        return hasLocalSelectionPending &&
            selectionAnchor >= 0 &&
            selectionFocus >= 0 &&
            selectionAnchor != selectionFocus &&
            (SystemClock.uptimeMillis() - lastSelectionSentAtMs) <= CUT_FALLBACK_WINDOW_MS
    }

    fun resolveSelectionBounds(textLen: Int, etStart: Int, etEnd: Int): Pair<Int, Int>? {
        if (textLen <= 0) return null
        if (hasLocalSelectionPending &&
            selectionAnchor in 0..textLen &&
            selectionFocus in 0..textLen &&
            selectionAnchor != selectionFocus &&
            (SystemClock.uptimeMillis() - lastSelectionSentAtMs) <= CUT_FALLBACK_WINDOW_MS
        ) {
            val a = minOf(selectionAnchor, selectionFocus)
            val b = maxOf(selectionAnchor, selectionFocus)
            if (a < b) return a to b
        }
        if (etStart in 0..textLen && etEnd in 0..textLen && etStart != etEnd) {
            return minOf(etStart, etEnd) to maxOf(etStart, etEnd)
        }
        return null
    }

    fun captureAnchor(ic: InputConnection?) {
        captureAnchorAndCheckSelection(ic)
    }

    /**
     * 单次 IPC 同时记录选区锚点并返回当前是否已有非空选区，避免点「选择」时重复调用 getExtractedText。
     */
    fun captureAnchorAndCheckSelection(ic: InputConnection?): Boolean {
        pendingVerticalSelect = false
        hasLocalSelectionPending = false
        val et = extractText(ic)
        if (et != null && et.text != null && et.selectionStart >= 0 && et.selectionEnd >= 0) {
            val len = et.text.length
            val start = et.selectionStart.coerceIn(0, len)
            val end = et.selectionEnd.coerceIn(0, len)
            selectionAnchor = start
            selectionFocus = end
            lastKnownSelStart = start
            lastKnownSelEnd = end
            return start != end
        } else if (lastKnownSelStart >= 0 && lastKnownSelEnd >= 0) {
            selectionAnchor = lastKnownSelStart
            selectionFocus = lastKnownSelEnd
            return lastKnownSelStart != lastKnownSelEnd
        } else {
            selectionAnchor = -1
            selectionFocus = -1
            return false
        }
    }

    /**
     * 在宿主 EditText 异步处理完按键/setSelection 并回调 onUpdateSelection 后同步焦点与选区。
     * 返回 true 表示此次宿主选区已被采纳，false 表示为刚发指令前的过期回包已忽略。
     */
    fun onHostSelectionUpdated(
        ic: InputConnection?,
        newSelStart: Int,
        newSelEnd: Int,
        selectMode: Boolean
    ): Boolean {
        if (newSelStart < 0 || newSelEnd < 0) return false
        val now = SystemClock.uptimeMillis()
        val hostMin = minOf(newSelStart, newSelEnd)
        val hostMax = maxOf(newSelStart, newSelEnd)

        if (hasLocalSelectionPending &&
            selectionAnchor >= 0 &&
            selectionFocus >= 0 &&
            (now - lastSelectionSentAtMs) <= LOCAL_PENDING_WINDOW_MS
        ) {
            val expMin = minOf(selectionAnchor, selectionFocus)
            val expMax = maxOf(selectionAnchor, selectionFocus)
            if (hostMin == expMin && hostMax == expMax) {
                hasLocalSelectionPending = false
                pendingVerticalSelect = false
                lastKnownSelStart = hostMin
                lastKnownSelEnd = hostMax
                return true
            }
            if (hostMin == hostMax && selectionAnchor != selectionFocus && !pendingVerticalSelect) {
                // 忽略刚发出选区指令前尚未刷新的旧折叠回包，防止选区闪断或回跳
                return false
            }
            if (hostMin != hostMax && (hostMin == selectionAnchor || hostMax == selectionAnchor)) {
                // 连续微移过程中的中间帧回包，保留本地最新焦点等待最终确认
                return false
            }
        }

        lastKnownSelStart = hostMin
        lastKnownSelEnd = hostMax

        if (!selectMode) {
            pendingVerticalSelect = false
            hasLocalSelectionPending = false
            selectionAnchor = hostMin
            selectionFocus = hostMax
            return true
        }
        if (hostMin != hostMax) {
            pendingVerticalSelect = false
            hasLocalSelectionPending = false
            if (selectionAnchor < 0) {
                selectionAnchor = hostMin
                selectionFocus = hostMax
            } else {
                selectionFocus = when {
                    hostMin == selectionAnchor -> hostMax
                    hostMax == selectionAnchor -> hostMin
                    else -> {
                        selectionAnchor = hostMin
                        hostMax
                    }
                }
            }
            return true
        }
        // 选区被宿主意外收起但光标确实上下移动了 1 视觉行：按锚点恢复选区（严格按 min/max 下发）
        if (pendingVerticalSelect && selectionAnchor >= 0 && hostMax != selectionAnchor) {
            pendingVerticalSelect = false
            selectionFocus = hostMax
            hasLocalSelectionPending = true
            lastSelectionSentAtMs = now
            ic?.setSelection(minOf(selectionAnchor, hostMax), maxOf(selectionAnchor, hostMax))
            return true
        } else {
            pendingVerticalSelect = false
            hasLocalSelectionPending = false
            selectionFocus = hostMax
            return true
        }
    }

    fun hasActiveSelection(ic: InputConnection?): Boolean {
        if (ic == null) return false
        val sel = try {
            ic.getSelectedText(0)
        } catch (_: Exception) {
            null
        }
        if (!sel.isNullOrEmpty()) return true
        val et = extractText(ic)
        return et != null && et.selectionStart >= 0 && et.selectionEnd >= 0 && et.selectionStart != et.selectionEnd
    }

    private fun extractText(ic: InputConnection?): ExtractedText? {
        if (ic == null) return null
        return try {
            ic.getExtractedText(ExtractedTextRequest(), 0)
        } catch (_: Exception) {
            null
        }
    }

    fun readSnapshot(ic: InputConnection?): CursorSnapshot {
        if (ic == null) return CursorSnapshot("", "", 0, 0, 0)
        val et = extractText(ic)
        if (et != null && et.text != null) {
            val full = et.text.toString()
            val len = full.length
            val bounds = resolveSelectionBounds(len, et.selectionStart, et.selectionEnd)
            val selLen = if (bounds != null) bounds.second - bounds.first else 0
            val focus = resolveCurrentFocus(et, len)
            val beforeStart = maxOf(0, focus - 12)
            val afterEnd = minOf(len, focus + 12)
            val before = full.substring(beforeStart, focus).replace('\n', '↵')
            val after = full.substring(focus, afterEnd).replace('\n', '↵')
            return CursorSnapshot(before, after, focus, len, selLen)
        }

        val before = ic.getTextBeforeCursor(12, 0)?.toString().orEmpty().replace('\n', '↵')
        val after = ic.getTextAfterCursor(12, 0)?.toString().orEmpty().replace('\n', '↵')
        val sel = ic.getSelectedText(0)?.length ?: 0
        return CursorSnapshot(before, after, -1, -1, sel)
    }

    /**
     * 正确还原“正在移动的那一端”：
     * 即使宿主 EditText 将 setSelection(anchor, target) 规范化为 (min, max)，
     * 也能通过对比 selectionAnchor 精准找到实际活动端，向左/向右连续选字绝不失灵。
     */
    private fun resolveCurrentFocus(et: ExtractedText, len: Int): Int {
        if (hasLocalSelectionPending &&
            selectionAnchor in 0..len &&
            selectionFocus in 0..len &&
            (SystemClock.uptimeMillis() - lastSelectionSentAtMs) <= LOCAL_PENDING_WINDOW_MS
        ) {
            return selectionFocus
        }
        val s = et.selectionStart.coerceIn(0, len)
        val e = et.selectionEnd.coerceIn(0, len)
        if (s == e) return e
        if (selectionAnchor in 0..len) {
            if (s == selectionAnchor) return e
            if (e == selectionAnchor) return s
        }
        if (selectionFocus in 0..len && (selectionFocus == s || selectionFocus == e)) {
            return selectionFocus
        }
        return e
    }

    fun moveHorizontal(ic: InputConnection?, deltaChars: Int, selectMode: Boolean) {
        if (ic == null || deltaChars == 0) return
        val et = extractText(ic)
        if (et != null && et.text != null && et.selectionStart >= 0 && et.selectionEnd >= 0) {
            val text = et.text.toString()
            val len = text.length
            val curFocus = resolveCurrentFocus(et, len)
            val target = stepCodePoints(text, curFocus, deltaChars)
            applySelection(ic, et, target, selectMode)
            return
        }

        val keyCode = if (deltaChars < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        val steps = kotlin.math.abs(deltaChars)
        if (selectMode) {
            dispatchShiftedKey(ic, keyCode, steps)
        } else {
            for (i in 0 until steps) {
                dispatchKey(ic, keyCode, 0)
            }
        }
    }

    /**
     * 严格逐视觉行上下移动/选字：
     * 直接发送单次原生 DPAD_UP / DPAD_DOWN（选择模式附带 SHIFT_LEFT），
     * 彻底移除会导致跨段连跳 3~5 行的同步 IPC 竞态回退逻辑，由宿主 Layout 精确按单行步进。
     */
    fun moveVertical(ic: InputConnection?, down: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val keyCode = if (down) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        if (!selectMode) {
            pendingVerticalSelect = false
            hasLocalSelectionPending = false
            dispatchKey(ic, keyCode, 0)
            return
        }

        if (selectionAnchor < 0) {
            captureAnchor(ic)
        }
        hasLocalSelectionPending = false
        pendingVerticalSelect = true
        dispatchShiftedKey(ic, keyCode, 1)
    }

    fun moveByWord(ic: InputConnection?, forward: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val et = extractText(ic)
        if (et != null && et.text != null && et.selectionStart >= 0 && et.selectionEnd >= 0) {
            val text = et.text.toString()
            val len = text.length
            val curFocus = resolveCurrentFocus(et, len)
            val target = computeWordTarget(text, curFocus, forward)
            applySelection(ic, et, target, selectMode)
            return
        }

        val sample = if (forward) {
            ic.getTextAfterCursor(40, 0)?.toString().orEmpty()
        } else {
            ic.getTextBeforeCursor(40, 0)?.toString().orEmpty()
        }
        if (sample.isNotEmpty()) {
            val steps = if (forward) {
                val t = computeWordTarget(sample, 0, true)
                countCodePoints(sample, 0, t).coerceAtLeast(1)
            } else {
                val t = computeWordTarget(sample, sample.length, false)
                countCodePoints(sample, t, sample.length).coerceAtLeast(1)
            }
            val keyCode = if (forward) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            if (selectMode) {
                dispatchShiftedKey(ic, keyCode, steps)
            } else {
                for (i in 0 until steps) dispatchKey(ic, keyCode, 0)
            }
            return
        }

        val keyCode = if (forward) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        val baseMeta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        val meta = if (selectMode) baseMeta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else baseMeta
        dispatchKey(ic, keyCode, meta)
    }

    fun moveToEdge(ic: InputConnection?, toEnd: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val et = extractText(ic)
        if (et != null && et.text != null) {
            val target = if (toEnd) et.text.length else 0
            applySelection(ic, et, target, selectMode)
            return
        }
        val keyCode = if (toEnd) KeyEvent.KEYCODE_MOVE_END else KeyEvent.KEYCODE_MOVE_HOME
        val baseMeta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        val meta = if (selectMode) baseMeta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else baseMeta
        dispatchKey(ic, keyCode, meta)
    }

    fun collapseSelection(ic: InputConnection?) {
        if (ic == null) return
        pendingVerticalSelect = false
        hasLocalSelectionPending = false
        val et = extractText(ic)
        if (et != null && et.text != null) {
            val len = et.text.length
            val endPos = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, len)
            ic.setSelection(endPos, endPos)
            selectionAnchor = endPos
            selectionFocus = endPos
            lastKnownSelStart = endPos
            lastKnownSelEnd = endPos
        } else {
            if (hasActiveSelection(ic)) {
                dispatchKey(ic, KeyEvent.KEYCODE_DPAD_RIGHT, 0)
            }
            resetAnchor()
        }
    }

    private fun applySelection(ic: InputConnection, et: ExtractedText, target: Int, selectMode: Boolean) {
        val len = et.text?.length ?: 0
        val safeTarget = target.coerceIn(0, len)
        val now = SystemClock.uptimeMillis()
        pendingVerticalSelect = false
        if (selectMode) {
            if (selectionAnchor < 0 || selectionAnchor > len) {
                selectionAnchor = et.selectionStart.coerceIn(0, len)
            }
            selectionFocus = safeTarget
            hasLocalSelectionPending = true
            lastSelectionSentAtMs = now
            // 严格按 min <= max 下发，避免反向选字时部分输入框/WebView 异常收起或忽略选区
            ic.setSelection(minOf(selectionAnchor, safeTarget), maxOf(selectionAnchor, safeTarget))
        } else {
            selectionAnchor = safeTarget
            selectionFocus = safeTarget
            hasLocalSelectionPending = true
            lastSelectionSentAtMs = now
            ic.setSelection(safeTarget, safeTarget)
        }
    }

    private fun computeWordTarget(text: String, pos: Int, forward: Boolean): Int {
        val len = text.length
        if (len == 0) return 0
        val safePos = pos.coerceIn(0, len)
        val it = BreakIterator.getWordInstance(Locale.CHINA)
        it.setText(text)

        if (forward) {
            if (safePos >= len) return len
            var next = it.following(safePos)
            if (next == BreakIterator.DONE) return len
            while (next < len && text.substring(safePos, next).isBlank()) {
                val further = it.following(next)
                if (further == BreakIterator.DONE) break
                next = further
            }
            return next.coerceIn(0, len)
        } else {
            if (safePos <= 0) return 0
            var prev = it.preceding(safePos)
            if (prev == BreakIterator.DONE) return 0
            while (prev > 0 && text.substring(prev, safePos).isBlank()) {
                val earlier = it.preceding(prev)
                if (earlier == BreakIterator.DONE) break
                prev = earlier
            }
            return prev.coerceIn(0, len)
        }
    }

    private fun stepCodePoints(text: String, startIndex: Int, delta: Int): Int {
        var idx = startIndex.coerceIn(0, text.length)
        return try {
            val steps = kotlin.math.abs(delta)
            val dir = if (delta > 0) 1 else -1
            for (i in 0 until steps) {
                if (dir > 0 && idx >= text.length) break
                if (dir < 0 && idx <= 0) break
                idx = Character.offsetByCodePoints(text, idx, dir)
            }
            idx
        } catch (_: Exception) {
            (startIndex + delta).coerceIn(0, text.length)
        }
    }

    private fun countCodePoints(text: String, start: Int, end: Int): Int {
        val s = start.coerceIn(0, text.length)
        val e = end.coerceIn(s, text.length)
        return try {
            Character.codePointCount(text, s, e)
        } catch (_: Exception) {
            e - s
        }
    }

    private fun dispatchShiftedKey(ic: InputConnection, keyCode: Int, repeatCount: Int) {
        val now = SystemClock.uptimeMillis()
        val shiftMeta = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, shiftMeta))
        for (i in 0 until repeatCount) {
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, shiftMeta))
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, shiftMeta))
        }
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0))
    }

    private fun dispatchKey(ic: InputConnection, keyCode: Int, metaState: Int) {
        val now = SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState))
    }
}
