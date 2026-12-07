package com.example.removebg

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

/**
 * ImageView con zoom (pellizco), mover (dos dedos, o uno si no hay pincel) y un pincel.
 *
 * Con [brushEnabled] activo, un dedo pinta una pincelada; al soltar avisa con los puntos ya
 * convertidos a píxeles de la imagen y el radio del pincel. Dos dedos siempre hacen zoom y mover.
 */
class BrushImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    var brushEnabled: Boolean = false
        set(value) {
            field = value
            if (!value) {
                touching = false
                clearStroke()
            }
        }

    /** Color del trazo: rojo al borrar, verde al restaurar. */
    var brushColor: Int = 0x66FF3B30
        set(value) {
            field = value
            paint.color = value
        }

    /** Radio del pincel en dp (tamaño en pantalla, no cambia con el zoom). */
    var brushRadiusDp: Float = 26f
        set(value) {
            field = value
            paint.strokeWidth = brushRadiusPx * 2
            invalidate()
        }

    /** Muestra un círculo en el centro mientras se ajusta el tamaño. */
    var showSizePreview: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /** (xs, ys, radio) en píxeles del bitmap mostrado. */
    var onStroke: ((FloatArray, FloatArray, Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val brushRadiusPx: Float get() = brushRadiusDp * density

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

    // Círculo que muestra dónde está el pincel (mientras el dedo toca la pantalla)
    private var touching = false
    private var touchX = 0f
    private var touchY = 0f
    private val ringFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        style = Paint.Style.FILL
    }
    private val ringDark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF000000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
    }
    private val ringLight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    // Zoom y desplazamiento: matriz final = base (ajustar a la vista) x usuario (zoom/mover)
    private val baseMatrix = Matrix()
    private val userMatrix = Matrix()
    private val drawMatrix = Matrix()
    private var userScale = 1f
    private var lastDw = 0
    private var lastDh = 0
    private var ready = false

    private var multiTouch = false
    private var midValid = false
    private var midX = 0f
    private var midY = 0f
    private var lastX = 0f
    private var lastY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val newScale = (userScale * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
                val f = newScale / userScale
                userMatrix.postScale(f, f, detector.focusX, detector.focusY)
                userScale = newScale
                constrainAndApply()
                return true
            }
        }
    )

    // Doble toque (solo sin pincel): acerca o vuelve a ajustar
    private val doubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (userScale > 1.01f) {
                    resetZoom()
                } else {
                    val f = 2.5f
                    userMatrix.postScale(f, f, e.x, e.y)
                    userScale = f
                    constrainAndApply()
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
        ready = true
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        if (!ready) return
        val dw = drawable?.intrinsicWidth ?: 0
        val dh = drawable?.intrinsicHeight ?: 0
        if (dw != lastDw || dh != lastDh) {
            lastDw = dw
            lastDh = dh
            resetZoom()
        } else {
            // Misma foto editada: se conserva el zoom actual
            constrainAndApply()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Se conserva el zoom: solo se recalcula cómo cabe la imagen en la nueva vista
        if (ready) {
            computeBase()
            constrainAndApply()
        }
    }

    private fun resetZoom() {
        userMatrix.reset()
        userScale = 1f
        computeBase()
        applyMatrix()
    }

    private fun computeBase() {
        val d = drawable
        baseMatrix.reset()
        if (d != null && d.intrinsicWidth > 0 && d.intrinsicHeight > 0 && width > 0 && height > 0) {
            val dw = d.intrinsicWidth.toFloat()
            val dh = d.intrinsicHeight.toFloat()
            val scale = min(width / dw, height / dh)
            baseMatrix.setScale(scale, scale)
            baseMatrix.postTranslate((width - dw * scale) / 2f, (height - dh * scale) / 2f)
        }
    }

    private fun applyMatrix() {
        drawMatrix.set(baseMatrix)
        drawMatrix.postConcat(userMatrix)
        imageMatrix = drawMatrix
        invalidate()
    }

    /** Evita que la imagen se salga de la vista al hacer zoom o mover. */
    private fun constrainAndApply() {
        val d = drawable
        if (d != null && d.intrinsicWidth > 0) {
            drawMatrix.set(baseMatrix)
            drawMatrix.postConcat(userMatrix)
            val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
            drawMatrix.mapRect(r)
            var dx = 0f
            var dy = 0f
            if (r.width() <= width) dx = (width - r.width()) / 2f - r.left
            else if (r.left > 0f) dx = -r.left
            else if (r.right < width) dx = width - r.right
            if (r.height() <= height) dy = (height - r.height()) / 2f - r.top
            else if (r.top > 0f) dy = -r.top
            else if (r.bottom < height) dy = height - r.bottom
            userMatrix.postTranslate(dx, dy)
        }
        applyMatrix()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (px.isNotEmpty()) canvas.drawPath(path, paint)
        if (touching) drawRing(canvas, touchX, touchY)
        if (showSizePreview) drawRing(canvas, width / 2f, height / 2f)
    }

    private fun drawRing(canvas: Canvas, x: Float, y: Float) {
        canvas.drawCircle(x, y, brushRadiusPx, ringFill)
        canvas.drawCircle(x, y, brushRadiusPx, ringDark)
        canvas.drawCircle(x, y, brushRadiusPx, ringLight)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!ready || drawable == null) return super.onTouchEvent(event)

        scaleDetector.onTouchEvent(event)
        if (!brushEnabled) doubleTapDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiTouch = false
                midValid = false
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Con dos dedos no se pinta: se descarta la pincelada en curso
                multiTouch = true
                midValid = false
                touching = false
                clearStroke()
            }
        }

        if (multiTouch) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> if (event.pointerCount >= 2) {
                    var sx = 0f
                    var sy = 0f
                    for (i in 0 until event.pointerCount) {
                        sx += event.getX(i)
                        sy += event.getY(i)
                    }
                    val mx = sx / event.pointerCount
                    val my = sy / event.pointerCount
                    if (midValid) {
                        userMatrix.postTranslate(mx - midX, my - midY)
                        constrainAndApply()
                    }
                    midX = mx
                    midY = my
                    midValid = true
                }
                MotionEvent.ACTION_POINTER_UP -> midValid = false
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> multiTouch = false
            }
            return true
        }

        if (brushEnabled) {
            touchX = event.x
            touchY = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    clearStroke()
                    touching = true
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
                    touching = false
                    addLine(event.x, event.y)
                    finishStroke()
                }
                MotionEvent.ACTION_CANCEL -> {
                    touching = false
                    clearStroke()
                }
            }
            invalidate()
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE && userScale > 1.01f) {
            // Sin pincel y con zoom: un dedo mueve la imagen
            userMatrix.postTranslate(event.x - lastX, event.y - lastY)
            constrainAndApply()
        }
        if (!brushEnabled) {
            lastX = event.x
            lastY = event.y
        }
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
        if (px.isEmpty() || !drawMatrix.invert(inverse)) {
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
        drawMatrix.getValues(values)
        val scale = values[Matrix.MSCALE_X].takeIf { it > 0f } ?: 1f

        val xs = FloatArray(n) { pts[it * 2] }
        val ys = FloatArray(n) { pts[it * 2 + 1] }
        clearStroke()
        onStroke?.invoke(xs, ys, brushRadiusPx / scale)
    }

    companion object {
        private const val MAX_ZOOM = 10f
    }
}
