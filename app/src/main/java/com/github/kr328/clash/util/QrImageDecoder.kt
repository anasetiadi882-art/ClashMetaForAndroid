package com.github.kr328.clash.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object QrImageDecoder {
    private const val MAX_IMAGE_DIMENSION = 1600

    private val decodeHints = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    suspend fun decodeFromUri(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        val bitmap = decodeSampledBitmap(context, uri) ?: return@withContext null
        try {
            decodeFromBitmap(bitmap)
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

    private fun decodeFromBitmap(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        val source = RGBLuminanceSource(width, height, pixels)
        val reader = MultiFormatReader()

        return tryDecode(reader, source) ?: tryDecode(reader, source.invert())
    }

    private fun tryDecode(reader: MultiFormatReader, source: LuminanceSource): String? {
        val binarizers = listOf(
            HybridBinarizer(source),
            GlobalHistogramBinarizer(source),
        )
        for (binarizer in binarizers) {
            try {
                reader.reset()
                return reader.decode(BinaryBitmap(binarizer), decodeHints).text
            } catch (_: NotFoundException) {
                // Try next binarizer
            } catch (_: Exception) {
                // Try next binarizer
            }
        }
        return null
    }
}
