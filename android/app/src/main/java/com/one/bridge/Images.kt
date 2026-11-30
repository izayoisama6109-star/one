package com.one.bridge

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

object Images {
    fun scaleBy(src: Bitmap, scale: Double): Bitmap {
        if (scale >= 1.0) return src
        val w = (src.width * scale).roundToInt().coerceAtLeast(1)
        val h = (src.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    fun scaleToMaxSide(src: Bitmap, maxSide: Int): Bitmap =
        scaleBy(src, maxSide.toDouble() / max(src.width, src.height))

    fun jpegBase64(bmp: Bitmap, quality: Int = 75): String {
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
