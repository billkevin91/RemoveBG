package com.example.removebg

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import androidx.appcompat.widget.AppCompatImageView

/**
 * ImageView que, con [brushEnabled] activo, deja pintar una pincelada con el dedo.
 * Al soltar, avisa con los puntos ya convertidos a píxeles de la imagen y el radio del pincel.
 */
class BrushImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    var brushEnabled: Boolean = false
        set(value) {
            field = value
            if (!value) clearStroke()
        }

    /** (xs, ys, radio) en píxeles del bitmap mostrado. */
    var onStroke: ((FloatArray, FloatArray, Float) -> Unit)? = null

    private val brushRadiusPx = 26f * resources.displayMetrics.density
    private val path = Path()
    private val px = ArrayList<Float>()
    private val py = ArrayList<Float>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FF3B30
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = brushRadiusPx * 2
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (px.isNotEmpty()) canvas.drawPath(path, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!brushEnabled || drawable == null) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clearStroke()
                path.moveTo(event.x, event.y)
                add(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.historySize) {
                    addLine(event.getHistoricalX(i), event.getHistoricalY(i))
                }
                addLine(event.x, event.y)
            }
            MotionEvent.ACTION_UP -> {
                addLine(event.x, event.y)
                finishStroke()
            }
            MotionEvent.ACTION_CANCEL -> clearStroke()
        }
        invalidate()
        return true
    }

    private fun add(x: Float, y: Float) {
        px.add(x)
        py.add(y)
    }

    private fun addLine(x: Float, y: Float) {
        path.lineTo(x, y)
        add(x, y)
    }

    private fun clearStroke() {
        path.reset()
        px.clear()
        py.clear()
        invalidate()
    }

    private fun finishStroke() {
        val inverse = Matrix()
        if (px.isEmpty() || !imageMatrix.invert(inverse)) {
            clearStroke()
            return
        }
        val n = px.size
        val pts = FloatArray(n * 2)
        for (i in 0 until n) {
            pts[i * 2] = px[i]
            pts[i * 2 + 1] = py[i]
        }
        inverse.mapPoints(pts)
        val values = FloatArray(9)
        imageMatrix.getValues(values)
        val scale = values[Matrix.MSCALE_X].takeIf { it > 0f } ?: 1f

        val xs = FloatArray(n) { pts[it * 2] }
        val ys = FloatArray(n) { pts[it * 2 + 1] }
        clearStroke()
        onStroke?.invoke(xs, ys, brushRadiusPx / scale)
    }
}
