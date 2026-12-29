package com.x7.music

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.Parcelable
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.x7.music.data.Card
import com.x7.music.data.Catalog
import com.x7.music.data.Library
import com.x7.music.data.Recommender
import com.x7.music.data.Shelf
import com.x7.music.data.Song
import com.x7.music.data.toCard
import com.x7.music.data.toMediaItem
import com.x7.music.data.toSong
import com.x7.music.player.PlayerService
import com.x7.music.ui.MiniBar
import com.x7.music.ui.Palette
import com.x7.music.ui.PlayerActions
import com.x7.music.ui.PlayerPanel
import com.x7.music.ui.Row
import com.x7.music.ui.RowActions
import com.x7.music.ui.RowAdapter
import com.x7.music.ui.Units
import com.x7.music.ui.VoiceOverlay
import com.x7.music.ui.box
import com.x7.music.ui.button
import com.x7.music.ui.pressable
import com.x7.music.ui.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** The only window: buttons on the left, the page in the middle, the song playing on the right. */
@OptIn(UnstableApi::class)
class MainActivity : Activity(), RowActions, PlayerActions {
    private val scope = MainScope()

    /** What a page shows, kept apart from its views so that it survives a change of the window's size. */
    private class Page(val title: String?, val load: suspend (Page) -> Unit) {
        var rows: List<Row> = emptyList()
        var job: Job? = null
        var scroll: Parcelable? = null
    }

    private val home = Page(null) { page -> loadHome(page) }
    private val search = Page(null) { page -> page.show(hint(R.string.search_hint_page)) }
    private val library = Page(null) { page -> loadLibrary(page) }
    private val opened = ArrayDeque<Page>()
    private var tab = home
    private var queue: Page? = null
    private val current: Page get() = opened.lastOrNull() ?: tab

    private lateinit var u: Units
    private lateinit var root: FrameLayout
    private lateinit var list: RecyclerView
    private lateinit var adapter: RowAdapter
    private lateinit var searchBar: View
    private lateinit var searchField: EditText
    private lateinit var pageBar: View
    private lateinit var pageTitle: TextView
    private lateinit var panel: PlayerPanel
    private var mini: MiniBar? = null
    private var wide = true
    private var tabButtons: Map<Page, ImageView> = emptyMap()
    private var voice: VoiceOverlay? = null

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val waiting = ArrayList<(MediaController) -> Unit>()
    private var resumeAfterVoice = false
    private var playHeard = true
    private var ticker: Job? = null
    private var typing: Job? = null
    private var liked = false
    private var visible = false
    override var playingId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        live = this
        build()
        select(home)
        connect()
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        current.scroll = list.layoutManager?.onSaveInstanceState()
        closeVoice()
        build()
        render(current)
        showPlayer()
        panel.showLiked(liked)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        showPlayer()
        if (current === library || current === home && homeIsOld()) refresh(current)
    }

    override fun onStop() {
        visible = false
        ticker?.cancel()
        closeVoice()
        super.onStop()
    }

    override fun onDestroy() {
        if (live === this) live = null
        scope.cancel()
        controllerFuture?.let(MediaController::releaseFuture)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            voice != null -> closeVoice()
            mini != null && panel.visibility == View.VISIBLE -> panel.visibility = View.GONE
            opened.isNotEmpty() -> back()
            tab !== home -> select(home)
            else -> moveTaskToBack(true)
        }
    }

    // region Layout

    private fun build() {
        val config = resources.configuration
        val density = resources.displayMetrics.density
        val width = config.screenWidthDp * density
        val height = config.screenHeightDp * density
        // A pane of the car's launcher can be tall and narrow: there the width decides the size.
        u = Units(minOf(height / 720f, width / 760f))
        wide = width / height > 1.9f

        adapter = RowAdapter(u, this)
        list = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(context, if (wide) 2 else 1).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int) =
                        if (this@MainActivity.adapter.getItemViewType(position) == RowAdapter.SONG) 1 else spanCount
                }
            }
            adapter = this@MainActivity.adapter
            setHasFixedSize(true)
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(u(8), 0, u(8), u(16))
            recycledViewPool.setMaxRecycledViews(RowAdapter.SONG, 20)
        }
        panel = PlayerPanel(this, u, this, onClose = if (wide) null else ({ panel.visibility = View.GONE }))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchBar(), MATCH_PARENT, u(92))
            addView(pageBar(), MATCH_PARENT, u(92))
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        val main = if (wide) LinearLayout(this).apply {
            mini = null
            addView(navigation(vertical = true), u(112), MATCH_PARENT)
            addView(content, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(panel, u(500), MATCH_PARENT)
        } else LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            mini = MiniBar(context, u, this@MainActivity) { panel.visibility = View.VISIBLE }
            addView(FrameLayout(context).apply {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                    addView(mini, MATCH_PARENT, u(88))
                }, MATCH_PARENT, MATCH_PARENT)
                addView(panel, MATCH_PARENT, MATCH_PARENT)
                panel.visibility = View.GONE
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(navigation(vertical = false), MATCH_PARENT, u(80))
        }
        root = FrameLayout(this).apply {
            // Takes the focus that the search field would get by itself, and with it the keyboard.
            isFocusableInTouchMode = true
            addView(main, MATCH_PARENT, MATCH_PARENT)
            // In a square pane the microphone floats above every page, the song playing included.
            if (!wide) addView(micButton(16), FrameLayout.LayoutParams(u(80), u(80), Gravity.TOP or Gravity.END).apply {
                topMargin = u(6)
                marginEnd = u(12)
            })
        }
        setContentView(root)
    }

    private fun navigation(vertical: Boolean) = LinearLayout(this).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setBackgroundColor(Palette.SURFACE)
        fun params() = if (vertical) {
            LinearLayout.LayoutParams(u(92), u(92)).apply { topMargin = u(12); bottomMargin = u(12) }
        } else {
            LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
        }
        fun tabButton(page: Page, icon: Int, label: Int) =
            button(u, icon, label, if (vertical) 24 else 18) { select(page) }.also { addView(it, params()) }
        tabButtons = mapOf(
            home to tabButton(home, R.drawable.ic_home, R.string.home),
            search to tabButton(search, R.drawable.ic_search, R.string.search),
            library to tabButton(library, R.drawable.ic_library, R.string.library),
        )
        if (vertical) addView(micButton(24), params())
    }

    private fun micButton(padding: Int) =
        button(u, R.drawable.ic_mic, R.string.voice, padding, Palette.ACCENT) { startVoice(play = true) }

    private fun searchBar(): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(u(20), u(12), u(if (wide) 20 else MIC_ROOM), u(8))
        val old = if (::searchField.isInitialized) searchField.text.toString() else ""
        searchField = EditText(context).apply {
            background = box(Palette.RAISED, u(34))
            setPadding(u(28), 0, u(28), 0)
            setTextColor(Palette.TEXT)
            setHintTextColor(Palette.DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, u(24).toFloat())
            setHint(R.string.search_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            setText(old)
            setOnFocusChangeListener { _, focused -> if (focused && current !== search) select(search) }
            setOnEditorActionListener { _, _, _ -> runSearch(text.toString()); true }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable) { if (hasFocus()) suggest(s.toString()) }
            })
        }
        addView(searchField, LinearLayout.LayoutParams(0, u(68), 1f))
        addView(button(u, R.drawable.ic_close, R.string.clear, 20) {
            searchField.setText("")
            focusSearch()
        }, LinearLayout.LayoutParams(u(72), u(72)).apply { marginStart = u(8) })
        searchBar = this
    }

    private fun pageBar(): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(u(12), 0, u(if (wide) 20 else MIC_ROOM), 0)
        addView(button(u, R.drawable.ic_back, R.string.back, 20) { back() }, u(72), u(72))
        pageTitle = text(u, 28, bold = true)
        addView(pageTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = u(12) })
        pageBar = this
    }

    // endregion

    // region Pages

    private fun select(page: Page) {
        leave()
        opened.forEach { it.job?.cancel() }
        opened.clear()
        val again = tab === page
        tab = page
        if (again) page.scroll = null
        if (page.rows.isEmpty() || page === library || page === home && homeIsOld()) refresh(page)
        render(page)
        if (page === search && (searchField.text.isEmpty() || searchField.hasFocus())) focusSearch() else hideKeyboard()
    }

    private fun open(page: Page) {
        leave()
        opened.addLast(page)
        refresh(page)
        render(page)
        hideKeyboard()
    }

    private fun back() {
        opened.removeLastOrNull()?.let { it.job?.cancel(); if (it === queue) queue = null }
        render(current)
    }

    private fun leave() {
        current.scroll = list.layoutManager?.onSaveInstanceState()
        mini?.let { panel.visibility = View.GONE }
    }

    private fun refresh(page: Page) {
        page.job?.cancel()
        page.job = scope.launch {
            try {
                page.load(page)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "page failed")
                if (page.rows.none { it is Row.SongLine || it is Row.Strip }) {
                    page.show(listOf(Row.Message(getString(R.string.error_page), R.string.retry) { refresh(page) }))
                }
            }
        }
    }

    private fun Page.show(next: List<Row>) {
        rows = next
        if (current === this) adapter.rows = next
    }

    private fun render(page: Page) {
        // In a square pane the search field shares its row with the microphone on every tab.
        searchBar.visibility = if (page === search || !wide && page.title == null) View.VISIBLE else View.GONE
        pageBar.visibility = if (page.title != null) View.VISIBLE else View.GONE
        pageTitle.text = page.title.orEmpty()
        tabButtons.forEach { (p, button) -> button.setColorFilter(if (p === tab) Palette.ACCENT else Palette.DIM) }
        adapter.rows = page.rows
        page.scroll?.let { list.layoutManager?.onRestoreInstanceState(it) } ?: list.scrollToPosition(0)
    }

    private fun hint(text: Int) = listOf(Row.Message(getString(text)))

    private suspend fun loadHome(page: Page) {
        if (page.rows.isEmpty()) {
            val cached = Catalog.cachedHome(this)
            page.show(if (cached == null) hint(R.string.loading) else mix(Recommender.cachedMix(this)) + shelves(cached))
        }
        val fresh = coroutineScope {
            val mix = async { Recommender.mix(this@MainActivity) }
            val shelves = shelves(Catalog.home(this@MainActivity))
            mix(mix.await()) + shelves
        }
        homeAge = if (fresh.any { it is Row.Strip && it.onSong != null }) HOME_LIFE else HOME_LIFE_WITHOUT_MIX
        homeLoaded = SystemClock.elapsedRealtime()
        // Not under the driver's finger: a page that was scrolled keeps what it shows until it is opened again.
        val touched = current === page && list.canScrollVertically(-1)
        if (!touched || page.rows.none { it is Row.Strip }) page.show(fresh)
    }

    private var homeLoaded = 0L
    private var homeAge = 0L
    private fun homeIsOld() = homeLoaded > 0 && SystemClock.elapsedRealtime() - homeLoaded > homeAge

    private fun mix(songs: List<Song>): List<Row> =
        if (songs.isEmpty()) emptyList()
        else listOf(Row.Title(getString(R.string.for_you)), Row.Strip(songs.map { it.toCard() }) { play(songs, it) })

    private suspend fun loadLibrary(page: Page) {
        val (likes, recent) = withContext(Dispatchers.IO) {
            Library.get(this@MainActivity).let { it.liked() to it.recent() }
        }
        val rows = ArrayList<Row>()
        if (likes.isNotEmpty()) {
            rows += Row.Title(getString(R.string.liked))
            rows += playButtons(likes)
            rows += lines(likes)
        }
        if (recent.isNotEmpty()) {
            rows += Row.Title(getString(R.string.recent))
            rows += lines(recent)
        }
        page.show(rows.ifEmpty { hint(R.string.library_empty) })
    }

    private fun shelves(shelves: List<Shelf>): List<Row> =
        shelves.filter { it.cards.isNotEmpty() }.flatMap { listOf(Row.Title(it.title), Row.Strip(it.cards)) }

    /** Songs that play one after the other. */
    private fun lines(songs: List<Song>) = songs.mapIndexed { i, song -> Row.SongLine(song) { play(songs, i) } }

    private fun playButtons(songs: List<Song>) =
        Row.Actions(play = { play(songs, 0) }, shuffle = { play(songs.shuffled(), 0) })

    override fun openCard(card: Card) {
        if (card.kind == Card.Kind.SONG) play(listOf(card.toSong()), 0) else openPage(card, playIt = false)
    }

    private fun openPage(card: Card, playIt: Boolean) = open(Page(card.title) { page ->
        page.show(hint(R.string.loading))
        val found = Catalog.open(card)
        val rows = ArrayList<Row>()
        if (found.songs.isNotEmpty()) {
            rows += playButtons(found.songs)
            rows += lines(found.songs)
            if (playIt) play(found.songs, 0)
        }
        rows += shelves(found.shelves)
        page.show(rows.ifEmpty { hint(R.string.nothing_found) })
    })

    override fun songMenu(song: Song) {
        val items = arrayOf(getString(R.string.play_next), getString(R.string.add_to_queue), getString(R.string.like))
        AlertDialog.Builder(this).setTitle(song.title).setItems(items) { _, which ->
            when (which) {
                0 -> withController { it.addMediaItem(minOf(it.currentMediaItemIndex + 1, it.mediaItemCount), song.toMediaItem()) }
                1 -> withController { it.addMediaItem(song.toMediaItem()) }
                else -> setLiked(song, true)
            }
        }.show()
    }

    // endregion

    // region Search

    private fun suggest(query: String) {
        typing?.cancel()
        search.job?.cancel()
        if (query.isBlank()) return search.show(hint(R.string.search_hint_page))
        typing = scope.launch {
            delay(300)
            val found = Catalog.suggestions(query)
            if (found.isNotEmpty()) search.show(found.map { Row.Suggestion(it) })
        }
    }

    override fun suggestion(text: String) = runSearch(text)

    private fun runSearch(query: String, playFirst: Boolean = false, type: String = "song") {
        if (query.isBlank()) return
        if (current !== search) {
            leave()
            opened.clear()
            tab = search
        }
        typing?.cancel()
        searchField.clearFocus()
        searchField.setText(query)
        hideKeyboard()
        search.scroll = null
        search.rows = hint(R.string.searching)
        render(search)
        search.job?.cancel()
        search.job = scope.launch {
            try {
                val kind = when (type) { "album" -> Card.Kind.ALBUM; "artist" -> Card.Kind.ARTIST; else -> null }
                val more = async { Catalog.others(query) }
                val songs = Catalog.songs(query)
                // The song starts while the albums and artists are still on their way.
                val named = Catalog.namedMatch(query, songs)
                if (playFirst && kind == null && named != null) play(listOf(named), 0)
                search.show(results(songs, emptyList()))
                val found = more.await()
                val others = found.shelves
                val best = named ?: Catalog.namedMatch(query, found.songs) ?: Catalog.bestMatch(query, songs)
                if (playFirst && kind == null && named == null && best != null) play(listOf(best), 0)
                search.show(results(songs, others).ifEmpty { hint(R.string.nothing_found) })
                if (playFirst && kind != null) {
                    val card = others.flatMap { it.cards }.firstOrNull { it.kind == kind }
                    if (card != null) openPage(card, playIt = true) else best?.let { play(listOf(it), 0) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "search failed")
                search.show(listOf(Row.Message(getString(R.string.error_page), R.string.retry) { runSearch(query, playFirst, type) }))
            }
        }
    }

    private fun results(songs: List<Song>, others: List<Shelf>): List<Row> {
        // One song, then its radio: the other results are versions of the same song.
        val lines = songs.map { song -> Row.SongLine(song) { play(listOf(song), 0) } }
        val first = if (others.isEmpty()) lines.size else TOP_SONGS
        val rows = ArrayList<Row>()
        if (lines.isNotEmpty()) rows += Row.Title(getString(R.string.songs))
        rows += lines.take(first)
        rows += shelves(others)
        if (lines.size > first) {
            rows += Row.Title(getString(R.string.more_songs))
            rows += lines.drop(first)
        }
        return rows
    }

    private fun focusSearch() {
        searchField.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(searchField, 0)
    }

    private fun hideKeyboard() {
        searchField.clearFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun startVoice(play: Boolean) {
        playHeard = play
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return toast(getString(R.string.voice_unavailable))
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        closeVoice()
        hideKeyboard()
        // The car's speakers would drown out the driver.
        resumeAfterVoice = controller?.isPlaying == true
        if (resumeAfterVoice) controller?.pause()
        voice = VoiceOverlay(this, u, onHeard = { text ->
            closeVoice(resume = !playHeard)
            runSearch(text, playFirst = playHeard)
        }, onClose = ::closeVoice).also { root.addView(it, MATCH_PARENT, MATCH_PARENT) }
    }

    private fun closeVoice() = closeVoice(resume = true)

    private fun closeVoice(resume: Boolean) {
        val overlay = voice ?: return
        voice = null
        root.removeView(overlay)
        if (resume && resumeAfterVoice) controller?.play()
        resumeAfterVoice = false
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startVoice(playHeard)
        else toast(getString(R.string.voice_denied))
    }

    /** Requests of the car's launcher and of voice assistants. True when it was one. */
    fun handle(intent: Intent?): Boolean {
        val query = intent?.getStringExtra(SearchManager.QUERY).orEmpty()
        val type = intent?.getStringExtra("type") ?: "song"
        when (intent?.action) {
            ACTION_PLAY_FROM_SEARCH, "android.media.action.MEDIA_PLAY_FROM_SEARCH" ->
                if (query.isBlank()) withController { Util.handlePlayButtonAction(it) } else runSearch(query, playFirst = true, type)
            ACTION_SEARCH_QUERY -> runSearch(query)
            ACTION_VOICE_SEARCH -> startVoice(intent.getBooleanExtra("play", true))
            else -> return false
        }
        return true
    }

    // endregion

    // region Player

    private fun connect() {
        val token = SessionToken(this, ComponentName(this, PlayerService::class.java))
        val future = MediaController.Builder(this, token).setListener(object : MediaController.Listener {
            override fun onCustomCommand(
                controller: MediaController, command: SessionCommand, args: Bundle,
            ): ListenableFuture<SessionResult> {
                if (command.customAction == PlayerService.COMMAND_MESSAGE) args.getString(PlayerService.EXTRA_TEXT)?.let(::toast)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }

            override fun onDisconnected(controller: MediaController) {
                this@MainActivity.controller = null
                if (!isDestroyed) scope.launch { delay(500); connect() }
            }
        }).buildAsync()
        controllerFuture = future
        future.addListener({
            val connected = runCatching { Futures.getDone(future) }.getOrNull() ?: return@addListener
            controller = connected
            connected.addListener(playerListener)
            showPlayer()
            waiting.toList().also { waiting.clear() }.forEach { it(connected) }
        }, mainExecutor)
    }

    private fun withController(action: (MediaController) -> Unit) {
        controller?.let(action) ?: waiting.add(action)
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            showPlayer()
            if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) queue?.let(::refresh)
        }
    }

    private fun showPlayer() {
        if (!visible) return
        val player = controller ?: return
        panel.show(player)
        mini?.show(player)
        val song = player.currentMediaItem?.toSong()
        if (song?.id != playingId) {
            playingId = song?.id
            adapter.playingChanged()
            showLiked(song)
        }
        ticker?.cancel()
        if (player.isPlaying) ticker = scope.launch {
            while (true) {
                delay(1_000)
                panel.tick(player)
            }
        }
    }

    private fun showLiked(song: Song?) {
        liked = false
        panel.showLiked(false)
        if (song == null) return
        scope.launch {
            val found = withContext(Dispatchers.IO) { Library.get(this@MainActivity).isLiked(song.id) }
            if (playingId == song.id) {
                liked = found
                panel.showLiked(found)
            }
        }
    }

    private fun setLiked(song: Song, value: Boolean) {
        if (song.id == playingId) {
            liked = value
            panel.showLiked(value)
        }
        scope.launch {
            withContext(Dispatchers.IO) { Library.get(this@MainActivity).setLiked(song, value) }
            if (current === library) refresh(library)
        }
    }

    private fun play(songs: List<Song>, index: Int) = withController {
        it.setMediaItems(songs.map(Song::toMediaItem), index, C.TIME_UNSET)
        it.prepare()
        it.play()
    }

    override fun togglePlay() = withController { Util.handlePlayPauseButtonAction(it) }
    override fun previous() = withController { it.seekToPrevious() }
    override fun next() = withController { it.seekToNext() }
    override fun seekTo(ms: Long) = withController { it.seekTo(ms) }
    override fun toggleShuffle() = withController { it.shuffleModeEnabled = !it.shuffleModeEnabled }
    override fun toggleLike() {
        controller?.currentMediaItem?.let { setLiked(it.toSong(), !liked) }
    }

    override fun cycleRepeat() = withController {
        it.repeatMode = when (it.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    override fun openQueue() {
        if (queue != null) return
        val page = Page(getString(R.string.queue)) { page ->
            val player = controller
            val rows = (0 until (player?.mediaItemCount ?: 0)).map { i ->
                val song = player!!.getMediaItemAt(i).toSong()
                Row.SongLine(song) { player.seekToDefaultPosition(i); Util.handlePlayButtonAction(player) }
            }
            val scroll = if (page.rows.isNotEmpty()) list.layoutManager?.onSaveInstanceState() else null
            page.show(rows.ifEmpty { hint(R.string.queue_empty) })
            if (current === page) scroll?.let { list.layoutManager?.onRestoreInstanceState(it) }
                ?: list.scrollToPosition(player?.currentMediaItemIndex ?: 0)
        }
        open(page)
        queue = page
    }

    // endregion

    private var shown: Toast? = null
    private fun toast(message: String) {
        shown?.cancel()
        shown = Toast.makeText(this, message, Toast.LENGTH_LONG).also { it.show() }
    }

    companion object {
        // Vivi Music's actions: the car's launcher finds its music player by who answers them.
        const val ACTION_PLAY_FROM_SEARCH = "com.music.vivi.action.PLAY_FROM_SEARCH"
        const val ACTION_SEARCH_QUERY = "com.music.vivi.action.SEARCH_QUERY"
        const val ACTION_VOICE_SEARCH = "com.music.vivi.action.VOICE_SEARCH"

        private const val MIC_ROOM = 104
        private const val TOP_SONGS = 6
        private const val HOME_LIFE = 6 * 60 * 60 * 1000L
        private const val HOME_LIFE_WITHOUT_MIX = 20 * 60 * 1000L

        /** The window when there is one, for [CommandReceiver]. */
        @SuppressLint("StaticFieldLeak")
        private var live: MainActivity? = null
        val window: MainActivity? get() = live?.takeIf { it.visible }
    }
}

/** The same requests without opening a window: handled in place when the app is on screen, such as in a launcher pane. */
class CommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val handled = MainActivity.window?.handle(intent) == true
        if (isOrderedBroadcast) resultCode = if (handled) Activity.RESULT_OK else Activity.RESULT_CANCELED
    }
}
