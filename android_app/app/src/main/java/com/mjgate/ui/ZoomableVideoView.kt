package com.mjgate.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import com.mjgate.model.ZoomMath

/**
 * Native pinch-to-zoom, pan & double-tap video viewport wrapping a TextureView (live ExoPlayer)
 * and a Matrix ImageView (initial JPEG snapshot & frozen pause frame) under identical transforms.
 */
class ZoomableVideoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    val textureView: TextureView = TextureView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        visibility = View.INVISIBLE
    }

    private val snapshotView: ImageView = ImageView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        scaleType = ImageView.ScaleType.MATRIX
        visibility = View.VISIBLE
    }

    var maxScale: Float = 4.0f
    var onSingleTap: (() -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null

    private var videoWidth = 16
    private var videoHeight = 9
    private var snapshotBitmap: Bitmap? = null

    private var currentScale = 1.0f
    private var transX = 0f
    private var transY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val prev = currentScale
                val next = ZoomMath.clampScale(currentScale * detector.scaleFactor, 1f, maxScale)
                if (next != prev) {
                    currentScale = next
                    applyTransforms()
                    onZoomChanged?.invoke(currentScale)
                }
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentScale > 1.15f) {
                    resetZoom()
                } else {
                    currentScale = ZoomMath.clampScale(2.5f, 1f, maxScale)
                    applyTransforms()
                    onZoomChanged?.invoke(currentScale)
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (currentScale <= 1.02f) return false
                transX -= distanceX
                transY -= distanceY
                applyTransforms()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
        }
    )

    init {
        setBackgroundColor(0xFF0B0C0D.toInt())
        clipChildren = true
        clipToPadding = true
        addView(textureView)
        addView(snapshotView)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyTransforms()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (currentScale > 1.02f) {
                    setParentsDisallowIntercept(true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                setParentsDisallowIntercept(true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (currentScale <= 1.02f) {
                    setParentsDisallowIntercept(false)
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount > 1 || currentScale > 1.02f) {
            setParentsDisallowIntercept(true)
        }
        val sHandled = scaleDetector.onTouchEvent(event)
        val gHandled = gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (currentScale <= 1.02f) {
                setParentsDisallowIntercept(false)
            }
        }
        return sHandled || gHandled || true
    }

    private fun setParentsDisallowIntercept(disallow: Boolean) {
        var p = parent
        while (p != null) {
            p.requestDisallowInterceptTouchEvent(disallow)
            p = p.parent
        }
    }

    fun setVideoDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        applyTransforms()
    }

    fun showSnapshot(bitmap: Bitmap?) {
        snapshotBitmap = bitmap
        snapshotView.setImageBitmap(bitmap)
        if (bitmap != null && bitmap.width > 0 && bitmap.height > 0) {
            videoWidth = bitmap.width
            videoHeight = bitmap.height
        }
        textureView.visibility = View.INVISIBLE
        snapshotView.visibility = View.VISIBLE
        applyTransforms()
    }

    fun showLiveVideo() {
        textureView.visibility = View.VISIBLE
        snapshotView.visibility = View.GONE
        applyTransforms()
    }

    fun captureLastFrameAndFreeze() {
        val frame = try {
            if (textureView.isAvailable && textureView.visibility == View.VISIBLE) {
                textureView.bitmap
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
        if (frame != null) {
            showSnapshot(frame)
        } else {
            textureView.visibility = View.INVISIBLE
            snapshotView.visibility = View.VISIBLE
        }
    }

    fun resetZoom() {
        currentScale = 1.0f
        transX = 0f
        transY = 0f
        setParentsDisallowIntercept(false)
        applyTransforms()
        onZoomChanged?.invoke(currentScale)
    }

    fun isZoomed(): Boolean = currentScale > 1.02f

    fun getCurrentScale(): Float = currentScale

    private fun applyTransforms() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        val (fitW, fitH) = ZoomMath.computeFitDimensions(videoWidth, videoHeight, width, height)
        val scaledW = fitW * currentScale
        val scaledH = fitH * currentScale
        transX = ZoomMath.clampTranslation(transX, scaledW, vw)
        transY = ZoomMath.clampTranslation(transY, scaledH, vh)

        // TextureView transform (scales normalized buffer to aspect-preserving fit * zoom)
        val tvMatrix = Matrix()
        val sx = (fitW / vw) * currentScale
        val sy = (fitH / vh) * currentScale
        tvMatrix.setScale(sx, sy, vw / 2f, vh / 2f)
        tvMatrix.postTranslate(transX, transY)
        textureView.setTransform(tvMatrix)

        // Snapshot ImageView transform (matches TextureView pixel-for-pixel)
        val bmp = snapshotBitmap
        if (bmp != null && bmp.width > 0 && bmp.height > 0) {
            val (bmpFitW, bmpFitH) = ZoomMath.computeFitDimensions(bmp.width, bmp.height, width, height)
            val bs = (bmpFitW / bmp.width.toFloat()) * currentScale
            val bmpW = bmp.width * bs
            val bmpH = bmp.height * bs
            val imgMatrix = Matrix()
            imgMatrix.setScale(bs, bs)
            val dx = (vw - bmpW) / 2f + transX
            val dy = (vh - bmpH) / 2f + transY
            imgMatrix.postTranslate(dx, dy)
            snapshotView.imageMatrix = imgMatrix
        }
    }
}
