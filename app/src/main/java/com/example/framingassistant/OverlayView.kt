package com.example.framingassistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Lightweight Canvas HUD drawn above the PreviewView. All Paints are pre-allocated; onDraw
 * only reads the latest immutable GuidanceState (set from the analysis thread).
 * It has exactly the same size as the PreviewView, so state coordinates are plain view pixels.
 */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var onViewSized: ((Int, Int) -> Unit)? = null
    var onSubjectTap: ((Float, Float) -> Unit)? = null

    @Volatile private var state = GuidanceState()

    private val YELLOW = Color.parseColor("#FFD60A")
    private val GREEN = Color.parseColor("#30D158")
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255); strokeWidth = dp(1f); style = Paint.Style.STROKE
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(160, 255, 255, 255) }
    private val candidatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 255, 255, 255); strokeWidth = dp(1.5f); style = Paint.Style.STROKE
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(3f); style = Paint.Style.STROKE }
    private val reticle = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(3f); style = Paint.Style.STROKE }
    private val reticleDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(4f); strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
    }
    private val hudBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
    private val hudText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = sp(22f); isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val hudSub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF9F0A"); textSize = sp(15f); textAlign = Paint.Align.CENTER
    }
    private val debugText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255); textSize = sp(11f); textAlign = Paint.Align.CENTER
    }
    private val barBg = Paint().apply { color = Color.argb(120, 255, 255, 255) }
    private val barFg = Paint().apply { color = GREEN }
    private val tmp = RectF()

    /** Thread-safe: may be called from the analysis thread. */
    fun update(s: GuidanceState) { state = s; postInvalidateOnAnimation() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { onViewSized?.invoke(w, h) }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> { performClick(); onSubjectTap?.invoke(e.x, e.y); return true }
        }
        return super.onTouchEvent(e)
    }
    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onDraw(canvas: Canvas) {
        val s = state
        val w = width.toFloat(); val h = height.toFloat()

        // Rule-of-thirds grid + intersections
        for (i in 1..2) {
            canvas.drawLine(w * i / 3f, 0f, w * i / 3f, h, grid)
            canvas.drawLine(0f, h * i / 3f, w, h * i / 3f, grid)
            for (j in 1..2) canvas.drawCircle(w * i / 3f, h * j / 3f, dp(4f), dot)
        }

        val color = if (s.isOptimal) GREEN else YELLOW

        if (s.phase == Phase.SEARCHING) {
            for (i in s.candidates.indices) canvas.drawRect(s.candidates[i], candidatePaint)   // tap targets
        } else {
            s.subjectBox?.let { boxPaint.color = color; canvas.drawRect(it, boxPaint) }

            val c = s.subjectCenter; val t = s.targetPoint
            if (c != null && t != null) {
                reticle.color = color; reticleDot.color = color
                canvas.drawCircle(t.x, t.y, dp(16f), reticle)           // target reticle
                canvas.drawCircle(t.x, t.y, dp(3f), reticleDot)
                canvas.drawCircle(c.x, c.y, dp(3f), reticleDot)         // subject centre

                val dx = t.x - c.x; val dy = t.y - c.y
                val len = hypot(dx, dy)
                if (!s.isOptimal && len > dp(24f)) {
                    // Arrow: where the SUBJECT must move inside the frame (stops at reticle edge)
                    arrow.color = color
                    val ang = atan2(dy, dx)
                    val ex = t.x - cos(ang) * dp(18f); val ey = t.y - sin(ang) * dp(18f)
                    canvas.drawLine(c.x, c.y, ex, ey, arrow)
                    val head = dp(14f); val spread = 0.5f
                    canvas.drawLine(ex, ey, ex - head * cos(ang - spread), ey - head * sin(ang - spread), arrow)
                    canvas.drawLine(ex, ey, ex - head * cos(ang + spread), ey - head * sin(ang + spread), arrow)
                }
            }
        }

        // HUD (top)
        val hudTop = dp(40f); val hudH = if (s.secondaryMessage != null) dp(76f) else dp(52f)
        tmp.set(dp(16f), hudTop, w - dp(16f), hudTop + hudH)
        canvas.drawRoundRect(tmp, dp(14f), dp(14f), hudBg)
        hudText.color = if (s.isOptimal) GREEN else Color.WHITE
        drawFit(canvas, s.primaryMessage, w / 2f, hudTop + dp(34f), hudText, w - dp(48f))
        s.secondaryMessage?.let { drawFit(canvas, it, w / 2f, hudTop + dp(62f), hudSub, w - dp(48f)) }

        // Auto-capture progress (bottom)
        if (s.holdProgress > 0f) {
            val bw = w * 0.6f; val bx = (w - bw) / 2f; val by = h - dp(96f)
            tmp.set(bx, by, bx + bw, by + dp(6f)); canvas.drawRect(tmp, barBg)
            tmp.set(bx, by, bx + bw * s.holdProgress, by + dp(6f)); canvas.drawRect(tmp, barFg)
        }
        if (s.debug.isNotEmpty()) canvas.drawText(s.debug, w / 2f, h - dp(72f), debugText)
    }

    /** Draws centred text, shrinking it if it would overflow maxWidth. */
    private fun drawFit(canvas: Canvas, text: String, x: Float, y: Float, p: Paint, maxWidth: Float) {
        val original = p.textSize
        val tw = p.measureText(text)
        if (tw > maxWidth) p.textSize = original * maxWidth / tw
        canvas.drawText(text, x, y, p)
        p.textSize = original
    }
}
