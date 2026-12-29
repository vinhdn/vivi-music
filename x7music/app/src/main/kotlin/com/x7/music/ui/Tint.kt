package com.x7.music.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.LruCache
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.x7.music.Perf
import com.x7.music.data.sized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A dark colour that goes with a cover, for the flat areas around it. Found once per cover, on a tiny copy of it. */
object Tint {
    private const val SIZE = 24
    private const val HUES = 12
    private val known = LruCache<String, Int>(100)

    fun cached(url: String?): Int? = url?.let(known::get)

    fun clear() = known.evictAll()

    suspend fun of(context: Context, url: String?): Int {
        if (url == null || !Perf.allowTint) return Palette.RAISED
        known.get(url)?.let { return it }
        return withContext(Dispatchers.Default) {
            val request = ImageRequest.Builder(context).data(url.sized(64)).size(SIZE, SIZE).allowHardware(false).build()
            val bitmap = (context.imageLoader.execute(request) as? SuccessResult)?.image?.toBitmap(SIZE, SIZE) ?: return@withContext Palette.RAISED
            dominant(bitmap).also { known.put(url, it) }
        }
    }

    /** The hue with the most vivid pixels, at a brightness that white text is easy to read on. */
    private fun dominant(bitmap: Bitmap): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val weight = FloatArray(HUES)
        val hue = FloatArray(HUES)
        val saturation = FloatArray(HUES)
        val hsv = FloatArray(3)
        for (pixel in pixels) {
            Color.colorToHSV(pixel, hsv)
            val w = hsv[1] * hsv[2]
            val bin = (hsv[0] / 360f * HUES).toInt().coerceAtMost(HUES - 1)
            weight[bin] += w
            hue[bin] += hsv[0] * w
            saturation[bin] += hsv[1] * w
        }
        val best = weight.indices.maxBy { weight[it] }
        // Black and white covers have no hue to speak of.
        if (weight[best] < pixels.size * 0.03f) return Palette.RAISED
        return Color.HSVToColor(floatArrayOf(hue[best] / weight[best], (saturation[best] / weight[best]).coerceIn(0.3f, 0.62f), 0.29f))
    }
}
