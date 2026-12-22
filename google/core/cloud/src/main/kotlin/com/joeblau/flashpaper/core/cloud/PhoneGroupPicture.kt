package com.joeblau.flashpaper.core.cloud

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream

/**
 * The owner's chosen group picture, sent to phones that joined without a shared cloud account. Shared format
 * with iOS `PhoneGroupPicture`: one square JPEG, at most 512 pixels a side and 128 KiB.
 */
internal object PhoneGroupPicture {
    const val SIDE = 512

    /** Encodes the center square of any image Android can read. */
    fun encode(image: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
        val shortest = minOf(bounds.outWidth, bounds.outHeight)
        if (shortest <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit((shortest / SIDE).coerceAtLeast(1))
        }
        val source = BitmapFactory.decodeByteArray(image, 0, image.size, options) ?: return null
        val side = minOf(source.width, source.height)
        val left = (source.width - side) / 2
        val top = (source.height - side) / 2
        val square = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        Canvas(square).apply {
            drawColor(Color.BLACK)
            drawBitmap(
                source,
                Rect(left, top, left + side, top + side),
                Rect(0, 0, SIDE, SIDE),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
        }
        return listOf(80, 60, 40, 20).firstNotNullOfOrNull { quality ->
            square.jpeg(quality)?.takeIf { it.size <= PHONE_ROSTER_MAX_PAYLOAD_BYTES }
        }
    }

    /** Re-encodes another phone's JPEG so none of its original bytes or metadata are kept. */
    fun sanitize(payload: ByteArray): ByteArray? {
        if (payload.size !in 1..PHONE_ROSTER_MAX_PAYLOAD_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(payload, 0, payload.size, bounds)
        if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..SIDE || bounds.outHeight !in 1..SIDE) return null
        return BitmapFactory.decodeByteArray(payload, 0, payload.size)?.jpeg(85)
    }

    private fun Bitmap.jpeg(quality: Int): ByteArray? {
        val output = ByteArrayOutputStream()
        return output.takeIf { compress(Bitmap.CompressFormat.JPEG, quality, it) }?.toByteArray()
    }
}
