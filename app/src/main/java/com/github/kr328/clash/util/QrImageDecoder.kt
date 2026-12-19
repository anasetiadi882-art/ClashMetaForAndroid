package com.github.kr328.clash.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

object QrImageDecoder {
    private const val MAX_IMAGE_DIMENSION = 2048
    private const val QUIET_ZONE_PADDING_PX = 24

    private val decodeHints = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    suspend fun decodeFromUri(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        val bitmap = decodeSampledBitmap(context, uri) ?: return@withContext null
        try {
            decodeWithFallbacks(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeSampledBitmap(context: Context, uri: Uri): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        } ?: return null

        val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        return resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int): Int {
        var sample = 1
        val maxSide = maxOf(width, height)
        while (maxSide / sample > MAX_IMAGE_DIMENSION) {
            sample *= 2
        }
        return sample
    }

    private fun decodeWithFallbacks(bitmap: Bitmap): String? {
        decodeFromBitmap(bitmap)?.let { return it }

        // Screenshots (e.g. NetMod QR dialog) often place a bright QR card over dimmed UI with
        // distracting toolbar icons. Isolate bright card bounds and center crops with quiet zones.
        findBrightRegionBounds(bitmap)?.let { rect ->
            decodeCroppedRegion(bitmap, rect)?.let { return it }
        }

        val w = bitmap.width
        val h = bitmap.height
        val minSide = min(w, h)
        val candidates = listOf(
            0.85f to 0.50f,
            0.70f to 0.50f,
            0.55f to 0.50f,
            0.65f to 0.40f,
            0.65f to 0.60f,
            0.42f to 0.50f,
        )

        for ((scale, centerYFraction) in candidates) {
            val size = (minSide * scale).toInt().coerceAtLeast(64)
            val left = ((w - size) / 2).coerceIn(0, max(0, w - size))
            val top = ((h * centerYFraction - size / 2f).toInt()).coerceIn(0, max(0, h - size))
            val rect = Rect(left, top, min(w, left + size), min(h, top + size))
            decodeCroppedRegion(bitmap, rect)?.let { return it }
        }

        return null
    }

    private fun findBrightRegionBounds(bitmap: Bitmap): Rect? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 64 || h < 64) return null

        val step = max(1, min(w, h) / 200)
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        var brightCount = 0

        for (y in 0 until h step step) {
            for (x in 0 until w step step) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                if (r >= 225 && g >= 225 && b >= 225) {
                    brightCount++
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                }
            }
        }

        if (brightCount < 16 || maxX <= minX || maxY <= minY) return null

        val boxW = maxX - minX + step
        val boxH = maxY - minY + step
        if (boxW < w / 6 || boxH < h / 6) return null
        if (boxW > (w * 0.95f) && boxH > (h * 0.95f)) return null

        val pad = step * 2
        return Rect(
            max(0, minX - pad),
            max(0, minY - pad),
            min(w, maxX + pad),
            min(h, maxY + pad),
        )
    }

    private fun decodeCroppedRegion(source: Bitmap, rect: Rect): String? {
        if (rect.width() <= 0 || rect.height() <= 0) return null
        val cropped = Bitmap.createBitmap(source, rect.left, rect.top, rect.width(), rect.height())
        try {
            val padded = addWhiteBorder(cropped, QUIET_ZONE_PADDING_PX)
            try {
                decodeFromBitmap(padded)?.let { return it }
                if (max(padded.width, padded.height) < 512) {
                    val upscaled = Bitmap.createScaledBitmap(
                        padded,
                        padded.width * 2,
                        padded.height * 2,
                        false,
                    )
                    try {
                        decodeFromBitmap(upscaled)?.let { return it }
                    } finally {
                        upscaled.recycle()
                    }
                }
            } finally {
                padded.recycle()
            }
        } finally {
            cropped.recycle()
        }
        return null
    }

    private fun addWhiteBorder(bitmap: Bitmap, borderPx: Int): Bitmap {
        val result = Bitmap.createBitmap(
            bitmap.width + borderPx * 2,
            bitmap.height + borderPx * 2,
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(result)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, borderPx.toFloat(), borderPx.toFloat(), null)
        return result
    }

    private fun decodeFromBitmap(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        val source = RGBLuminanceSource(width, height, pixels)
        val singleReader = MultiFormatReader()
        val multiReader = QRCodeMultiReader()

        return tryDecode(singleReader, multiReader, source)
            ?: tryDecode(singleReader, multiReader, source.invert())
    }

    private fun tryDecode(
        singleReader: MultiFormatReader,
        multiReader: QRCodeMultiReader,
        source: LuminanceSource,
    ): String? {
        val binarizers = listOf(
            HybridBinarizer(source),
            GlobalHistogramBinarizer(source),
        )
        for (binarizer in binarizers) {
            val binaryBitmap = BinaryBitmap(binarizer)
            try {
                singleReader.reset()
                return singleReader.decode(binaryBitmap, decodeHints).text
            } catch (_: NotFoundException) {
                // Try multi-QR detector next
            } catch (_: Exception) {
                // Try multi-QR detector next
            }

            try {
                multiReader.reset()
                val results = multiReader.decodeMultiple(binaryBitmap, decodeHints)
                val firstText = results?.firstOrNull { !it.text.isNullOrBlank() }?.text
                if (firstText != null) return firstText
            } catch (_: NotFoundException) {
                // Try next binarizer
            } catch (_: Exception) {
                // Try next binarizer
            }
        }
        return null
    }
}
