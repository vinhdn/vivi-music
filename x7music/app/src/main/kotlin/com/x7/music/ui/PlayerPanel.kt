package com.x7.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.media3.common.C
import androidx.media3.common.Player
import com.x7.music.R

interface PlayerActions {
    fun togglePlay()
    fun previous()
    fun next()
    fun seekTo(ms: Long)
    fun toggleShuffle()
    fun cycleRepeat()
    fun toggleLike()
    fun openQueue()
}

/** The song playing with its buttons: always in view on the wide screen, opened from [MiniBar] in a narrow pane. */
@SuppressLint("ViewConstructor")
class PlayerPanel(
    context: Context, private val u: Units, private val actions: PlayerActions, onClose: (() -> Unit)?,
) : LinearLayout(context) {
    private val cover = ImageView(context)
    private val title = context.text(u, 28, bold = true, lines = 2).apply { gravity = Gravity.CENTER }
    private val artist = context.text(u, 21, Palette.DIM).apply { gravity = Gravity.CENTER }
    private val position = context.text(u, 18, Palette.DIM)
    private val length = context.text(u, 18, Palette.DIM)
    private val coverSize = if (onClose == null) 268 else 230
    private var duration = 0L
    private val seek = SeekView(context, u) { actions.seekTo((it * duration).toLong()) }
    private val play = context.button(u, R.drawable.ic_play, R.string.play, 26, Palette.ACCENT) { actions.togglePlay() }
    private val like = context.button(u, R.drawable.ic_favorite_border, R.string.like, 20) { actions.toggleLike() }
    private val shuffle = context.button(u, R.drawable.ic_shuffle, R.string.shuffle, 20) { actions.toggleShuffle() }
    private val repeat = context.button(u, R.drawable.ic_repeat, R.string.repeat, 20) { actions.cycleRepeat() }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(Palette.SURFACE)
        setPadding(u(24), u(12), u(24), u(12))
        isClickable = true
        val picture = LayoutParams(u(coverSize), u(coverSize))
        if (onClose == null) addView(cover, picture) else addView(android.widget.FrameLayout(context).apply {
            addView(cover, android.widget.FrameLayout.LayoutParams(u(coverSize), u(coverSize), Gravity.CENTER))
            addView(context.button(u, R.drawable.ic_back, R.string.back, 20) { onClose() }, u(76), u(76))
        }, MATCH_PARENT, u(coverSize))
        addView(title, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(16) })
        addView(artist, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(8) })
        addView(seek, LayoutParams(MATCH_PARENT, u(48)).apply { topMargin = u(8) })
        addView(LinearLayout(context).apply {
            setPadding(u(14), 0, u(14), 0)
            addView(position, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(length, WRAP_CONTENT, WRAP_CONTENT)
        }, MATCH_PARENT, WRAP_CONTENT)
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER
            val side = LayoutParams(u(96), u(96))
            addView(context.button(u, R.drawable.ic_skip_previous, R.string.previous, 20) { actions.previous() }, side)
            addView(play, LayoutParams(u(96), u(96)).apply { marginStart = u(28); marginEnd = u(28) })
            addView(context.button(u, R.drawable.ic_skip_next, R.string.next, 20) { actions.next() }, LayoutParams(u(96), u(96)))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(4) })
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER
            for (b in listOf(like, shuffle, repeat, context.button(u, R.drawable.ic_queue_music, R.string.queue, 20) { actions.openQueue() })) {
                addView(b, LayoutParams(u(76), u(76)).apply { marginStart = u(10); marginEnd = u(10) })
            }
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(4) })
        seek.onDrag = { position.text = time((it * duration).toLong()) }
    }

    fun show(player: Player) {
        val meta = player.mediaMetadata
        title.text = meta.title ?: context.getString(R.string.nothing_playing)
        artist.text = meta.artist ?: ""
        cover.cover(meta.artworkUri?.toString(), u(coverSize), u(16))
        play.showsPause(player)
        shuffle.setColorFilter(if (player.shuffleModeEnabled) Palette.ACCENT else Palette.DIM)
        repeat.setImageResource(if (player.repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        repeat.setColorFilter(if (player.repeatMode != Player.REPEAT_MODE_OFF) Palette.ACCENT else Palette.DIM)
        tick(player)
    }

    fun tick(player: Player) {
        duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
            ?: player.mediaMetadata.extras?.getInt("seconds")?.times(1000L) ?: 0L
        val loading = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
        position.setTextIfNew(if (loading) context.getString(R.string.loading) else time(player.currentPosition))
        length.setTextIfNew(if (duration > 0) time(duration) else "")
        seek.setFraction(if (duration > 0) player.currentPosition.toFloat() / duration else 0f)
    }

    fun showLiked(liked: Boolean) {
        like.setImageResource(if (liked) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        like.setColorFilter(if (liked) Palette.ACCENT else Palette.DIM)
    }
}

@SuppressLint("ViewConstructor")
class MiniBar(context: Context, private val u: Units, actions: PlayerActions, onOpen: () -> Unit) : LinearLayout(context) {
    private val cover = ImageView(context)
    private val title = context.text(u, 22)
    private val artist = context.text(u, 18, Palette.DIM)
    private val play = context.button(u, R.drawable.ic_play, R.string.play, 18) { actions.togglePlay() }

    init {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(u(16), 0, u(8), 0)
        background = pressable(Palette.SURFACE, 0)
        addView(cover, LayoutParams(u(68), u(68)))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            addView(title, MATCH_PARENT, WRAP_CONTENT)
            addView(artist, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(6) })
        }, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(16) })
        addView(context.button(u, R.drawable.ic_skip_previous, R.string.previous, 18) { actions.previous() }, u(80), u(80))
        addView(play, u(80), u(80))
        addView(context.button(u, R.drawable.ic_skip_next, R.string.next, 18) { actions.next() }, u(80), u(80))
        setOnClickListener { onOpen() }
    }

    fun show(player: Player) {
        visibility = if (player.mediaItemCount == 0) View.GONE else View.VISIBLE
        title.text = player.mediaMetadata.title ?: ""
        artist.text = player.mediaMetadata.artist ?: ""
        cover.cover(player.mediaMetadata.artworkUri?.toString(), u(68), u(8))
        play.showsPause(player)
    }
}

private fun ImageView.showsPause(player: Player) {
    val playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE
    setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    contentDescription = context.getString(if (playing) R.string.pause else R.string.play)
}

private fun android.widget.TextView.setTextIfNew(value: String) {
    if (!android.text.TextUtils.equals(text, value)) text = value
}
