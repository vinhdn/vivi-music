package com.x7.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.x7.music.R
import com.x7.music.data.Card
import com.x7.music.data.Song

sealed interface Row {
    class Title(val text: String) : Row
    class SongLine(val song: Song, val onClick: () -> Unit) : Row
    /** [onSong] plays the card at an index; without it a card plays or opens by itself. */
    class Strip(val cards: List<Card>, val onSong: ((Int) -> Unit)? = null) : Row
    class Suggestion(val text: String) : Row
    class Message(val text: String, val action: Int? = null, val onClick: () -> Unit = {}) : Row
    class Actions(val play: () -> Unit, val shuffle: () -> Unit) : Row
}

interface RowActions {
    val playingId: String?
    fun openCard(card: Card)
    fun songMenu(song: Song)
    fun suggestion(text: String)
}

/** Every page is one list of these rows, so that nothing off screen is ever laid out. */
class RowAdapter(private val u: Units, private val actions: RowActions) : RecyclerView.Adapter<RowAdapter.Holder>() {
    private val cardPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 24) }

    var rows: List<Row> = emptyList()
        @SuppressLint("NotifyDataSetChanged")
        set(value) {
            field = value
            notifyDataSetChanged()
        }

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
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val c = parent.context
        return when (viewType) {
            0 -> TitleHolder(c)
            SONG -> SongHolder(c)
            2 -> StripHolder(c)
            3 -> SuggestionHolder(c)
            4 -> MessageHolder(c)
            else -> ActionsHolder(c)
        }
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: List<Any>) =
        if (PLAYING in payloads) holder.playingChanged() else holder.bind(rows[position])

    private fun <T : View> T.sized(height: Int): T = apply {
        layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, height)
    }

    private inner class TitleHolder(c: Context) : Holder(c.text(u, 26, bold = true).apply {
        gravity = Gravity.BOTTOM
        setPadding(u(16), 0, u(16), u(10))
    }.sized(u(58))) {
        override fun bind(row: Row) { (itemView as TextView).text = (row as Row.Title).text }
    }

    private inner class SongHolder(c: Context) : Holder(LinearLayout(c).sized(u(88))) {
        private val image = ImageView(c)
        private val title = c.text(u, 23)
        private val artist = c.text(u, 18, Palette.DIM)
        private val duration = c.text(u, 18, Palette.DIM)
        private var line: Row.SongLine? = null

        init {
            (itemView as LinearLayout).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), 0, u(16), 0)
                background = pressable(0, u(14))
                isFocusable = true
                addView(image, LinearLayout.LayoutParams(u(64), u(64)))
                addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(title, MATCH_PARENT, WRAP_CONTENT)
                    addView(artist, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(7) })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(16); marginEnd = u(12) })
                addView(duration, WRAP_CONTENT, WRAP_CONTENT)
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
            title.setTextColor(if (line?.song?.id == actions.playingId) Palette.ACCENT else Palette.TEXT)
        }
    }

    private inner class StripHolder(c: Context) : Holder(RecyclerView(c).sized(u(CARD + 84))) {
        private val cards = CardAdapter()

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
            cards.onSong = (row as Row.Strip).onSong
            cards.cards = row.cards
            (itemView as RecyclerView).scrollToPosition(0)
        }

        override fun playingChanged() = cards.notifyItemRangeChanged(0, cards.itemCount, PLAYING)
    }

    private inner class CardAdapter : RecyclerView.Adapter<CardHolder>() {
        var onSong: ((Int) -> Unit)? = null
        var cards: List<Card> = emptyList()
            @SuppressLint("NotifyDataSetChanged")
            set(value) {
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
        private val message = c.text(u, 24, Palette.DIM, lines = 3).apply { gravity = Gravity.CENTER }
        private val action = c.pill(u, R.string.retry) { row?.onClick?.invoke() }
        private var row: Row.Message? = null

        init {
            (itemView as LinearLayout).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(message, WRAP_CONTENT, WRAP_CONTENT)
                addView(action, LinearLayout.LayoutParams(WRAP_CONTENT, u(64)).apply { topMargin = u(24) })
            }
        }

        override fun bind(row: Row) {
            this.row = row as Row.Message
            message.text = row.text
            action.visibility = if (row.action == null) View.GONE else View.VISIBLE
            row.action?.let(action::setText)
        }
    }

    private inner class ActionsHolder(c: Context) : Holder(LinearLayout(c).sized(u(84))) {
        private var row: Row.Actions? = null

        init {
            (itemView as LinearLayout).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), 0, 0, 0)
                addView(c.pill(u, R.string.play_all) { row?.play?.invoke() }, WRAP_CONTENT, u(64))
                addView(c.pill(u, R.string.shuffle) { row?.shuffle?.invoke() },
                    LinearLayout.LayoutParams(WRAP_CONTENT, u(64)).apply { marginStart = u(16) })
            }
        }

        override fun bind(row: Row) { this.row = row as Row.Actions }
    }

    companion object {
        const val SONG = 1
        private const val CARD = 168
        private val PLAYING = Any()
    }
}
