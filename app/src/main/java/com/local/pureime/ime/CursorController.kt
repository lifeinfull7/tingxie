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

    private var selectionAnchor: Int = -1
    private var selectionFocus: Int = -1

    fun resetAnchor() {
        selectionAnchor = -1
        selectionFocus = -1
    }

    fun captureAnchor(ic: InputConnection?) {
        val et = extractText(ic)
        if (et != null && et.text != null && et.selectionStart >= 0) {
            val len = et.text.length
            val start = et.selectionStart.coerceIn(0, len)
            val end = et.selectionEnd.coerceIn(0, len)
            selectionAnchor = start
            selectionFocus = end
        } else {
            selectionAnchor = -1
            selectionFocus = -1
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
            val start = et.selectionStart.coerceIn(0, len)
            val end = et.selectionEnd.coerceIn(0, len)
            val selLen = kotlin.math.abs(end - start)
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

    fun moveVertical(ic: InputConnection?, down: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val keyCode = if (down) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        if (!selectMode) {
            dispatchKey(ic, keyCode, 0)
            return
        }

        // 选择模式下先记录起点锚点，发送完整 SHIFT_LEFT+方向键；若宿主未响应则按换行符精准扩展选区
        val beforeEt = extractText(ic)
        if (beforeEt != null && beforeEt.text != null) {
            val len = beforeEt.text.length
            if (selectionAnchor < 0 || selectionAnchor > len) {
                selectionAnchor = beforeEt.selectionStart.coerceIn(0, len)
            }
            val beforeFocus = resolveCurrentFocus(beforeEt, len)
            dispatchShiftedKey(ic, keyCode, 1)
            val afterEt = extractText(ic)
            if (afterEt != null && afterEt.text != null) {
                val afterLen = afterEt.text.length
                val s = afterEt.selectionStart.coerceIn(0, afterLen)
                val e = afterEt.selectionEnd.coerceIn(0, afterLen)
                if (s != e) {
                    selectionFocus = if (s == selectionAnchor) e else s
                    return
                }
                // 部分宿主会把光标移动但清掉选区，直接以锚点到新光标重新建立选区
                if (e != beforeFocus) {
                    applySelection(ic, afterEt, e, selectMode = true)
                    return
                }
                // 兜底：按换行符上下跳一行并选中
                val fallbackTarget = computeVerticalFallbackTarget(afterEt.text.toString(), beforeFocus, down)
                if (fallbackTarget != beforeFocus) {
                    applySelection(ic, afterEt, fallbackTarget, selectMode = true)
                }
            }
            return
        }

        dispatchShiftedKey(ic, keyCode, 1)
    }

    private fun computeVerticalFallbackTarget(text: String, pos: Int, down: Boolean): Int {
        val len = text.length
        if (len == 0) return 0
        val p = pos.coerceIn(0, len)
        val curLineStart = text.lastIndexOf('\n', (p - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val col = p - curLineStart
        if (down) {
            val curLineEnd = text.indexOf('\n', p)
            if (curLineEnd < 0) return len
            val nextLineStart = curLineEnd + 1
            val nextLineEnd = text.indexOf('\n', nextLineStart).let { if (it < 0) len else it }
            return minOf(nextLineStart + col, nextLineEnd)
        } else {
            if (curLineStart == 0) return 0
            val prevLineEnd = curLineStart - 1
            val prevLineStart = text.lastIndexOf('\n', (prevLineEnd - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
            return minOf(prevLineStart + col, prevLineEnd)
        }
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
        val et = extractText(ic)
        if (et != null && et.text != null) {
            val len = et.text.length
            val endPos = maxOf(et.selectionStart, et.selectionEnd).coerceIn(0, len)
            ic.setSelection(endPos, endPos)
            selectionAnchor = endPos
            selectionFocus = endPos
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
        if (selectMode) {
            if (selectionAnchor < 0 || selectionAnchor > len) {
                selectionAnchor = et.selectionStart.coerceIn(0, len)
            }
            selectionFocus = safeTarget
            ic.setSelection(selectionAnchor, safeTarget)
        } else {
            selectionAnchor = safeTarget
            selectionFocus = safeTarget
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
