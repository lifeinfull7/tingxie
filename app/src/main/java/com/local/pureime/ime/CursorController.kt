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
 * 精准光标控制器：
 * 1. 光标左右上下移动（支持选字模式扩展选区，完整兼容中文、英文与多字节 Emoji）
 * 2. 按词移动光标（基于 Locale.CHINA BreakIterator 识别中英文词边界）
 * 3. 一键移动到文本首尾（文首 / 文尾）
 * 4. 精确定位插入位置（读取实时上下文窗口 前文▎后文 + 滑轨逐字精调）
 */
object CursorController {

    private var selectionAnchor: Int = -1

    fun resetAnchor() {
        selectionAnchor = -1
    }

    fun captureAnchor(ic: InputConnection?) {
        val et = extractText(ic)
        if (et != null && et.selectionStart >= 0) {
            selectionAnchor = et.selectionStart
        } else {
            selectionAnchor = -1
        }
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
            val focus = end
            val beforeStart = maxOf(0, focus - 12)
            val afterEnd = minOf(len, focus + 12)
            val before = full.substring(beforeStart, focus).replace('\n', '↵')
            val after = full.substring(focus, afterEnd).replace('\n', '↵')
            return CursorSnapshot(before, after, focus, len, selLen)
        }

        // 部分自定义输入框不支持 ExtractedText 时，退回 getTextBefore/AfterCursor 保证照常预览
        val before = ic.getTextBeforeCursor(12, 0)?.toString().orEmpty().replace('\n', '↵')
        val after = ic.getTextAfterCursor(12, 0)?.toString().orEmpty().replace('\n', '↵')
        val sel = ic.getSelectedText(0)?.length ?: 0
        return CursorSnapshot(before, after, -1, -1, sel)
    }

    fun moveHorizontal(ic: InputConnection?, deltaChars: Int, selectMode: Boolean) {
        if (ic == null || deltaChars == 0) return
        val et = extractText(ic)
        if (et != null && et.text != null && et.selectionStart >= 0 && et.selectionEnd >= 0) {
            val text = et.text.toString()
            val len = text.length
            val curFocus = et.selectionEnd.coerceIn(0, len)
            val target = stepCodePoints(text, curFocus, deltaChars)
            applySelection(ic, et, target, selectMode)
            return
        }

        val keyCode = if (deltaChars < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        val steps = kotlin.math.abs(deltaChars)
        val meta = if (selectMode) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
        for (i in 0 until steps) {
            dispatchKey(ic, keyCode, meta)
        }
    }

    fun moveVertical(ic: InputConnection?, down: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val keyCode = if (down) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        val meta = if (selectMode) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
        dispatchKey(ic, keyCode, meta)
    }

    /**
     * 按词移动光标：支持中文分词边界、英文单词、数字串与标点跳过。
     */
    fun moveByWord(ic: InputConnection?, forward: Boolean, selectMode: Boolean) {
        if (ic == null) return
        val et = extractText(ic)
        if (et != null && et.text != null && et.selectionStart >= 0 && et.selectionEnd >= 0) {
            val text = et.text.toString()
            val len = text.length
            val curFocus = et.selectionEnd.coerceIn(0, len)
            val target = computeWordTarget(text, curFocus, forward)
            applySelection(ic, et, target, selectMode)
            return
        }

        // 兜底：当宿主 App 不返回 ExtractedText 时，用局部文本计算词步数或发送 Ctrl+方向键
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
            val meta = if (selectMode) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
            for (i in 0 until steps) {
                dispatchKey(ic, keyCode, meta)
            }
            return
        }

        val keyCode = if (forward) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
        val baseMeta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        val meta = if (selectMode) baseMeta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else baseMeta
        dispatchKey(ic, keyCode, meta)
    }

    /**
     * 移动到整个文本框首部或尾部。
     */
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

    /**
     * 精确定位到文本绝对索引（供滑轨或精调使用）。
     */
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
            ic.setSelection(selectionAnchor, safeTarget)
        } else {
            selectionAnchor = safeTarget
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
            // 如果跨过的是一段纯空白，继续跳到下一个实际词的末尾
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
            // 如果跨过的是一段纯空白，继续跳到前一个实际词的开头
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

    private fun dispatchKey(ic: InputConnection, keyCode: Int, metaState: Int) {
        val now = SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState))
    }
}
