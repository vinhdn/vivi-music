package com.x7.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.x7.music.Perf
import com.x7.music.R

interface PlayerActions {
    fun togglePlay()
    fun previous()
    fun next()
    fun seekTo(ms: Long)
    fun toggleShuffle()
    fun cycleRepeat()
    fun toggleLike()
}

/**
 * The song playing with its buttons, and what comes after it: always in view on the wide screen, opened from [MiniBar] in a
 * narrow pane. It takes its colour from the cover.
 */
@SuppressLint("ViewConstructor")
class PlayerPanel(
    context: Context, private val u: Units, private val actions: PlayerActions, rows: RowActions, private val onClose: (() -> Unit)?,
) : LinearLayout(context) {
    private val wide = onClose == null
    private val cover = ImageView(context)
    private val title = context.text(u, if (wide) 26 else 30, bold = true, lines = 2)
    private val artist = context.text(u, 21, Palette.SOFT)
    private val position = context.text(u, 18, Palette.SOFT)
    private val length = context.text(u, 18, Palette.SOFT)
    private val coverSize = if (wide) 176 else 232
    private var duration = 0L
    private var lastTint = 0
    private val seek = SeekView(context, u) { actions.seekTo((it * duration).toLong()) }
    private val play = context.button(u, R.drawable.ic_play, R.string.play, 24, Palette.TEXT) { actions.togglePlay() }
    private val like = context.button(u, R.drawable.ic_favorite_border, R.string.like, 16) { actions.toggleLike(); it.pop() }
    private val shuffle = context.button(u, R.drawable.ic_shuffle, R.string.shuffle, 20) { actions.toggleShuffle() }
    private val repeat = context.button(u, R.drawable.ic_repeat, R.string.repeat, 20) { actions.cycleRepeat() }
    private val upNext = RowAdapter(u, rows, Palette.SOFT)
    private val upNextList: RecyclerView

    init {
        orientation = VERTICAL
        showTint(Palette.RAISED)
        isClickable = true
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(24), u(if (wide) 24 else 20), u(16), 0)
            addView(cover, LayoutParams(u(coverSize), u(coverSize)))
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                // The microphone floats over the right end of this row.
                onClose?.let { close -> addView(context.button(u, R.drawable.ic_expand_more, R.string.close, 14) { close() }, LayoutParams(u(68), u(68)).apply { marginStart = -u(16) }) }
                addView(title, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(4) })
                addView(artist, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(8) })
                addView(like, LayoutParams(u(64), u(64)).apply { topMargin = u(4); marginStart = -u(14) })
            }, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(24) })
        }, MATCH_PARENT, WRAP_CONTENT)
        addView(seek, LayoutParams(MATCH_PARENT, u(44)).apply { topMargin = u(6); marginStart = u(10); marginEnd = u(10) })
        addView(LinearLayout(context).apply {
            setPadding(u(24), 0, u(24), 0)
            addView(position, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(length, WRAP_CONTENT, WRAP_CONTENT)
        }, MATCH_PARENT, WRAP_CONTENT)
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(12), 0, u(12), 0)
            val buttons = listOf(
                shuffle to 76,
                context.button(u, R.drawable.ic_skip_previous, R.string.previous, 16) { actions.previous() } to 88,
                play to 92,
                context.button(u, R.drawable.ic_skip_next, R.string.next, 16) { actions.next() } to 88,
                repeat to 76,
            )
            for ((button, size) in buttons) addView(FrameLayout(context).apply {
                addView(button, FrameLayout.LayoutParams(u(size), u(size), Gravity.CENTER))
            }, LayoutParams(0, MATCH_PARENT, 1f))
        }, MATCH_PARENT, u(100))
        addView(context.hairline(), LayoutParams(MATCH_PARENT, 1).apply { topMargin = u(8); marginStart = u(20); marginEnd = u(20) })
        addView(context.text(u, 22, bold = true).apply {
            setText(R.string.up_next)
            setPadding(u(24), u(14), u(24), u(10))
        }, MATCH_PARENT, WRAP_CONTENT)
        upNextList = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = upNext
            setHasFixedSize(true)
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(u(8), 0, u(8), u(8))
        }
        applyPerfTier()
        addView(upNextList, LayoutParams(MATCH_PARENT, 0, 1f))
        seek.onDrag = { position.text = time((it * duration).toLong()) }
    }

    fun applyPerfTier() {
        upNextList.setItemViewCacheSize(Perf.itemCacheSize)
        upNextList.recycledViewPool.setMaxRecycledViews(RowAdapter.SONG, Perf.poolCap(16))
        upNext.applyPerfTier()
    }

    fun open() {
        if (visibility == View.VISIBLE) return
        visibility = View.VISIBLE
        if (!Perf.allowAnimations) {
            translationY = 0f
            return
        }
        translationY = u(72).toFloat()
        animate().translationY(0f).setDuration(200).setInterpolator(DecelerateInterpolator(2.5f)).start()
    }

    fun show(player: Player) {
        val meta = player.mediaMetadata
        title.text = meta.title ?: context.getString(R.string.nothing_playing)
        artist.text = meta.artist ?: ""
        cover.cover(meta.artworkUri?.toString(), u(coverSize), u(18))
        play.showsPause(player)
        shuffle.setColorFilter(if (player.shuffleModeEnabled) Palette.ACCENT else Palette.SOFT)
        repeat.setImageResource(if (player.repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        repeat.setColorFilter(if (player.repeatMode != Player.REPEAT_MODE_OFF) Palette.ACCENT else Palette.SOFT)
        tick(player)
    }

    fun showNext(rows: List<Row>) { upNext.rows = rows }

    fun playingChanged() = upNext.playingChanged()

    fun showTint(color: Int) {
        if (lastTint == color) return
        lastTint = color
        background = gradientBox(color, 0xFF121214.toInt(), 0)
    }

    fun tick(player: Player) {
        duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
            ?: player.mediaMetadata.extras?.getInt("seconds")?.times(1000L) ?: 0L
        val loading = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
        position.setTextIfNew(if (loading) context.getString(R.string.loading) else time(player.currentPosition))
        length.setTextIfNew(if (duration > 0) time(duration) else "")
        seek.setFraction(if (duration > 0) player.currentPosition.toFloat() / duration else 0f)
    }

    fun showLiked(liked: Boolean) = like.showLiked(liked, Palette.SOFT)
}

@SuppressLint("ViewConstructor")
class MiniBar(context: Context, private val u: Units, actions: PlayerActions, onOpen: () -> Unit) : FrameLayout(context) {
    private val cover = ImageView(context)
    private val title = context.text(u, 22, bold = true)
    private val artist = context.text(u, 18, Palette.SOFT)
    private val play = context.button(u, R.drawable.ic_play, R.string.play, 18) { actions.togglePlay() }
    private val progress = View(context).apply {
        setBackgroundColor(Palette.TEXT)
        pivotX = 0f
        scaleX = 0f
    }
    private var lastTint = 0

    init {
        showTint(Palette.RAISED)
        clipToOutline = true
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(14), 0, u(8), 0)
            addView(cover, LinearLayout.LayoutParams(u(60), u(60)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(title, MATCH_PARENT, WRAP_CONTENT)
                addView(artist, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(4) })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(14) })
            addView(context.button(u, R.drawable.ic_skip_previous, R.string.previous, 18) { actions.previous() }, u(76), u(76))
            addView(play, u(76), u(76))
            addView(context.button(u, R.drawable.ic_skip_next, R.string.next, 18) { actions.next() }, u(76), u(76))
        }
        addView(row, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(progress, LayoutParams(MATCH_PARENT, u(3).coerceAtLeast(2), Gravity.BOTTOM))
        setOnClickListener { onOpen() }
    }

    fun show(player: Player) {
        visibility = if (player.mediaItemCount == 0) View.GONE else View.VISIBLE
        title.text = player.mediaMetadata.title ?: ""
        artist.text = player.mediaMetadata.artist ?: ""
        cover.cover(player.mediaMetadata.artworkUri?.toString(), u(60), u(10))
        play.showsPause(player)
        tick(player)
    }

    fun tick(player: Player) {
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
            ?: player.mediaMetadata.extras?.getInt("seconds")?.times(1000L) ?: 0L
        progress.scaleX = if (duration > 0) (player.currentPosition.toFloat() / duration).coerceIn(0f, 1f) else 0f
    }

    fun showTint(color: Int) {
        if (lastTint == color) return
        lastTint = color
        background = pressable(color, u(16), Palette.HAIRLINE)
    }
}

private fun ImageView.showsPause(player: Player) {
    val playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE
    setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    contentDescription = context.getString(if (playing) R.string.pause else R.string.play)
}

private fun TextView.setTextIfNew(value: String) {
    if (!android.text.TextUtils.equals(text, value)) text = value
}
