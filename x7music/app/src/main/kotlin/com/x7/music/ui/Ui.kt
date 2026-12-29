package com.x7.music.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.SparseArray
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import coil3.dispose
import coil3.load
import coil3.request.error
import coil3.request.placeholder
import coil3.size.Precision
import com.x7.music.Perf
import com.x7.music.R
import com.x7.music.data.sized
import kotlin.math.roundToInt

/** Deep OLED-neutral palette with 1px hairlines (NCT Flow style): crisp visual separation with zero GPU blur. */
object Palette {
    const val BACKGROUND = 0xFF0B0B0C.toInt()
    const val SURFACE = 0xFF1A1A1C.toInt()
    const val RAISED = 0xFF262629.toInt()
    const val PRESSED = 0xFF333338.toInt()
    const val HAIRLINE = 0x18FFFFFF
    const val TEXT = 0xFFF5F5F7.toInt()
    const val DIM = 0xFF9EA0A8.toInt()
    const val ACCENT = 0xFFF5613F.toInt()
    const val ACCENT_SOFT = 0x24F5613F

    /** Crisp white icons/text on warm vermilion [ACCENT]. */
    const val ON_ACCENT = 0xFFFFFFFF.toInt()

    /** Dark icons/text on bright [TEXT] surfaces (e.g. primary Play button, active chip). */
    const val ON_LIGHT = 0xFF0B0B0C.toInt()

    /** Second lines on a tint, where grey would look dirty. */
    const val SOFT = 0xCCFFFFFF.toInt()
}

/** Sizes are parts of a 720 high window, so the app looks the same whatever density the head unit reports. */
class Units(private val pxPerUnit: Float) {
    operator fun invoke(n: Int): Int = (n * pxPerUnit).roundToInt()
}

fun box(color: Int, radius: Int, stroke: Int = 0): Drawable = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius.toFloat()
    if (stroke != 0) setStroke(1, stroke)
}

fun gradientBox(
    startColor: Int,
    endColor: Int,
    radius: Int,
    orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TOP_BOTTOM,
    stroke: Int = 0,
): Drawable = GradientDrawable(orientation, intArrayOf(startColor, endColor)).apply {
    cornerRadius = radius.toFloat()
    if (stroke != 0) setStroke(1, stroke)
}

/** Changes at once when touched; no ripple to animate. */
fun pressable(normal: Int, radius: Int, stroke: Int = 0): Drawable = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_pressed), box(Palette.PRESSED, radius, stroke))
    addState(intArrayOf(android.R.attr.state_focused), box(Palette.PRESSED, radius, stroke))
    addState(intArrayOf(), if (normal == Color.TRANSPARENT && stroke == 0) ColorDrawable(normal) else box(normal, radius, stroke))
}

fun Context.hairline(): View = View(this).apply { setBackgroundColor(Palette.HAIRLINE) }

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
        setColorFilter(
            when (color) {
                Palette.ACCENT -> Palette.ON_ACCENT
                Palette.TEXT -> Palette.ON_LIGHT
                else -> Palette.TEXT
            }
        )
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
    background = pressable(if (accent) Palette.ACCENT else Palette.RAISED, u(32), if (accent) 0 else Palette.HAIRLINE)
    isFocusable = true
    setOnClickListener { onClick() }
}

private val roundOutlines = SparseArray<ViewOutlineProvider>()
private val emptyCovers = SparseArray<Drawable>()

private fun roundOutline(radius: Int): ViewOutlineProvider =
    roundOutlines.get(radius) ?: object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius.toFloat())
        }
    }.also { roundOutlines.put(radius, it) }

private fun emptyCover(radius: Int): Drawable =
    emptyCovers.get(radius) ?: box(Palette.RAISED, radius).also { emptyCovers.put(radius, it) }

/** Clip with ViewOutlineProvider instead of a bitmap transformation so Coil keeps RGB_565 (half RAM & GPU upload). */
fun ImageView.cover(url: String?, px: Int, radius: Int) {
    val provider = roundOutline(radius)
    if (outlineProvider !== provider) {
        outlineProvider = provider
        clipToOutline = radius > 0
    }
    if (scaleType != ImageView.ScaleType.CENTER_CROP) scaleType = ImageView.ScaleType.CENTER_CROP
    if (getTag(R.id.cover_url) == url && url != null) return
    setTag(R.id.cover_url, url)
    val empty = emptyCover(radius)
    load(url?.sized(px)) {
        size(px, px)
        precision(Precision.EXACT)
        placeholder(empty)
        error(empty)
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
    if (!Perf.allowAnimations) return
    scaleX = 0.7f
    scaleY = 0.7f
    animate().scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(DecelerateInterpolator(2f)).start()
}

/** An icon where others have a cover. */
fun ImageView.sign(icon: Int, radius: Int, padding: Int) {
    dispose()
    setTag(R.id.cover_url, null)
    clipToOutline = false
    scaleType = ImageView.ScaleType.FIT_CENTER
    setPadding(padding, padding, padding, padding)
    background = box(Palette.ACCENT, radius)
    setImageResource(icon)
    setColorFilter(Palette.ON_ACCENT)
}
