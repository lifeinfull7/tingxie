package com.local.pureime.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * 全键盘手写式 2D 自由滑控光标画布：
 * 长按光标面板里的「长按滑控」小图块后覆盖整个键盘区，
 * 手指无需抬起即可在键盘任意区域上下左右自由滑动控制光标，
 * 同步渲染类手写笔迹轨迹与实时插入点预览。
 */
class CursorGesturePadView(context: Context) : View(context) {

    private val strokePath = Path()
    private var hasStroke = false
    private var fingerX = 0f
    private var fingerY = 0f

    private var bgColor = Color.parseColor("#EE141822")
    private var borderColor = Color.parseColor("#3B82F6")
    private var strokeColor = Color.parseColor("#60A5FA")
    private var guideTextColor = Color.parseColor("#93C5FD")
    private var previewBgColor = Color.parseColor("#202634")
    private var previewTextColor = Color.parseColor("#F3F4F6")

    private var previewText: String = "[就绪]  ▎"
    private var hintText: String = "全键盘手写式滑控 · 上下左右自由滑动移动光标 · 松手返回"

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(4.5f)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val previewBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val previewTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
    }
    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
    }
    private val previewRect = RectF()
    private val outerRect = RectF()

    fun applyColors(
        isLight: Boolean,
        overlayBgHex: String,
        accentHex: String,
        candidateBgHex: String,
        keyTextHex: String,
        hintHex: String
    ) {
        val base = Color.parseColor(overlayBgHex)
        bgColor = Color.argb(if (isLight) 244 else 240, Color.red(base), Color.green(base), Color.blue(base))
        val accent = Color.parseColor(accentHex)
        borderColor = accent
        strokeColor = Color.argb(215, Color.red(accent), Color.green(accent), Color.blue(accent))
        previewBgColor = Color.parseColor(candidateBgHex)
        previewTextColor = Color.parseColor(keyTextHex)
        guideTextColor = Color.parseColor(hintHex)
        invalidate()
    }

    fun updatePreview(text: String) {
        previewText = text
        invalidate()
    }

    fun updateHint(hint: String) {
        hintText = hint
        invalidate()
    }

    fun startStroke(x: Float, y: Float) {
        strokePath.reset()
        strokePath.moveTo(x, y)
        fingerX = x
        fingerY = y
        hasStroke = true
        invalidate()
    }

    fun moveStroke(x: Float, y: Float) {
        if (!hasStroke) {
            startStroke(x, y)
            return
        }
        val midX = (fingerX + x) * 0.5f
        val midY = (fingerY + y) * 0.5f
        strokePath.quadTo(fingerX, fingerY, midX, midY)
        fingerX = x
        fingerY = y
        invalidate()
    }

    fun clearStroke() {
        strokePath.reset()
        hasStroke = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. 全键盘半透明底板与高亮边框
        bgPaint.color = bgColor
        outerRect.set(dp(2f), dp(2f), w - dp(2f), h - dp(2f))
        canvas.drawRoundRect(outerRect, dp(8f), dp(8f), bgPaint)

        borderPaint.color = borderColor
        canvas.drawRoundRect(outerRect, dp(8f), dp(8f), borderPaint)

        // 2. 顶部实时插入点预览条
        previewBoxPaint.color = previewBgColor
        previewRect.set(dp(8f), dp(8f), w - dp(8f), dp(34f))
        canvas.drawRoundRect(previewRect, dp(6f), dp(6f), previewBoxPaint)

        previewTextPaint.color = previewTextColor
        val trimmedPreview = if (previewText.length > 34) previewText.take(34) + "…" else previewText
        canvas.drawText(trimmedPreview, w * 0.5f, dp(25f), previewTextPaint)

        // 3. 中央引导提示
        hintTextPaint.color = guideTextColor
        canvas.drawText(hintText, w * 0.5f, h - dp(12f), hintTextPaint)

        // 4. 手写风格平滑滑控笔迹与触点圆
        if (hasStroke) {
            strokePaint.color = strokeColor
            canvas.drawPath(strokePath, strokePaint)
            dotPaint.color = borderColor
            canvas.drawCircle(fingerX, fingerY, dp(7f), dotPaint)
        }
    }
}
