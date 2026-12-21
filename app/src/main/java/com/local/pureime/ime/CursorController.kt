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
 * 精准光标控制器 (v1.0.15)：
 * - 独立维护 selectionAnchor 与 selectionFocus，彻底修复 Android 标准化选区后向左扩选卡死 1 字的 Bug
 * - 垂直方向与无 ExtractedText 的 App（如浏览器/WebView）统一用显式 KEYCODE_SHIFT_LEFT 包裹方向键，
 *   点「选择」后移动任意方向光标即可稳定自动选字
 */
object CursorController {

    private var selectionAnchor: Int = -1
    private var selectionFocus: Int = -1

    fun resetAnchor() {
        selectionAnchor = -1
        selectionFocus = -1
    }

    fun beginSelection(ic: InputConnection?) {
        val et = extractText(ic)
        if (et != null && et.text != null) {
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

    fun collapseSelection(ic: InputConnection?) {
        val et = extractText(ic)
        if (et != null && et.text != null) {
            val len = et.text.length
            val target = if (selectionFocus in 0..len) selectionFocus else et.selectionEnd.coerceIn(0, len)
            ic?.setSelection(target, target)
        }
        resetAnchor()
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
            val focus = if (selectionFocus in 0..len && selLen > 0) selectionFocus else end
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

    private fun resolveFocus(et: ExtractedText, len: Int, selectMode: Boolean): Int {
        val start = et.selectionStart.coerceIn(0, len)
        val end = et.selectionEnd.coerceIn(0, len)
        if (!selectMode) return end
        if (selectionAnchor < 0 || selectionAnchor > len) {
            selectionAnchor = start
            selectionFocus = end
            return end
        }
        if (selectionFocus in 0..len) {
            // 如果当前外部选区与我们追踪的焦点区间一致，优先沿用内部 focus（防止 start<end 标准化导致向左卡住）
            val minExp = minOf(selectionAnchor, selectionFocus)
            val maxExp = maxOf(selectionAnchor, selectionFocus)
            val minCur = minOf(start, end)
            val maxCur = maxOf(start, end)
            if (minExp == minCur && maxExp == maxCur) {
                return selectionFocus
            }
        }
        selectionFocus = if (start == selectionAnchor) end else start
        return selectionFocus
    }

    fun moveHorizontal(ic: InputConnection?, deltaChars: Int, selectMode: Boolean) {
        if (ic == null || deltaChars == 0) return
        val et = extractText(ic)
        if (et != null && et.text != null && et.selectionStart >= 0 && et.selectionEnd >= 0) {
            val text = et.text.toString()
            val len = text.length
            val curFocus = resolveFocus(et, len, selectMode)
            val target = stepCodePoints(text, curFocus, deltaChars)
            applySelection(ic, et, target, selectMode)
            return
        }

        val keyCode = if (deltaChars < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        val steps = kotlin.math.abs(deltaChars)
        dispatchDirectionalWithOptionalShift(ic, keyCode, steps, selectMode, extraMeta = 0)
    }

    fun moveVertical(ic: InputConnection?, down: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val keyCode = if (down) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        dispatchDirectionalWithOptionalShift(ic, keyCode, 1, selectMode, extraMeta = 0)

        // 垂直移动后同步最新焦点位置，保证接着按左右键仍顺滑扩选
        if (selectMode) {
            val et = extractText(ic)
            if (et != null && et.text != null) {
                val len = et.text.length
                val start = et.selectionStart.coerceIn(0, len)
                val end = et.selectionEnd.coerceIn(0, len)
                if (selectionAnchor < 0 || selectionAnchor > len) {
                    selectionAnchor = start
                    selectionFocus = end
                } else {
                    selectionFocus = if (start == selectionAnchor) end else start
                }
            }
        }
    }

    fun moveByWord(ic: InputConnection?, forward: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val et = extractText(ic)
        if (et != null && et.text != null && et.selectionStart >= 0 && et.selectionEnd >= 0) {
            val text = et.text.toString()
            val len = text.length
            val curFocus = resolveFocus(et, len, selectMode)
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
            dispatchDirectionalWithOptionalShift(ic, keyCode, steps, selectMode, extraMeta = 0)
            return
        }

        val keyCode = if (forward) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        dispatchDirectionalWithOptionalShift(
            ic, keyCode, 1, selectMode, extraMeta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        )
    }

    fun moveToEdge(ic: InputConnection?, toEnd: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val et = extractText(ic)
        if (et != null && et.text != null) {
            val len = et.text.length
            if (selectMode && (selectionAnchor < 0 || selectionAnchor > len)) {
                selectionAnchor = et.selectionStart.coerceIn(0, len)
            }
            val target = if (toEnd) len else 0
            applySelection(ic, et, target, selectMode)
            return
        }
        val keyCode = if (toEnd) KeyEvent.KEYCODE_MOVE_END else KeyEvent.KEYCODE_MOVE_HOME
        dispatchDirectionalWithOptionalShift(
            ic, keyCode, 1, selectMode, extraMeta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        )
    }

    fun setExactPosition(ic: InputConnection?, targetIndex: Int, selectMode: Boolean) {
        if (ic == null) return
        val et = extractText(ic) ?: return
        val len = et.text?.length ?: return
        val clamped = targetIndex.coerceIn(0, len)
        applySelection(ic, et, clamped, selectMode)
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

    private fun dispatchDirectionalWithOptionalShift(
        ic: InputConnection,
        keyCode: Int,
        steps: Int,
        selectMode: Boolean,
        extraMeta: Int
    ) {
        val now = SystemClock.uptimeMillis()
        val shiftMeta = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (selectMode) {
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, shiftMeta))
        }
        val meta = if (selectMode) (extraMeta or shiftMeta) else extraMeta
        for (i in 0 until steps) {
            val t = SystemClock.uptimeMillis()
            ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
            ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0, meta))
        }
        if (selectMode) {
            val t2 = SystemClock.uptimeMillis()
            ic.sendKeyEvent(KeyEvent(t2, t2, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0))
        }
    }
}
