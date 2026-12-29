package com.x7.music

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ClipboardManager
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
import android.view.MotionEvent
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
import com.x7.music.data.Account
import com.x7.music.data.Card
import com.x7.music.data.Catalog
import com.x7.music.data.Library
import com.x7.music.data.Recommender
import com.x7.music.data.Shelf
import com.x7.music.data.Song
import com.x7.music.data.Token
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
import com.x7.music.ui.Tint
import com.x7.music.ui.Units
import com.x7.music.ui.VoiceOverlay
import com.x7.music.ui.box
import com.x7.music.ui.button
import com.x7.music.ui.cover
import com.x7.music.ui.hairline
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
    private lateinit var avatar: ImageView
    private lateinit var clear: View
    private var narrowContent: View? = null
    private var mini: MiniBar? = null
    private val perfListener: (PerfTier) -> Unit = { runOnUiThread { applyPerfTier() } }
    private class TabItem(val box: View, val icon: ImageView, val label: TextView?)

    private var wide = true
    private var tabButtons: Map<Page, TabItem> = emptyMap()
    private var voice: VoiceOverlay? = null

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val waiting = ArrayList<(MediaController) -> Unit>()
    private var resumeAfterVoice = false
    private var playHeard = true
    private var ticker: Job? = null
    private var typing: Job? = null
    private var visible = false
    override var playingId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        live = this
        Perf.init(this)
        Perf.addListener(perfListener)
        build()
        select(home)
        connect()
        if (savedInstanceState == null) handle(intent)
        scope.launch {
            likedIds = withContext(Dispatchers.IO) { Library.get(this@MainActivity).likedIds() }
            likesChanged()
            // The page and the first song come before the account.
            delay(8_000)
            sync(now = false)
        }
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
        panel.showLiked(playingId?.let(::isLiked) == true)
        controller?.let(::showNext)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        Perf.startFrameWatch()
        showPlayer()
        if (current === library || current === home && homeIsOld()) refresh(current)
    }

    override fun onStop() {
        visible = false
        Perf.stopFrameWatch()
        ticker?.cancel()
        closeVoice()
        super.onStop()
    }

    override fun onDestroy() {
        if (live === this) live = null
        Perf.removeListener(perfListener)
        scope.cancel()
        controllerFuture?.let(MediaController::releaseFuture)
        super.onDestroy()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        Perf.noteActivity()
        return super.dispatchTouchEvent(ev)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            voice != null -> closeVoice()
            mini != null && panel.visibility == View.VISIBLE -> showPanel(false)
            opened.isNotEmpty() -> back()
            tab !== home -> select(home)
            else -> moveTaskToBack(true)
        }
    }

    private fun applyPerfTier() {
        if (!::list.isInitialized) return
        list.setItemViewCacheSize(Perf.itemCacheSize)
        list.recycledViewPool.setMaxRecycledViews(RowAdapter.SONG, Perf.poolCap(20))
        list.recycledViewPool.setMaxRecycledViews(RowAdapter.TILE, Perf.poolCap(12))
        adapter.applyPerfTier()
        panel.applyPerfTier()
    }

    /** Hide the list underneath the full-screen player in narrow panes so the GPU never paints covered rows. */
    private fun showPanel(open: Boolean) {
        if (open) {
            panel.open()
            narrowContent?.visibility = View.INVISIBLE
        } else {
            panel.visibility = View.GONE
            narrowContent?.visibility = View.VISIBLE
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
            layoutManager = GridLayoutManager(context, SPANS).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int) =
                        when (this@MainActivity.adapter.getItemViewType(position)) {
                            RowAdapter.SONG -> if (wide) SPANS / 2 else SPANS
                            RowAdapter.TILE -> if (wide) SPANS / 3 else SPANS / 2
                            else -> SPANS
                        }
                }
            }
            adapter = this@MainActivity.adapter
            setHasFixedSize(true)
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(u(8), 0, u(8), u(16))
        }
        panel = PlayerPanel(this, u, this, this, onClose = if (wide) null else ({ showPanel(false) }))
        applyPerfTier()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchBar(), MATCH_PARENT, u(92))
            addView(pageBar(), MATCH_PARENT, u(92))
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        val main = if (wide) LinearLayout(this).apply {
            mini = null
            narrowContent = null
            addView(navigation(vertical = true), u(116), MATCH_PARENT)
            addView(hairline(), 1, MATCH_PARENT)
            addView(content, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(hairline(), 1, MATCH_PARENT)
            addView(panel, u(500), MATCH_PARENT)
        } else LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            mini = MiniBar(context, u, this@MainActivity) { showPanel(true) }
            val underneath = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                addView(mini, LinearLayout.LayoutParams(MATCH_PARENT, u(84)).apply {
                    setMargins(u(12), u(4), u(12), u(8))
                })
            }
            narrowContent = underneath
            addView(FrameLayout(context).apply {
                addView(underneath, MATCH_PARENT, MATCH_PARENT)
                addView(panel, MATCH_PARENT, MATCH_PARENT)
                panel.visibility = View.GONE
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(hairline(), MATCH_PARENT, 1)
            addView(navigation(vertical = false), MATCH_PARENT, u(58))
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
        showAccount()
    }

    private fun navigation(vertical: Boolean) = LinearLayout(this).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = if (vertical) Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        setBackgroundColor(Palette.SURFACE)
        if (vertical) setPadding(u(10), u(10), u(10), 0) else setPadding(0, u(6), 0, u(6))
        fun params() = if (vertical) {
            LinearLayout.LayoutParams(MATCH_PARENT, u(86)).apply { topMargin = u(6); bottomMargin = u(6) }
        } else {
            LinearLayout.LayoutParams(u(88), MATCH_PARENT).apply { marginStart = u(10); marginEnd = u(10) }
        }
        fun tabButton(page: Page, iconRes: Int, labelRes: Int): TabItem {
            val icon = ImageView(context).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val label = if (vertical) text(u, 14, Palette.DIM, bold = true).apply {
                setText(labelRes)
                gravity = Gravity.CENTER
            } else null
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isFocusable = true
                contentDescription = context.getString(labelRes)
                addView(icon, u(if (vertical) 30 else 28), u(if (vertical) 30 else 28))
                label?.let { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = u(5) }) }
                setOnClickListener { select(page) }
            }
            addView(item, params())
            return TabItem(item, icon, label)
        }
        tabButtons = mapOf(
            home to tabButton(home, R.drawable.ic_home, R.string.home),
            search to tabButton(search, R.drawable.ic_search, R.string.search),
            library to tabButton(library, R.drawable.ic_library, R.string.library),
        )
        if (vertical) {
            addView(micButton(22), LinearLayout.LayoutParams(u(82), u(82)).apply { topMargin = u(14) })
            addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
            addView(avatar(), LinearLayout.LayoutParams(u(64), u(64)).apply { bottomMargin = u(22) })
        }
    }

    private fun micButton(padding: Int) =
        button(u, R.drawable.ic_mic, R.string.voice, padding, Palette.ACCENT) { startVoice(play = true) }

    private fun avatar() = button(u, R.drawable.ic_account, R.string.account, 12) { openAccount() }.also { avatar = it }

    private fun searchBar(): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(u(if (wide) 20 else 12), u(12), u(if (wide) 20 else MIC_ROOM), u(8))
        val old = if (::searchField.isInitialized) searchField.text.toString() else ""
        searchField = EditText(context).apply {
            background = box(Palette.SURFACE, u(34), Palette.HAIRLINE)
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
                override fun afterTextChanged(s: Editable) {
                    clear.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
                    if (hasFocus()) suggest(s.toString())
                }
            })
        }
        if (!wide) addView(avatar(), LinearLayout.LayoutParams(u(64), u(64)).apply { marginEnd = u(8) })
        addView(searchField, LinearLayout.LayoutParams(0, u(68), 1f))
        clear = button(u, R.drawable.ic_close, R.string.clear, 20) {
            searchField.setText("")
            focusSearch()
        }
        clear.visibility = if (old.isEmpty()) View.GONE else View.VISIBLE
        addView(clear, LinearLayout.LayoutParams(u(72), u(72)).apply { marginStart = u(8) })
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
        opened.removeLastOrNull()?.let { it.job?.cancel() }
        if (current === library) refresh(library)
        render(current)
    }

    private fun leave() {
        current.scroll = list.layoutManager?.onSaveInstanceState()
        mini?.let { showPanel(false) }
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
        tabButtons.forEach { (p, item) ->
            val selected = p === tab
            item.box.background = pressable(if (selected) Palette.ACCENT_SOFT else 0, u(if (wide) 16 else 22))
            item.icon.setColorFilter(if (selected) Palette.ACCENT else Palette.DIM)
            item.label?.setTextColor(if (selected) Palette.TEXT else Palette.DIM)
        }
        adapter.rows = page.rows
        page.scroll?.let { list.layoutManager?.onRestoreInstanceState(it) } ?: list.scrollToPosition(0)
    }

    private fun hint(text: Int) = listOf(Row.Message(getString(text)))

    private suspend fun loadHome(page: Page) {
        if (page.rows.isEmpty()) {
            val cached = Catalog.cachedHome(this)
            page.show(
                if (cached == null) listOf(Row.Skeleton, Row.Skeleton)
                else homeRows(Recommender.cachedPersonal(this), withContext(Dispatchers.IO) { Library.get(this@MainActivity).recent(QUICK) }, cached)
            )
        }
        val fresh = coroutineScope {
            val personal = async { Recommender.personal(this@MainActivity) }
            val shelves = Catalog.home(this@MainActivity)
            val made = personal.await()
            homeAge = if (made.mix.isNotEmpty()) HOME_LIFE else HOME_LIFE_WITHOUT_MIX
            homeRows(made, withContext(Dispatchers.IO) { Library.get(this@MainActivity).recent(QUICK) }, shelves)
        }
        homeLoaded = SystemClock.elapsedRealtime()
        // Not under the driver's finger: a page that was scrolled keeps what it shows until it is opened again.
        val touched = current === page && list.canScrollVertically(-1)
        if (!touched || page.rows.none { it is Row.Strip }) page.show(fresh)
    }

    private var homeLoaded = 0L
    private var homeAge = 0L
    private fun homeIsOld() = homeLoaded > 0 && SystemClock.elapsedRealtime() - homeLoaded > homeAge

    /** What is the driver's own first, and what YouTube offers everyone after it. */
    private fun homeRows(personal: Recommender.Personal?, recent: List<Song>, shelves: List<Shelf>): List<Row> {
        val rows = ArrayList<Row>()
        personal?.mix?.takeIf { it.isNotEmpty() }?.let { mix ->
            rows += Row.Hero(mix, play = { play(mix, 0) }, open = { openMix(mix) })
        }
        if (recent.isNotEmpty() || likedIds.isNotEmpty()) {
            rows += Row.Title(getString(R.string.listen_again))
            if (likedIds.isNotEmpty()) {
                rows += Row.Tile(Card(Card.Kind.PLAYLIST, "", getString(R.string.liked_songs), "", null), R.drawable.ic_favorite) { openLiked() }
            }
            rows += recent.take(QUICK - rows.count { it is Row.Tile }).map { song -> Row.Tile(song.toCard()) { play(listOf(song), 0) } }
        }
        for (because in personal?.because.orEmpty()) rows += songShelf(getString(R.string.because, because.seed.title), because.songs)
        personal?.artists?.takeIf { it.isNotEmpty() }?.let { rows += Row.Title(getString(R.string.your_artists)); rows += Row.Strip(it) }
        personal?.kids?.takeIf { it.isNotEmpty() }?.let { rows += songShelf(getString(R.string.for_kids), it) }
        return rows + shelves(shelves)
    }

    /** Songs side by side that go on with the next one. */
    private fun songShelf(title: String, songs: List<Song>) =
        listOf(Row.Title(title), Row.Strip(songs.map { it.toCard() }) { play(songs, it) })

    private fun openMix(mix: List<Song>) = open(Page(getString(R.string.for_you)) { page -> page.show(playButtons(mix) + lines(mix)) })

    private fun openLiked() = open(Page(getString(R.string.liked_songs)) { page ->
        val songs = withContext(Dispatchers.IO) { Library.get(this@MainActivity).liked() }
        page.show(playButtons(songs) + lines(songs))
    })

    private var libraryPart = 0

    private suspend fun loadLibrary(page: Page) {
        val part = libraryPart
        val rows = ArrayList<Row>()
        rows += Row.Chips(listOf(R.string.songs, R.string.artists, R.string.albums, R.string.playlists, R.string.recent), part) {
            libraryPart = it
            page.scroll = null
            refresh(page)
        }
        val library = Library.get(this)
        suspend fun <T> read(work: Library.() -> T): T = withContext(Dispatchers.IO) { library.work() }
        when (part) {
            0 -> read { liked() }.let { songs ->
                if (songs.isEmpty()) rows += Row.Message(getString(R.string.liked_empty)) else rows += playButtons(songs) + lines(songs)
            }
            1, 2, 3 -> {
                val kind = listOf(Card.Kind.ARTIST, Card.Kind.ALBUM, Card.Kind.PLAYLIST)[part - 1]
                val cards = read { saved(kind) }
                if (cards.isEmpty()) rows += savedEmpty(kind) else rows += cards.map { card -> Row.Tile(card) { openCard(card) } }
            }
            else -> {
                val here = read { recent() }
                val elsewhere = withContext(Dispatchers.IO) { Account.history(this@MainActivity).second }
                if (here.isEmpty() && elsewhere.isEmpty()) rows += Row.Message(getString(R.string.recent_empty))
                if (here.isNotEmpty()) { rows += Row.Title(getString(R.string.on_this_car)); rows += lines(here) }
                if (elsewhere.isNotEmpty()) { rows += Row.Title(getString(R.string.on_account)); rows += lines(elsewhere) }
            }
        }
        page.show(rows)
    }

    private fun savedEmpty(kind: Card.Kind): Row {
        val text = getString(when (kind) {
            Card.Kind.ARTIST -> R.string.artists_empty
            Card.Kind.ALBUM -> R.string.albums_empty
            else -> R.string.playlists_empty
        })
        return if (Account.signedIn) Row.Message(text) else Row.Message(text, R.string.sign_in) { signIn() }
    }

    /** Songs that play one after the other. */
    private fun lines(songs: List<Song>) = songs.mapIndexed { i, song -> Row.SongLine(song) { play(songs, i) } }

    private fun playButtons(songs: List<Song>): List<Row> =
        if (songs.isEmpty()) emptyList() else listOf(Row.Actions(play = { play(songs, 0) }, shuffle = { play(songs.shuffled(), 0) }))

    // region Account

    private val account = Page("") { page -> loadAccount(page, now = false) }

    private fun openAccount() {
        if (current !== account) open(account)
    }

    private suspend fun loadAccount(page: Page, now: Boolean) {
        if (!Account.signedIn) return page.show(listOf(signInMessage(R.string.account_why)))
        suspend fun show(state: String) {
            val (likes, playlists) = withContext(Dispatchers.IO) { Library.get(this@MainActivity).let { it.liked().size to it.saved(Card.Kind.PLAYLIST) } }
            val rows = ArrayList<Row>()
            rows += Row.Header(Card(Card.Kind.ARTIST, "", Account.name, state.ifEmpty { Account.email }, Account.photo), listOf(
                Row.Header.Button(R.string.sync, accent = true) {
                    page.job?.cancel()
                    page.job = scope.launch { loadAccount(page, now = true) }
                },
                Row.Header.Button(R.string.sign_out, onClick = ::signOut),
            ))
            rows += Row.Tile(Card(Card.Kind.PLAYLIST, "", getString(R.string.liked_count, likes), "", null), R.drawable.ic_favorite) { openLiked() }
            rows += Row.Tile(Card(Card.Kind.PLAYLIST, "", getString(R.string.recent), "", null), R.drawable.ic_history) {
                libraryPart = 4
                select(library)
            }
            if (playlists.isNotEmpty()) rows += Row.Title(getString(R.string.playlists))
            rows += playlists.map { card -> Row.Tile(card) { openCard(card) } }
            page.show(rows)
        }
        show(if (now) getString(R.string.syncing) else "")
        if (now) show(if (sync(now = true)) getString(R.string.synced) else getString(R.string.sync_failed))
    }

    /** False when the account could not be read. */
    private suspend fun sync(now: Boolean): Boolean = try {
        if (Account.sync(this, now)) {
            likedIds = withContext(Dispatchers.IO) { Library.get(this@MainActivity).likedIds() }
            withContext(Dispatchers.IO) { Recommender.forget(this@MainActivity) }
            likesChanged()
            home.rows.let { if (it.none { row -> row is Row.Hero } || now) refresh(home) }
            if (current === library) refresh(library)
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "sync failed")
        false
    }

    private fun signIn() = startActivityForResult(Intent(this, LoginActivity::class.java), SIGN_IN)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val cookie = data?.getStringExtra(LoginActivity.COOKIE)
        if (requestCode != SIGN_IN || resultCode != RESULT_OK || cookie == null) return
        signIn(Token(cookie, data.getStringExtra(LoginActivity.DATA_SYNC_ID), data.getStringExtra(LoginActivity.VISITOR_DATA)))
    }

    private fun signInMessage(text: Int) =
        Row.Message(getString(text), R.string.sign_in, other = R.string.use_token, onOther = ::askToken) { signIn() }

    /** For a token copied in ViVi Music; one that is on the clipboard is filled in already. */
    private fun askToken() {
        val copied = getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()?.takeIf { Token.parse(it) != null }
        val field = EditText(this).apply {
            setHint(R.string.token_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            setTextSize(TypedValue.COMPLEX_UNIT_PX, u(20).toFloat())
            maxLines = 5
            setText(copied.orEmpty())
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.use_token)
            .setMessage(if (copied != null) R.string.token_found else R.string.token_how)
            .setView(FrameLayout(this).apply { setPadding(u(24), u(8), u(24), 0); addView(field) })
            .setPositiveButton(R.string.sign_in, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        // Set here, so that a wrong token leaves the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val token = Token.parse(field.text.toString())
            if (token == null) {
                dialog.setMessage(getString(R.string.token_wrong))
            } else {
                dialog.dismiss()
                signIn(token)
            }
        }
    }

    private fun signIn(token: Token) {
        openAccount()
        account.job?.cancel()
        account.job = scope.launch {
            account.show(hint(R.string.signing_in))
            if (Account.signIn(token.cookie, token.dataSyncId, token.visitorData)) {
                showAccount()
                loadAccount(account, now = true)
            } else {
                account.show(listOf(signInMessage(R.string.sign_in_failed)))
            }
        }
    }

    private fun signOut() {
        account.job?.cancel()
        scope.launch {
            Account.signOut(this@MainActivity)
            likedIds = withContext(Dispatchers.IO) { Library.get(this@MainActivity).likedIds() }
            likesChanged()
            showAccount()
            refresh(account)
            home.rows = emptyList()
            refresh(home)
        }
    }

    private fun showAccount() {
        if (Account.signedIn && Account.photo != null) {
            avatar.clearColorFilter()
            avatar.setPadding(u(6), u(6), u(6), u(6))
            avatar.cover(Account.photo, u(52), u(26))
        } else {
            avatar.setTag(R.id.cover_url, null)
            avatar.setPadding(u(12), u(12), u(12), u(12))
            avatar.setImageResource(R.drawable.ic_account)
            avatar.setColorFilter(if (Account.signedIn) Palette.ACCENT else Palette.DIM)
        }
    }

    // endregion

    private fun shelves(shelves: List<Shelf>): List<Row> =
        shelves.filter { it.cards.isNotEmpty() }.flatMap { listOf(Row.Title(it.title), Row.Strip(it.cards)) }

    override fun openCard(card: Card) {
        if (card.kind == Card.Kind.SONG) play(listOf(card.toSong()), 0) else openPage(card, playIt = false)
    }

    private fun openPage(card: Card, playIt: Boolean) = open(Page("") { page ->
        page.show(listOf(Row.Header(card, emptyList())) + hint(R.string.loading))
        val saved = withContext(Dispatchers.IO) { Library.get(this@MainActivity).isSaved(card) }
        val found = Catalog.open(card)
        val shown = card.copy(title = found.title, subtitle = found.subtitle, thumbnail = card.thumbnail ?: found.thumbnail)
        val rows = ArrayList<Row>()
        rows += Row.Header(shown, if (found.songs.isEmpty()) emptyList() else listOf(
            Row.Header.Button(R.string.play_all, accent = true) { play(found.songs, 0) },
            Row.Header.Button(R.string.shuffle) { play(found.songs.shuffled(), 0) },
        ), saved) { save ->
            scope.launch {
                withContext(Dispatchers.IO) { Library.get(this@MainActivity).setSaved(shown, save) }
                withContext(Dispatchers.IO) { Account.save(shown, found.playlistId, found.channelId, save) }
            }
        }
        rows += lines(found.songs)
        if (playIt && found.songs.isNotEmpty()) play(found.songs, 0)
        rows += shelves(found.shelves)
        if (rows.size == 1) rows += hint(R.string.nothing_found)
        page.show(rows)
    })

    override fun songMenu(song: Song) {
        val items = arrayOf(getString(R.string.play_next), getString(R.string.add_to_queue), getString(if (isLiked(song.id)) R.string.unlike else R.string.like))
        AlertDialog.Builder(this).setTitle(song.title).setItems(items) { _, which ->
            when (which) {
                0 -> withController { it.addMediaItem(minOf(it.currentMediaItemIndex + 1, it.mediaItemCount), song.toMediaItem()) }
                1 -> withController { it.addMediaItem(song.toMediaItem()) }
                else -> setLiked(song, !isLiked(song.id))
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
            showNext(connected)
            waiting.toList().also { waiting.clear() }.forEach { it(connected) }
        }, mainExecutor)
    }

    private fun withController(action: (MediaController) -> Unit) {
        controller?.let(action) ?: waiting.add(action)
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            showPlayer()
            if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) showNext(player)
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
            likesChanged()
        }
        tint(player.mediaMetadata.artworkUri?.toString()) { color ->
            if (song?.id == playingId) { panel.showTint(color); mini?.showTint(color) }
        }
        ticker?.cancel()
        if (player.isPlaying) ticker = scope.launch {
            while (true) {
                delay(1_000)
                panel.tick(player)
                mini?.tick(player)
            }
        }
    }

    private var likedIds: Set<String> = emptySet()
    override fun isLiked(id: String) = id in likedIds

    private fun likesChanged() {
        panel.showLiked(playingId?.let(::isLiked) == true)
        adapter.playingChanged()
        panel.playingChanged()
    }

    override fun setLiked(song: Song, value: Boolean) {
        likedIds = if (value) likedIds + song.id else likedIds - song.id
        likesChanged()
        scope.launch {
            withContext(Dispatchers.IO) { Library.get(this@MainActivity).setLiked(song, value) }
            Account.like(this@MainActivity, song, value)
        }
    }

    override fun tint(url: String?, found: (Int) -> Unit) {
        Tint.cached(url)?.let(found) ?: scope.launch { found(Tint.of(this@MainActivity, url)) }
    }

    /** The songs after this one, in the order they will play. */
    private fun showNext(player: Player) {
        val rows = ArrayList<Row>()
        var index = player.currentMediaItemIndex
        val timeline = player.currentTimeline
        while (rows.size < NEXT_SHOWN && !timeline.isEmpty) {
            index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            if (index == C.INDEX_UNSET) break
            val i = index
            rows += Row.SongLine(player.getMediaItemAt(i).toSong()) { withController { it.seekToDefaultPosition(i); Util.handlePlayButtonAction(it) } }
        }
        panel.showNext(rows.ifEmpty { if (player.mediaItemCount == 0) emptyList() else hint(R.string.up_next_soon) })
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
        controller?.currentMediaItem?.let { setLiked(it.toSong(), !isLiked(it.mediaId)) }
    }

    override fun cycleRepeat() = withController {
        it.repeatMode = when (it.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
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
        private const val SPANS = 6
        private const val QUICK = 6
        private const val NEXT_SHOWN = 30
        private const val SIGN_IN = 7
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
