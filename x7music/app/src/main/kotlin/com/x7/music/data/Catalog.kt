package com.x7.music.data

import android.content.Context
import android.util.AtomicFile
import com.music.innertube.YouTube
import com.music.innertube.YouTubeConstants
import com.music.innertube.models.SongItem
import com.music.innertube.models.YouTubeLocale
import com.x7.music.yt.VideoSubstitute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** What the pages show. Everything here runs off the main thread, parsing included. */
object Catalog {
    val json = Json { ignoreUnknownKeys = true }
    private const val HOME_SHELVES = 12
    private const val MAX_PLAYLIST_SONGS = 500

    fun setLocale() {
        YouTube.locale = YouTubeLocale(gl = "VN", hl = "vi")
    }

    @Serializable
    private data class Home(val shelves: List<Shelf>)

    /** Last time's home page, to have something to touch before the network answers. */
    suspend fun cachedHome(context: Context): List<Shelf>? = withContext(Dispatchers.IO) {
        runCatching { json.decodeFromString<Home>(homeFile(context).readFully().decodeToString()).shelves }.getOrNull()
    }

    suspend fun home(context: Context): List<Shelf> = withContext(Dispatchers.IO) {
        guest()
        // The empty params ask the API; without them the module downloads and scrapes the whole web page.
        var page = YouTube.home(params = "").getOrThrow()
        val shelves = ArrayList<Shelf>()
        while (true) {
            page.sections.mapTo(shelves) { s -> Shelf(s.title, s.items.map { it.toCard() }.distinctBy { it.id }) }
            val next = page.continuation
            if (next == null || shelves.size >= HOME_SHELVES) break
            page = YouTube.home(continuation = next).getOrNull() ?: break
        }
        if (shelves.isNotEmpty()) {
            runCatching { homeFile(context).write(json.encodeToString(Home.serializer(), Home(shelves))) }
        }
        shelves
    }

    fun forgetHome(context: Context) = homeFile(context).delete()

    private fun homeFile(context: Context) = AtomicFile(File(context.filesDir, "home.json"))

    /** What [songs] does not find: the other shelves, and the songs and videos YouTube itself thinks were meant. */
    class Others(val shelves: List<Shelf>, val songs: List<Song>)

    suspend fun others(query: String): Others = withContext(Dispatchers.IO) {
        val found = YouTube.searchSummary(query).getOrNull()?.summaries.orEmpty()
        Others(
            found.map { s -> Shelf(if (s.title == YouTubeConstants.DEFAULT_TOP_RESULT) "Kết quả hàng đầu" else s.title, s.items.filter { it !is SongItem || it.isVideoSong }.map { it.toCard() }.distinctBy { it.id }) }
                .filter { it.cards.isNotEmpty() },
            // Long videos are collections, which only name the song somewhere in their title.
            found.flatMap { it.items }.filterIsInstance<SongItem>().map { it.toSong() }.filter { (it.seconds ?: 0) <= LONGEST_SONG },
        )
    }

    private const val LONGEST_SONG = 15 * 60

    suspend fun songs(query: String): List<Song> = withContext(Dispatchers.IO) {
        guest()
        YouTube.search(query, YouTube.SearchFilter.FILTER_SONG).getOrThrow()
            .items.filterIsInstance<SongItem>().map { it.toSong() }.distinctBy { it.id }
    }

    /**
     * The song to play for a spoken or typed [query]. The order of the results changes with the guest session and now and
     * then starts with another song: the exact title goes first, then the words in the order asked, then in any order.
     */
    fun bestMatch(query: String, songs: List<Song>): Song? {
        val asked = VideoSubstitute.normalize(query).split(" ").filter { it.isNotEmpty() }
        return namedMatch(query, songs)
            ?: songs.firstOrNull { song -> song.text().let { text -> asked.all { " $it " in text } } }
            ?: songs.firstOrNull()
    }

    /** The song whose title is the [query], else the first that has it word for word; null when none does. */
    fun namedMatch(query: String, songs: List<Song>): Song? {
        val phrase = " ${VideoSubstitute.normalize(query)} "
        return songs.firstOrNull { " ${VideoSubstitute.normalize(it.title)} " == phrase } ?: songs.firstOrNull { phrase in it.text() }
    }

    private fun Song.text() = " ${VideoSubstitute.normalize("$title $artist")} "

    suspend fun suggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        YouTube.searchSuggestions(query).getOrNull()?.queries.orEmpty()
    }

    /** [playlistId] and [channelId] are what the account needs to keep it. */
    class Page(
        val title: String, val subtitle: String, val thumbnail: String?, val songs: List<Song>, val shelves: List<Shelf>,
        val playlistId: String? = null, val channelId: String? = null,
    )

    suspend fun artist(name: String): Card? = withContext(Dispatchers.IO) {
        YouTube.search(name, YouTube.SearchFilter.FILTER_ARTIST).getOrNull()?.items.orEmpty().map { it.toCard() }
            .firstOrNull { it.kind == Card.Kind.ARTIST && VideoSubstitute.normalize(it.title) == VideoSubstitute.normalize(name) }
    }

    suspend fun open(card: Card): Page = withContext(Dispatchers.IO) {
        guest()
        when (card.kind) {
            Card.Kind.ALBUM -> YouTube.album(card.id).getOrThrow().let { p ->
                Page(p.album.title, p.album.artists.orEmpty().joinToString(", ") { it.name }, p.album.thumbnail, p.songs.map { it.toSong() }, emptyList(), playlistId = p.album.playlistId)
            }
            Card.Kind.ARTIST -> YouTube.artist(card.id).getOrThrow().let { p ->
                val songs = p.sections.firstOrNull { s -> s.items.any { it is SongItem } }
                Page(
                    p.artist.title, p.subscriberCountText.orEmpty(), p.artist.thumbnail,
                    songs?.items.orEmpty().filterIsInstance<SongItem>().map { it.toSong() },
                    p.sections.filter { it !== songs }.map { s -> Shelf(if (s.title == YouTubeConstants.DEFAULT_TOP_RESULT) "Kết quả hàng đầu" else s.title, s.items.map { it.toCard() }.distinctBy { it.id }) },
                    channelId = p.artist.channelId ?: p.artist.id,
                )
            }
            else -> YouTube.playlist(card.id).getOrThrow().let { p ->
                val songs = p.songs.mapTo(ArrayList()) { it.toSong() }
                var next = p.songsContinuation
                while (next != null && songs.size < MAX_PLAYLIST_SONGS) {
                    val more = YouTube.playlistContinuation(next).getOrNull() ?: break
                    more.songs.mapTo(songs) { it.toSong() }
                    next = more.continuation.takeIf { more.songs.isNotEmpty() }
                }
                Page(p.playlist.title, p.playlist.author?.name.orEmpty(), p.playlist.thumbnail, songs.distinctBy { it.id }, emptyList(), playlistId = p.playlist.id)
            }
        }
    }

    private suspend fun guest() {
        if (YouTube.visitorData.isNullOrBlank()) YouTube.refreshVisitorData()
    }
}
