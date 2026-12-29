package com.example.hearingaid

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class GaugeView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var currentDb: Float = 0f

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 34f
        strokeCap = Paint.Cap.BUTT
    }

    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }

    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }

    fun setDecibels(db: Float) {
        currentDb = db.coerceIn(0f, 100f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = min(w / 2f, h) - 60f
        val cx = w / 2f
        val cy = h - 30f

        val rect = RectF(cx - radius, cy - radius, cx + radius, cy + radius)

        arcPaint.color = Color.parseColor("#00E676")
        canvas.drawArc(rect, 180f, 63f, false, arcPaint)

        arcPaint.color = Color.parseColor("#FFEA00")
        canvas.drawArc(rect, 243f, 54f, false, arcPaint)

        arcPaint.color = Color.parseColor("#FF9100")
        canvas.drawArc(rect, 297f, 27f, false, arcPaint)

        arcPaint.color = Color.parseColor("#FF1744")
        canvas.drawArc(rect, 324f, 36f, false, arcPaint)

        for (i in 0..100 step 20) {
            val angleRad = Math.toRadians((180.0 + (i / 100.0) * 180.0))
            val tx = cx + (radius - 52f) * cos(angleRad).toFloat()
            val ty = cy + (radius - 52f) * sin(angleRad).toFloat() + 10f
            canvas.drawText(i.toString(), tx, ty, textPaint)
        }

        val needleAngle = Math.toRadians((180.0 + (currentDb / 100.0) * 180.0))
        val nx = cx + (radius - 20f) * cos(needleAngle).toFloat()
        val ny = cy + (radius - 20f) * sin(needleAngle).toFloat()
        canvas.drawLine(cx, cy, nx, ny, needlePaint)
        canvas.drawCircle(cx, cy, 18f, centerPaint)
    }
}
