package com.x7.music.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import coil3.dispose
import coil3.load
import coil3.request.error
import coil3.request.placeholder
import coil3.request.transformations
import coil3.size.Precision
import coil3.transform.RoundedCornersTransformation
import com.x7.music.R
import com.x7.music.data.sized
import kotlin.math.roundToInt

/** Flat, opaque colours: every pixel is painted about once, which is what the car's weak GPU needs. */
object Palette {
    const val BACKGROUND = 0xFF0E0F12.toInt()
    const val SURFACE = 0xFF17191E.toInt()
    const val RAISED = 0xFF24272E.toInt()
    const val PRESSED = 0xFF363B45.toInt()
    const val TEXT = 0xFFF3F4F6.toInt()
    const val DIM = 0xFFA3A8B3.toInt()
    const val ACCENT = 0xFFFF6B5E.toInt()

    /** Signs and words on [ACCENT]: dark ones are twice as easy to read there as white ones. */
    const val ON_ACCENT = 0xFF1C0705.toInt()

    /** Second lines on a tint, where grey would look dirty. */
    const val SOFT = 0xCCFFFFFF.toInt()
}

/** Sizes are parts of a 720 high window, so the app looks the same whatever density the head unit reports. */
class Units(private val pxPerUnit: Float) {
    operator fun invoke(n: Int): Int = (n * pxPerUnit).roundToInt()
}

fun box(color: Int, radius: Int): Drawable = GradientDrawable().apply { setColor(color); cornerRadius = radius.toFloat() }

/** Changes at once when touched; no ripple to animate. */
fun pressable(normal: Int, radius: Int): Drawable = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_pressed), box(Palette.PRESSED, radius))
    addState(intArrayOf(android.R.attr.state_focused), box(Palette.PRESSED, radius))
    addState(intArrayOf(), if (normal == Color.TRANSPARENT) ColorDrawable(normal) else box(normal, radius))
}

fun Context.text(u: Units, size: Int, color: Int = Palette.TEXT, bold: Boolean = false, lines: Int = 1) = TextView(this).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_PX, u(size).toFloat())
    setTextColor(color)
    if (bold) typeface = Typeface.DEFAULT_BOLD
    maxLines = lines
    if (lines == 1) isSingleLine = true
    ellipsize = TextUtils.TruncateAt.END
    includeFontPadding = false
}

fun Context.button(u: Units, icon: Int, label: Int, padding: Int, color: Int = Color.TRANSPARENT, onClick: (View) -> Unit) =
    ImageView(this).apply {
        setImageResource(icon)
        setColorFilter(if (color == Palette.ACCENT) Palette.ON_ACCENT else Palette.TEXT)
        contentDescription = context.getString(label)
        val p = u(padding)
        setPadding(p, p, p, p)
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = pressable(color, u(48))
        isFocusable = true
        setOnClickListener(onClick)
    }

fun Context.pill(u: Units, label: Int, accent: Boolean = false, onClick: () -> Unit) =
    text(u, 22, if (accent) Palette.ON_ACCENT else Palette.TEXT, bold = true).apply {
    setText(label)
    gravity = Gravity.CENTER
    setPadding(u(28), 0, u(28), 0)
    background = pressable(if (accent) Palette.ACCENT else Palette.RAISED, u(32))
    isFocusable = true
    setOnClickListener { onClick() }
}

/** The corners are cut into the small bitmap once, off the main thread, instead of clipped by the GPU on every frame. */
fun ImageView.cover(url: String?, px: Int, radius: Int) {
    if (getTag(R.id.cover_url) == url && url != null) return
    setTag(R.id.cover_url, url)
    val empty = box(Palette.RAISED, radius)
    load(url?.sized(px)) {
        size(px, px)
        precision(Precision.EXACT)
        placeholder(empty)
        error(empty)
        transformations(RoundedCornersTransformation(radius.toFloat()))
    }
}

fun time(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

fun ImageView.showLiked(liked: Boolean, dim: Int = Palette.DIM) {
    setImageResource(if (liked) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
    setColorFilter(if (liked) Palette.ACCENT else dim)
    contentDescription = context.getString(if (liked) R.string.unlike else R.string.like)
}

/** Answers the finger: the only thing in a list that moves by itself. */
fun View.pop() {
    scaleX = 0.7f
    scaleY = 0.7f
    animate().scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(DecelerateInterpolator(2f)).start()
}

/** An icon where others have a cover. */
fun ImageView.sign(icon: Int, radius: Int, padding: Int) {
    dispose()
    setTag(R.id.cover_url, null)
    setPadding(padding, padding, padding, padding)
    background = box(Palette.ACCENT, radius)
    setImageResource(icon)
    setColorFilter(Palette.ON_ACCENT)
}
