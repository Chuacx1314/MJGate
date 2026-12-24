package com.mjgate.util

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import com.mjgate.R

object QrUtils {
    const val DEFAULT_QUIET_ZONE_MODULES = 2
    const val LONG_TOKEN_THRESHOLD = 700

    /**
     * Pure-Kotlin helper computing an exact integer pixel scale per QR module
     * so rendered QR edges stay razor-sharp with zero fractional-pixel blur.
     */
    fun computeIntegerModuleScale(modules: Int, quietZoneModules: Int, targetPx: Int): Int {
        val total = (modules + quietZoneModules * 2).coerceAtLeast(1)
        return maxOf(1, targetPx / total)
    }

    fun chooseErrorCorrection(contentLength: Int): ErrorCorrectionLevel =
        if (contentLength > LONG_TOKEN_THRESHOLD) ErrorCorrectionLevel.L else ErrorCorrectionLevel.M

    fun encodeQrBitmap(content: String, targetPx: Int = 1024): Bitmap {
        val ecLevel = chooseErrorCorrection(content.length)
        val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")
        val qrCode = Encoder.encode(content, ecLevel, hints)
        val matrix = qrCode.matrix
        val modules = maxOf(matrix.width, matrix.height)
        val qz = DEFAULT_QUIET_ZONE_MODULES
        val scale = computeIntegerModuleScale(modules, qz, targetPx)
        val outSize = (modules + qz * 2) * scale

        val pixels = IntArray(outSize * outSize) { Color.WHITE }
        for (my in 0 until matrix.height) {
            val baseY = (my + qz) * scale
            for (mx in 0 until matrix.width) {
                if (matrix.get(mx, my).toInt() != 0) {
                    val baseX = (mx + qz) * scale
                    for (dy in 0 until scale) {
                        val rowOff = (baseY + dy) * outSize + baseX
                        for (dx in 0 until scale) {
                            pixels[rowOff + dx] = Color.BLACK
                        }
                    }
                }
            }
        }
        return Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, outSize, 0, 0, outSize, outSize)
        }
    }

    /**
     * Binds a QR bitmap with nearest-neighbor rendering (filterBitmap=false) so modules never blur.
     */
    fun bindCrispQr(imageView: ImageView, bitmap: Bitmap) {
        val drawable = BitmapDrawable(imageView.resources, bitmap).apply {
            isFilterBitmap = false
            setAntiAlias(false)
            setDither(false)
        }
        imageView.setImageDrawable(drawable)
    }

    /**
     * Opens a clean fullscreen max-brightness white rounded QR viewer for effortless scanning
     * from 20–30cm focus distance. Restores brightness automatically when dismissed.
     */
    fun showFullscreenQr(
        activity: Activity,
        bitmap: Bitmap,
        title: String,
        subtitle: String? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val backdrop = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val pad = UiHelpers.dp(activity, 20)
            setPadding(pad, pad, pad, pad)
            setOnClickListener { dialog.dismiss() }
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val padH = UiHelpers.dp(activity, 18)
            val padV = UiHelpers.dp(activity, 20)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = UiHelpers.dp(activity, 24).toFloat()
                setColor(Color.WHITE)
            }
            isClickable = true
        }

        val tvTitle = TextView(activity).apply {
            text = title
            setTextColor(0xFF131314.toInt())
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        card.addView(tvTitle)

        val sidePx = (minOf(
            activity.resources.displayMetrics.widthPixels,
            activity.resources.displayMetrics.heightPixels
        ) - UiHelpers.dp(activity, 80)).coerceAtLeast(UiHelpers.dp(activity, 240))

        val iv = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(sidePx, sidePx).apply {
                topMargin = UiHelpers.dp(activity, 14)
                bottomMargin = UiHelpers.dp(activity, 12)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            bindCrispQr(this, bitmap)
        }
        card.addView(iv)

        if (!subtitle.isNullOrBlank()) {
            val tvSub = TextView(activity).apply {
                text = subtitle
                setTextColor(0xFF5F6368.toInt())
                textSize = 12f
                gravity = Gravity.CENTER
            }
            card.addView(tvSub)
        }

        val tvClose = TextView(activity).apply {
            text = "点击空白处关闭"
            setTextColor(ContextCompat.getColor(activity, R.color.mj_text_secondary))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(activity, 16), 0, 0)
        }

        backdrop.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        backdrop.addView(tvClose)

        dialog.setContentView(backdrop)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(0xEA0B0C0D.toInt()))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            val lp = attributes
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
            attributes = lp
        }
        dialog.show()
    }

    fun decodeBitmap(bitmap: Bitmap): String? {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val source = RGBLuminanceSource(w, h, pixels)
        val hints = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.CHARACTER_SET to "UTF-8"
        )
        val reader = MultiFormatReader()
        return try {
            reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (_: Exception) {
            try {
                reader.decode(BinaryBitmap(GlobalHistogramBinarizer(source)), hints).text
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * Fast dual-binarizer YUV decoder:
     * 1) Center 78% square crop with HybridBinarizer (crisp screen QRs)
     * 2) Same center crop with GlobalHistogramBinarizer (glare / moire resilience)
     * 3) Optional full-frame fallback with GlobalHistogramBinarizer
     */
    fun decodeYuv(
        nv21: ByteArray,
        width: Int,
        height: Int,
        tryFullFrameFallback: Boolean = false
    ): String? {
        val hints = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.CHARACTER_SET to "UTF-8"
        )
        val reader = MultiFormatReader()

        val cropSide = (minOf(width, height) * 0.78f).toInt().coerceAtLeast(minOf(width, height, 240))
        val cropLeft = ((width - cropSide) / 2).coerceAtLeast(0)
        val cropTop = ((height - cropSide) / 2).coerceAtLeast(0)
        val cropW = minOf(cropSide, width - cropLeft)
        val cropH = minOf(cropSide, height - cropTop)

        if (cropW > 0 && cropH > 0) {
            val cropSrc = PlanarYUVLuminanceSource(nv21, width, height, cropLeft, cropTop, cropW, cropH, false)
            try {
                return reader.decode(BinaryBitmap(HybridBinarizer(cropSrc)), hints).text
            } catch (_: Exception) {
            }
            try {
                return reader.decode(BinaryBitmap(GlobalHistogramBinarizer(cropSrc)), hints).text
            } catch (_: Exception) {
            }
        }

        if (tryFullFrameFallback) {
            val fullSrc = PlanarYUVLuminanceSource(nv21, width, height, 0, 0, width, height, false)
            try {
                return reader.decode(BinaryBitmap(GlobalHistogramBinarizer(fullSrc)), hints).text
            } catch (_: Exception) {
            }
            try {
                return reader.decode(BinaryBitmap(HybridBinarizer(fullSrc)), hints).text
            } catch (_: Exception) {
            }
        }
        return null
    }
}
