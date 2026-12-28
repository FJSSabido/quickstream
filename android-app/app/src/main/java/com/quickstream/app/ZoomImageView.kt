package com.quickstream.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

/**
 * Foto a pantalla completa con zoom: pellizcar, doble toque para acercar o volver, y
 * arrastrar para moverse. Un toque sin zoom llama a [onTap].
 */
@SuppressLint("ViewConstructor")
class ZoomImageView(context: Context, private val onTap: () -> Unit) : AppCompatImageView(context) {

    private var zoom = 1f
    private var panX = 0f // desplazamiento del centro de la foto respecto al de la pantalla
    private var panY = 0f

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomAt(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            panX -= dx
            panY -= dy
            applyZoom()
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomAt(if (zoom > 1.05f) 1f else DOUBLE_TAP_ZOOM, e.x, e.y)
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (zoom <= 1.05f) performClick()
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    @SuppressLint("ClickableViewAccessibility") // el toque simple pasa por performClick
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    /** Cambia la foto (de la miniatura a la grande) sin perder el zoom. */
    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        applyZoom()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyZoom()
    }

    /** Cambia el zoom dejando quieto el punto ([x], [y]) de la pantalla. */
    private fun zoomAt(target: Float, x: Float, y: Float) {
        val next = target.coerceIn(1f, MAX_ZOOM)
        val fromCenterX = x - width / 2f
        val fromCenterY = y - height / 2f
        panX = fromCenterX - (fromCenterX - panX) * next / zoom
        panY = fromCenterY - (fromCenterY - panY) * next / zoom
        zoom = next
        applyZoom()
    }

    private fun applyZoom() {
        val d = drawable ?: return
        if (width == 0 || height == 0 || d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return
        val scale = min(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight) * zoom
        val w = d.intrinsicWidth * scale
        val h = d.intrinsicHeight * scale
        // Sin pasarse de los bordes de la foto.
        val maxX = ((w - width) / 2f).coerceAtLeast(0f)
        val maxY = ((h - height) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
        imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate((width - w) / 2f + panX, (height - h) / 2f + panY)
        }
    }

    private companion object {
        const val MAX_ZOOM = 6f
        const val DOUBLE_TAP_ZOOM = 2.5f
    }
}
