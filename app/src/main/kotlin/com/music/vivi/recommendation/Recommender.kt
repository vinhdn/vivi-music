/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.recommendation

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import com.music.innertube.YouTube
import com.music.innertube.models.SongItem
import com.music.innertube.models.WatchEndpoint
import com.music.vivi.db.MusicDatabase
import com.music.vivi.models.MediaMetadata
import com.music.vivi.models.toMediaMetadata
import com.music.vivi.recommendation.Taste.Companion.artists
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.time.ZoneId

fun MediaMetadata.toTrack() = Track(id, title, artists.joinToString(", ") { it.name }, duration.takeIf { it > 0 })

/**
 * Finds songs in YouTube's radios and lets [Taste] choose among them, by the listening history, the liked songs and the
 * skips. The history only has songs that were heard for a while: the skips are kept here.
 */
object Recommender {
    private const val FIRST_SONGS = 20
    private const val NEXT_SONGS = 10
    private const val MIX_SONGS = 20
    private const val MIX_LIFE = 6 * 60 * 60 * 1000L
    private const val MAX_EVENTS = 1000
    private const val MAX_SKIPS = 500

    private class Station(val songs: List<MediaMetadata>, val continuation: String?)

    /** Asked again for every few songs, and YouTube blocks a network that asks too much. */
    private val stations = object : LinkedHashMap<String, Station>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Station>) = size > 12
    }

    @Volatile private var database: MusicDatabase? = null
    private lateinit var skipFile: AtomicFile

    /** The last song of this queue that was enjoyed. */
    @Volatile var enjoyed: Track? = null

    /** Whether the queue is one for children: a skip in it says nothing about the driver's own taste. */
    @Volatile private var kids = false

    fun initialize(context: Context, database: MusicDatabase) {
        skipFile = AtomicFile(File(context.filesDir, "skips.json"))
        this.database = database
    }

    // region Skips

    @Serializable
    private data class Skip(val id: String, val title: String, val artist: String, val at: Long, val value: Float, val kids: Boolean)

    private val json = Json { ignoreUnknownKeys = true }
    private var skips: List<Skip>? = null

    @Synchronized
    private fun skips(): List<Skip> = skips ?: runCatching {
        json.decodeFromString<List<Skip>>(skipFile.readFully().decodeToString())
    }.getOrDefault(emptyList()).also { skips = it }

    @Synchronized
    fun skipped(track: Track, value: Float) {
        val all = (skips() + Skip(track.id, track.title, track.artist, System.currentTimeMillis(), value, kids || Taste.isKids(track)))
            .takeLast(MAX_SKIPS)
        skips = all
        val out = skipFile.startWrite()
        try {
            out.write(json.encodeToString(all).toByteArray())
            skipFile.finishWrite(out)
        } catch (e: Exception) {
            skipFile.failWrite(out)
            throw e
        }
    }

    // endregion

    private class Known(val taste: Taste, val songs: Map<String, MediaMetadata>)

    private suspend fun known(kids: Boolean): Known {
        val database = checkNotNull(database)
        val songs = HashMap<String, MediaMetadata>()
        val liked = database.likedSongsByCreateDateAsc().first().map { it.toMediaMetadata() }.onEach { songs[it.id] = it }.map { it.toTrack() }
        val listens = database.recentEvents(MAX_EVENTS).first().map { heard ->
            val song = songs.getOrPut(heard.song.id) { heard.song.toMediaMetadata() }.toTrack()
            val value = Taste.value(heard.event.playTime, (song.seconds ?: 0) * 1000L, finished = false, skipped = false) ?: 0f
            Listen(song, heard.event.timestamp.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), value, Taste.isKids(song))
        }
        val skipped = skips().map { Listen(Track(it.id, it.title, it.artist), it.at, it.value, it.kids) }
        return Known(Taste(skipped + listens, liked, kids, System.currentTimeMillis()), songs)
    }

    private suspend fun station(id: String): Station? = synchronized(stations) { stations[id] } ?: ask(id, null)

    private suspend fun ask(id: String, known: Station?): Station? {
        val found = YouTube.next(WatchEndpoint(videoId = id, playlistId = "RDAMVM$id"), known?.continuation)
            .onFailure { if (it is CancellationException) throw it else Timber.w(it, "no radio for $id") }.getOrNull() ?: return known
        return remember(id, known?.songs.orEmpty() + found.items.map { it.toMediaMetadata() }, found.continuation)
    }

    private fun remember(key: String, songs: List<MediaMetadata>, continuation: String?) = Station(songs, continuation)
        .also { if (songs.isNotEmpty()) synchronized(stations) { stations[key] = it } }

    /** Each has its own time limit: on the road, one slow answer must not cost the others. */
    private suspend fun stations(ids: List<String>, limitMs: Long = 15_000): List<Station?> = coroutineScope {
        ids.map { async { withTimeoutOrNull(limitMs) { station(it) } } }.awaitAll()
    }

    /** YouTube gives songs for children no radio of their own, only songs for adults: these searches stand in for it. */
    private val kidsSearches = listOf(
        "nhạc thiếu nhi vui nhộn", "nhạc thiếu nhi Xuân Mai", "bài hát mầm non cho bé", "nhạc thiếu nhi Bé Bảo An",
        "ca khúc thiếu nhi hay nhất", "nhạc thiếu nhi sôi động",
    )

    private suspend fun kidsSongs(anchor: Track, round: Int): List<List<MediaMetadata>> = coroutineScope {
        val searches = listOf("nhạc thiếu nhi ${anchor.artist}") + List(2) { kidsSearches[(2 * round + it) % kidsSearches.size] }
        searches.map { query -> async { synchronized(stations) { stations[query] } ?: search(query) } }.awaitAll()
            .map { it?.songs.orEmpty().take(15) }
    }

    private suspend fun search(query: String): Station? = YouTube.search(query, YouTube.SearchFilter.FILTER_SONG)
        .onFailure { if (it is CancellationException) throw it else Timber.w(it, "no songs for $query") }.getOrNull()
        ?.let { found -> remember(query, found.items.filterIsInstance<SongItem>().map { it.toMediaMetadata() }, null) }

    /** The first songs after [anchor], out of its [radio] that YouTube just gave. Null when the radio should be played as it is. */
    suspend fun first(anchor: Track, radio: List<SongItem>, continuation: String?): List<MediaMetadata>? {
        if (database == null) return null
        enjoyed = null
        remember(anchor.id, radio.map { it.toMediaMetadata() }, continuation)
        return runCatching { choose(anchor, listOf(anchor), FIRST_SONGS, hurry = true) }
            .onFailure { if (it is CancellationException) throw it else Timber.w(it, "cannot choose songs") }
            .getOrNull()?.ifEmpty { null }
    }

    /** What to play after [queue], which started with [anchor]: that song holds the direction, however long the drive. */
    suspend fun next(anchor: Track, queue: List<Track>): List<MediaMetadata> = choose(anchor, queue, NEXT_SONGS, hurry = false)

    private suspend fun choose(anchor: Track, queue: List<Track>, count: Int, hurry: Boolean): List<MediaMetadata> =
        withContext(Dispatchers.IO) {
            val seeds = listOfNotNull(anchor.id to 1.0, enjoyed?.id?.to(0.7)).distinctBy { it.first }
            val found = stations(seeds.map { it.first }).toMutableList()
            val queued = queue.mapTo(HashSet()) { it.id }
            val first = found[0]
            if (first?.continuation != null && first.songs.count { it.id !in queued } < 2 * count) found[0] = ask(anchor.id, first)

            val songs = HashMap<String, MediaMetadata>()
            val sources = ArrayList<Taste.Source>()
            fun add(from: List<MediaMetadata>, weight: Double) {
                from.forEach { songs.putIfAbsent(it.id, it) }
                sources += Taste.Source(from.map { it.toTrack() }, weight)
            }

            val around = found[0]?.songs.orEmpty().map { it.toTrack() }
            val kids = Taste.isKids(anchor) || around.size > 5 && around.count(Taste::isKids) * 2 > around.size
            this@Recommender.kids = kids
            seeds.zip(found) { seed, station ->
                add(station?.songs.orEmpty().filter { !kids || Taste.isKids(it.toTrack()) }, seed.second)
            }
            if (kids && sources[0].songs.size < count) kidsSongs(anchor, queue.size / NEXT_SONGS).forEach { add(it, 1.0) }

            // Favourites join only when their artist is in these radios: a favourite of another kind would break the mood.
            val known = known(kids)
            val near = sources.flatMap { it.songs }.flatMapTo(HashSet()) { it.artists() }
            val favourites = known.taste.favourites.filter { song -> song.artists().any { it in near } }
            add(favourites.take(NEXT_SONGS).mapNotNull { known.songs[it.id] }, 0.5)
            if (!hurry && !kids) {
                val more = favourites.filter { f -> seeds.none { it.first == f.id } }.distinctBy { it.artists().first() }.take(2)
                stations(more.map { it.id }, limitMs = 5_000).forEach { add(it?.songs.orEmpty(), 0.4) }
            }
            val picked = known.taste.pick(sources, queue, count, anchor)
            Timber.i("after \"${anchor.title}\"${if (kids) " (kids)" else ""}, ${sources.map { it.songs.size }} songs found: ${picked.joinToString { "${it.title} - ${it.artist}" }}")
            picked.mapNotNull { songs[it.id] }
        }

    private var mix: List<MediaMetadata> = emptyList()
    private var mixAt = 0L

    /** Songs for the home page out of all that was enjoyed, new every few hours; empty until there are some to go by. */
    suspend fun mix(): List<MediaMetadata> = withContext(Dispatchers.IO) {
        if (database == null) return@withContext emptyList()
        if (mix.isNotEmpty() && SystemClock.elapsedRealtime() - mixAt < MIX_LIFE) return@withContext mix
        val known = known(kids = false)
        val favourites = known.taste.favourites
        if (favourites.size < 3) return@withContext emptyList()
        val seeds = favourites.take(12).shuffled().distinctBy { it.artists().firstOrNull() }.take(3)
        val found = stations(seeds.map { it.id }, limitMs = 8_000).filterNotNull()
        if (found.isEmpty()) return@withContext emptyList()
        val songs = HashMap(known.songs)
        found.forEach { station -> station.songs.forEach { songs.putIfAbsent(it.id, it) } }
        val picked = known.taste.pick(
            found.map { s -> Taste.Source(s.songs.map { it.toTrack() }, 1.0) } + Taste.Source(favourites.take(MIX_SONGS), 0.8),
            emptyList(), MIX_SONGS,
        )
        Timber.i("mix from ${seeds.map { it.title }}: ${picked.joinToString { "${it.title} - ${it.artist}" }}")
        mixAt = SystemClock.elapsedRealtime()
        picked.mapNotNull { songs[it.id] }.also { mix = it }
    }
}
