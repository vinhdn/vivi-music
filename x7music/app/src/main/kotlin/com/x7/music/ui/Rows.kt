package com.x7.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.x7.music.Perf
import com.x7.music.R
import com.x7.music.data.Card
import com.x7.music.data.Song

sealed interface Row {
    class Title(val text: String) : Row
    class SongLine(val song: Song, val onClick: () -> Unit) : Row
    /** [onSong] plays the card at an index; without it a card plays or opens by itself. */
    class Strip(val cards: List<Card>, val onSong: ((Int) -> Unit)? = null) : Row
    class Suggestion(val text: String) : Row

    /** The mix made for the driver, one touch away. */
    class Hero(val songs: List<Song>, val play: () -> Unit, val open: () -> Unit) : Row
    class Tile(val card: Card, val icon: Int? = null, val onClick: () -> Unit) : Row
    class Chips(val labels: List<Int>, val selected: Int, val onSelect: (Int) -> Unit) : Row

    /** Top of the page of an album, artist or playlist, and of the account. [saved] is null where there is no heart. */
    class Header(val card: Card, val buttons: List<Button>, val saved: Boolean? = null, val onSave: (Boolean) -> Unit = {}) : Row {
        class Button(val label: Int, val accent: Boolean = false, val onClick: () -> Unit)
    }

    /** Stands where a shelf will be. */
    data object Skeleton : Row
    class Message(val text: String, val action: Int? = null, val other: Int? = null, val onOther: () -> Unit = {}, val onClick: () -> Unit = {}) : Row
    class Actions(val play: () -> Unit, val shuffle: () -> Unit) : Row
}

interface RowActions {
    val playingId: String?
    fun openCard(card: Card)
    fun songMenu(song: Song)
    fun isLiked(id: String): Boolean
    fun setLiked(song: Song, value: Boolean)
    fun tint(url: String?, found: (Int) -> Unit)
    fun suggestion(text: String)
}

/** Every page is one list of these rows, so that nothing off screen is ever laid out. */
class RowAdapter(private val u: Units, private val actions: RowActions, private val dim: Int = Palette.DIM) : RecyclerView.Adapter<RowAdapter.Holder>() {
    private val cardPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, Perf.poolCap(24)) }

    fun applyPerfTier() {
        cardPool.setMaxRecycledViews(0, Perf.poolCap(24))
    }

    var rows: List<Row> = emptyList()
        @SuppressLint("NotifyDataSetChanged")
        set(value) {
            if (field === value) return
            field = value
            notifyDataSetChanged()
        }

    /** Another song plays, or a heart changed: only colours and hearts are done again. */
    fun playingChanged() = notifyItemRangeChanged(0, itemCount, PLAYING)

    abstract class Holder(view: View) : RecyclerView.ViewHolder(view) {
        abstract fun bind(row: Row)
        open fun playingChanged() = Unit
    }

    override fun getItemCount() = rows.size

    override fun getItemViewType(position: Int) = when (rows[position]) {
        is Row.Title -> 0
        is Row.SongLine -> SONG
        is Row.Strip -> 2
        is Row.Suggestion -> 3
        is Row.Message -> 4
        is Row.Actions -> 5
        is Row.Hero -> 6
        is Row.Tile -> TILE
        is Row.Chips -> 8
        is Row.Header -> 9
        Row.Skeleton -> 10
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val c = parent.context
        return when (viewType) {
            0 -> TitleHolder(c)
            SONG -> SongHolder(c)
            2 -> StripHolder(c)
            3 -> SuggestionHolder(c)
            4 -> MessageHolder(c)
            5 -> ActionsHolder(c)
            6 -> HeroHolder(c)
            TILE -> TileHolder(c)
            8 -> ChipsHolder(c)
            9 -> HeaderHolder(c)
            else -> SkeletonHolder(c)
        }
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: List<Any>) =
        if (PLAYING in payloads) holder.playingChanged() else holder.bind(rows[position])

    private fun <T : View> T.sized(height: Int): T = apply {
        layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, height)
    }

    private inner class TitleHolder(c: Context) : Holder(c.text(u, 27, bold = true).apply {
        gravity = Gravity.BOTTOM
        setPadding(u(16), 0, u(16), u(12))
    }.sized(u(72))) {
        override fun bind(row: Row) { (itemView as TextView).text = (row as Row.Title).text }
    }

    private inner class SongHolder(c: Context) : Holder(LinearLayout(c).sized(u(88))) {
        private val image = ImageView(c)
        private val title = c.text(u, 23)
        private val artist = c.text(u, 18, dim)
        private val duration = c.text(u, 18, dim)
        private val heart = c.button(u, R.drawable.ic_favorite_border, R.string.like, 18) { heart ->
            line?.song?.let { song ->
                actions.setLiked(song, !actions.isLiked(song.id))
                heart.pop()
            }
        }
        private var line: Row.SongLine? = null
        private var wasPlaying = false

        init {
            (itemView as LinearLayout).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), 0, u(4), 0)
                background = pressable(0, u(14))
                isFocusable = true
                addView(image, LinearLayout.LayoutParams(u(64), u(64)))
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(title, MATCH_PARENT, WRAP_CONTENT)
                    addView(artist, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(7) })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(16); marginEnd = u(12) })
                addView(duration, WRAP_CONTENT, WRAP_CONTENT)
                addView(heart, LinearLayout.LayoutParams(u(68), u(68)).apply { marginStart = u(4) })
                setOnClickListener { line?.onClick?.invoke() }
                setOnLongClickListener { line?.let { actions.songMenu(it.song) }; true }
            }
        }

        override fun bind(row: Row) {
            val song = (row as Row.SongLine).also { line = it }.song
            title.text = song.title
            artist.text = song.artist
            duration.text = song.seconds?.let { time(it * 1000L) }.orEmpty()
            image.cover(song.thumbnail, u(64), u(8))
            playingChanged()
        }

        override fun playingChanged() {
            val playing = line?.song?.id == actions.playingId
            title.setTextColor(if (playing) Palette.ACCENT else Palette.TEXT)
            if (playing != wasPlaying) {
                wasPlaying = playing
                itemView.background = pressable(if (playing) Palette.ACCENT_SOFT else 0, u(14))
            }
            heart.showLiked(line?.song?.id?.let(actions::isLiked) == true, dim)
        }
    }

    private inner class HeroHolder(c: Context) : Holder(FrameLayout(c).sized(u(228))) {
        private val covers = List(3) { ImageView(c) }
        private val artists = c.text(u, 20, Palette.SOFT, lines = 2)
        private val card = LinearLayout(c)
        private var hero: Row.Hero? = null
        private var bgColor = 0

        private fun setCardColor(color: Int) {
            if (bgColor == color) return
            bgColor = color
            val r = u(22)
            card.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), box(Palette.PRESSED, r, Palette.HAIRLINE))
                addState(intArrayOf(android.R.attr.state_focused), box(Palette.PRESSED, r, Palette.HAIRLINE))
                addState(intArrayOf(), gradientBox(color, 0xFF1C1D22.toInt(), r, GradientDrawable.Orientation.TL_BR, Palette.HAIRLINE))
            }
        }

        init {
            (itemView as FrameLayout).addView(card, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
                setMargins(u(16), u(12), 0, 0)
            })
            card.gravity = Gravity.CENTER_VERTICAL
            card.setPadding(u(24), 0, u(24), 0)
            card.isFocusable = true
            card.setOnClickListener { hero?.open?.invoke() }
            card.addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(c.text(u, 32, bold = true).apply { setText(R.string.for_you) }, MATCH_PARENT, WRAP_CONTENT)
                addView(artists, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(8) })
                addView(c.pill(u, R.string.play_now, accent = true) { hero?.play?.invoke() },
                    LinearLayout.LayoutParams(WRAP_CONTENT, u(64)).apply { topMargin = u(16) })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = u(16) })
            // Like records leaning on each other, the first in front.
            card.addView(FrameLayout(c).apply {
                for ((i, cover) in covers.withIndex().reversed()) {
                    addView(cover, FrameLayout.LayoutParams(u(SIZES[i]), u(SIZES[i]), Gravity.CENTER_VERTICAL).apply { marginStart = u(OFFSETS[i]) })
                }
            }, LinearLayout.LayoutParams(u(OFFSETS[2] + SIZES[2]), MATCH_PARENT))
        }

        override fun bind(row: Row) {
            val hero = (row as Row.Hero).also { hero = it }
            artists.text = hero.songs.map { it.artist.substringBefore(",") }.distinct().take(5).joinToString(", ")
            covers.forEachIndexed { i, view -> view.cover(hero.songs.getOrNull(i)?.thumbnail, u(SIZES[i]), u(12)) }
            setCardColor(Palette.RAISED)
            actions.tint(hero.songs.firstOrNull()?.thumbnail) { if (this.hero === hero) setCardColor(it) }
        }
    }

    private inner class TileHolder(c: Context) : Holder(FrameLayout(c).sized(u(92))) {
        private val image = ImageView(c)
        private val title = c.text(u, 20, bold = true, lines = 2)
        private var tile: Row.Tile? = null

        init {
            (itemView as FrameLayout).addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = pressable(Palette.SURFACE, u(14), Palette.HAIRLINE)
                isFocusable = true
                addView(image, u(80), u(80))
                addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(16); marginEnd = u(12) })
                setOnClickListener { tile?.onClick?.invoke() }
                setOnLongClickListener { tile?.card?.takeIf { it.kind == Card.Kind.SONG }?.let { actions.songMenu(it.toSong()) }; true }
            }, FrameLayout.LayoutParams(MATCH_PARENT, u(80), Gravity.CENTER_VERTICAL).apply { marginStart = u(16) })
        }

        override fun bind(row: Row) {
            val tile = (row as Row.Tile).also { tile = it }
            title.text = tile.card.title
            if (tile.icon != null) {
                image.sign(tile.icon, u(14), u(24))
            } else {
                image.setPadding(0, 0, 0, 0)
                image.clearColorFilter()
                image.background = null
                image.cover(tile.card.thumbnail, u(80), u(if (tile.card.kind == Card.Kind.ARTIST) 40 else 14))
            }
            playingChanged()
        }

        override fun playingChanged() {
            val playing = tile?.card?.let { it.kind == Card.Kind.SONG && it.id == actions.playingId } == true
            title.setTextColor(if (playing) Palette.ACCENT else Palette.TEXT)
        }
    }

    private inner class ChipsHolder(c: Context) : Holder(HorizontalScrollView(c).sized(u(88))) {
        private val chips = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        private var lastLabels: List<Int> = emptyList()
        private var lastSelected = -1
        private var onSelect: (Int) -> Unit = {}

        init {
            (itemView as HorizontalScrollView).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                clipToPadding = false
                setPadding(u(16), 0, u(16), 0)
                addView(chips, WRAP_CONTENT, MATCH_PARENT)
            }
        }

        override fun bind(row: Row) {
            row as Row.Chips
            onSelect = row.onSelect
            if (lastLabels != row.labels) {
                lastLabels = row.labels
                lastSelected = -1
                chips.removeAllViews()
                row.labels.forEachIndexed { i, label ->
                    chips.addView(chips.context.pill(u, label) { onSelect(i) },
                        LinearLayout.LayoutParams(WRAP_CONTENT, u(64)).apply { marginEnd = u(12) })
                }
            }
            if (lastSelected != row.selected) {
                lastSelected = row.selected
                for (i in 0 until chips.childCount) {
                    val view = chips.getChildAt(i) as TextView
                    val active = i == row.selected
                    view.background = pressable(if (active) Palette.TEXT else Palette.RAISED, u(32), if (active) 0 else Palette.HAIRLINE)
                    view.setTextColor(if (active) Palette.ON_LIGHT else Palette.TEXT)
                }
            }
        }
    }

    private inner class HeaderHolder(c: Context) : Holder(LinearLayout(c).sized(u(236))) {
        private val image = ImageView(c)
        private val title = c.text(u, 32, bold = true, lines = 2)
        private val subtitle = c.text(u, 20, Palette.DIM, lines = 2)
        private val buttons = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }

        init {
            (itemView as LinearLayout).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), 0, u(16), 0)
                addView(image, LinearLayout.LayoutParams(u(HEADER), u(HEADER)))
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(title, MATCH_PARENT, WRAP_CONTENT)
                    addView(subtitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(8) })
                    addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, u(68)).apply { topMargin = u(16) })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(24) })
            }
        }

        override fun bind(row: Row) {
            val header = row as Row.Header
            title.text = header.card.title
            subtitle.text = header.card.subtitle
            subtitle.visibility = if (header.card.subtitle.isEmpty()) View.GONE else View.VISIBLE
            image.cover(header.card.thumbnail, u(HEADER), u(if (header.card.kind == Card.Kind.ARTIST) HEADER / 2 else 16))
            buttons.removeAllViews()
            for (b in header.buttons) buttons.addView(buttons.context.pill(u, b.label, b.accent, b.onClick),
                LinearLayout.LayoutParams(WRAP_CONTENT, u(64)).apply { marginEnd = u(12) })
            var saved = header.saved ?: return
            buttons.addView(buttons.context.button(u, R.drawable.ic_favorite_border, R.string.like, 18) { heart ->
                saved = !saved
                (heart as ImageView).showLiked(saved)
                heart.pop()
                header.onSave(saved)
            }.apply { showLiked(saved) }, u(68), u(68))
        }
    }

    /** Still shapes; a shimmer would keep the GPU busy just when the page is being made. */
    private inner class SkeletonHolder(c: Context) : Holder(LinearLayout(c).sized(u(72 + CARD + 84))) {
        init {
            (itemView as LinearLayout).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(u(16), u(32), 0, 0)
                addView(View(c).apply { background = box(Palette.SURFACE, u(8), Palette.HAIRLINE) }, u(220), u(28))
                addView(LinearLayout(c).apply {
                    repeat(8) { addView(View(c).apply { background = box(Palette.SURFACE, u(12), Palette.HAIRLINE) },
                        LinearLayout.LayoutParams(u(CARD), u(CARD)).apply { marginEnd = u(16) }) }
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = u(20) })
            }
        }

        override fun bind(row: Row) = Unit
    }

    private inner class StripHolder(c: Context) : Holder(RecyclerView(c).sized(u(CARD + 84))) {
        private val cards = CardAdapter()
        private var lastCards: List<Card>? = null

        init {
            (itemView as RecyclerView).apply {
                layoutManager = LinearLayoutManager(c, LinearLayoutManager.HORIZONTAL, false).apply {
                    initialPrefetchItemCount = 7
                    recycleChildrenOnDetach = true
                }
                setRecycledViewPool(cardPool)
                setHasFixedSize(true)
                itemAnimator = null
                overScrollMode = View.OVER_SCROLL_NEVER
                clipToPadding = false
                setPadding(u(8), 0, u(8), 0)
                adapter = cards
            }
        }

        override fun bind(row: Row) {
            row as Row.Strip
            cards.onSong = row.onSong
            val changed = lastCards !== row.cards
            lastCards = row.cards
            cards.cards = row.cards
            if (changed) (itemView as RecyclerView).scrollToPosition(0)
        }

        override fun playingChanged() = cards.notifyItemRangeChanged(0, cards.itemCount, PLAYING)
    }

    private inner class CardAdapter : RecyclerView.Adapter<CardHolder>() {
        var onSong: ((Int) -> Unit)? = null
        var cards: List<Card> = emptyList()
            @SuppressLint("NotifyDataSetChanged")
            set(value) {
                if (field === value) return
                field = value
                notifyDataSetChanged()
            }

        override fun getItemCount() = cards.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = CardHolder(parent.context)
        override fun onBindViewHolder(holder: CardHolder, position: Int) = holder.bind(cards[position], onSong)
        override fun onBindViewHolder(holder: CardHolder, position: Int, payloads: List<Any>) =
            if (PLAYING in payloads) holder.playingChanged() else holder.bind(cards[position], onSong)
    }

    private inner class CardHolder(c: Context) : RecyclerView.ViewHolder(LinearLayout(c)) {
        private val image = ImageView(c)
        private val title = c.text(u, 20)
        private val subtitle = c.text(u, 17, Palette.DIM)
        private var card: Card? = null
        private var onSong: ((Int) -> Unit)? = null

        init {
            (itemView as LinearLayout).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(u(CARD + 16), MATCH_PARENT)
                setPadding(u(8), u(8), u(8), 0)
                background = pressable(0, u(14))
                isFocusable = true
                addView(image, LinearLayout.LayoutParams(u(CARD), u(CARD)))
                addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(10) })
                addView(subtitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(5) })
                setOnClickListener { onSong?.invoke(bindingAdapterPosition.coerceAtLeast(0)) ?: card?.let(actions::openCard) }
                setOnLongClickListener { card?.takeIf { it.kind == Card.Kind.SONG }?.let { actions.songMenu(it.toSong()) }; true }
            }
        }

        fun bind(next: Card, onSong: ((Int) -> Unit)?) {
            this.onSong = onSong
            card = next
            title.text = next.title
            subtitle.text = next.subtitle
            image.cover(next.thumbnail, u(CARD), u(if (next.kind == Card.Kind.ARTIST) CARD / 2 else 12))
            playingChanged()
        }

        fun playingChanged() = title.setTextColor(if (card?.id == actions.playingId) Palette.ACCENT else Palette.TEXT)
    }

    private inner class SuggestionHolder(c: Context) : Holder(c.text(u, 24).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(u(24), 0, u(24), 0)
        background = pressable(0, u(14))
        isFocusable = true
    }.sized(u(72))) {
        override fun bind(row: Row) {
            val text = (row as Row.Suggestion).text
            (itemView as TextView).text = text
            itemView.setOnClickListener { actions.suggestion(text) }
        }
    }

    private inner class MessageHolder(c: Context) : Holder(LinearLayout(c).sized(u(260))) {
        private val message = c.text(u, 24, dim, lines = 3).apply { gravity = Gravity.CENTER }
        private val action = c.pill(u, R.string.retry) { row?.onClick?.invoke() }
        private val other = c.pill(u, R.string.retry) { row?.onOther?.invoke() }
        private var row: Row.Message? = null

        init {
            (itemView as LinearLayout).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(message, WRAP_CONTENT, WRAP_CONTENT)
                addView(LinearLayout(c).apply {
                    addView(action, WRAP_CONTENT, u(64))
                    addView(other, LinearLayout.LayoutParams(WRAP_CONTENT, u(64)).apply { marginStart = u(12) })
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = u(24) })
            }
        }

        override fun bind(row: Row) {
            this.row = row as Row.Message
            message.text = row.text
            action.visibility = if (row.action == null) View.GONE else View.VISIBLE
            row.action?.let(action::setText)
            other.visibility = if (row.other == null) View.GONE else View.VISIBLE
            row.other?.let(other::setText)
        }
    }

    private inner class ActionsHolder(c: Context) : Holder(LinearLayout(c).sized(u(84))) {
        private var row: Row.Actions? = null

        init {
            (itemView as LinearLayout).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), 0, 0, 0)
                addView(c.pill(u, R.string.play_all, accent = true) { row?.play?.invoke() }, WRAP_CONTENT, u(64))
                addView(c.pill(u, R.string.shuffle) { row?.shuffle?.invoke() },
                    LinearLayout.LayoutParams(WRAP_CONTENT, u(64)).apply { marginStart = u(16) })
            }
        }

        override fun bind(row: Row) { this.row = row as Row.Actions }
    }

    companion object {
        const val SONG = 1
        const val TILE = 7
        private const val CARD = 168
        private const val HEADER = 196
        private val SIZES = listOf(168, 140, 112)
        private val OFFSETS = listOf(0, 72, 134)
        private val PLAYING = Any()
    }
}
