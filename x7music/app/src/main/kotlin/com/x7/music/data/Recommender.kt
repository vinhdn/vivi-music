package com.x7.music.data

import android.content.Context
import android.util.AtomicFile
import com.music.innertube.YouTube
import com.music.innertube.models.WatchEndpoint
import com.x7.music.data.Taste.Companion.artists
import com.x7.music.yt.VideoSubstitute.normalize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import timber.log.Timber
import java.io.File
import kotlin.math.abs

/** Finds songs in YouTube's radios and lets [Taste] choose among them. */
object Recommender {
    private const val NEXT_SONGS = 10
    private const val MIX_SONGS = 20
    private const val SHELF_SONGS = 15
    private const val SHELF_ARTISTS = 8
    private const val ELSEWHERE_AGE = 3 * 24 * 60 * 60 * 1000L
    private const val MIX_LIFE = 6 * 60 * 60 * 1000L

    private class Station(val songs: List<Song>, val continuation: String?)

    /** Asked again for every few songs, and YouTube blocks a network that asks too much. */
    private val stations = object : LinkedHashMap<String, Station>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Station>) = size > 12
    }

    private suspend fun station(id: String): Station? {
        synchronized(stations) { stations[id] }?.let { return it }
        return ask(id, null)
    }

    private suspend fun ask(id: String, known: Station?): Station? {
        val found = YouTube.next(WatchEndpoint(videoId = id, playlistId = "RDAMVM$id"), known?.continuation)
            .onFailure { Timber.w(it, "no radio for $id") }.getOrNull() ?: return known
        return Station(known?.songs.orEmpty() + found.items.map { it.toSong() }, found.continuation)
            .also { if (it.songs.isNotEmpty()) synchronized(stations) { stations[id] = it } }
    }

    private suspend fun stations(songs: List<Song>): List<Station?> = coroutineScope {
        songs.map { async { station(it.id) } }.awaitAll()
    }

    /** YouTube gives songs for children no radio of their own, only songs for adults: these searches stand in for it. */
    private val kidsSearches = listOf(
        "nhạc thiếu nhi vui nhộn", "nhạc thiếu nhi Xuân Mai", "bài hát mầm non cho bé", "nhạc thiếu nhi Bé Bảo An",
        "ca khúc thiếu nhi hay nhất", "nhạc thiếu nhi sôi động",
    )

    private suspend fun kidsSongs(anchor: Song, round: Int): List<Taste.Source> = coroutineScope {
        val searches = listOf("nhạc thiếu nhi ${anchor.artist}") + List(2) { kidsSearches[(2 * round + it) % kidsSearches.size] }
        searches.map { query -> async { synchronized(stations) { stations[query] } ?: search(query) } }.awaitAll()
            .map { Taste.Source(it?.songs.orEmpty().take(15), 1.0) }
    }

    private suspend fun search(query: String): Station? = runCatching { Station(Catalog.songs(query), null) }
        .onFailure { if (it is CancellationException) throw it else Timber.w(it, "no songs for $query") }.getOrNull()
        ?.also { if (it.songs.isNotEmpty()) synchronized(stations) { stations[query] = it } }

    class Next(val songs: List<Song>, val kids: Boolean)

    /**
     * What to play after [queue]. [anchor] is the song the driver asked for: it holds the direction, so that hours later the
     * music is still of its kind. [enjoyed] is the last one heard to the end. In a [hurry], someone waits for the next song.
     */
    suspend fun next(context: Context, anchor: Song, enjoyed: Song?, current: Song?, queue: List<Song>, hurry: Boolean): Next =
        withContext(Dispatchers.IO) {
            val seeds = listOfNotNull(anchor to 1.0, enjoyed?.to(0.7), current?.to(0.4)).distinctBy { it.first.id }
            val found = stations(seeds.map { it.first }).toMutableList()
            val queued = queue.mapTo(HashSet()) { it.id }
            val first = found[0]
            if (first?.continuation != null && first.songs.count { it.id !in queued } < 2 * NEXT_SONGS) found[0] = ask(anchor.id, first)

            val around = found[0]?.songs.orEmpty()
            val kids = Taste.isKids(anchor) || around.size > 5 && around.count(Taste::isKids) * 2 > around.size
            val taste = taste(context, kids)
            val sources = seeds.zip(found) { seed, station ->
                Taste.Source(station?.songs.orEmpty().filter { !kids || Taste.isKids(it) }, seed.second)
            }.toMutableList()
            if (kids && sources[0].songs.size < NEXT_SONGS) sources += kidsSongs(anchor, queue.size / NEXT_SONGS)

            // Favourites join only when their artist is in these radios: a favourite of another kind would break the mood.
            val near = sources.flatMap { it.songs }.flatMapTo(HashSet()) { it.artists() }
            val favourites = taste.favourites.filter { song -> song.artists().any { it in near } }
            sources += Taste.Source(favourites.take(NEXT_SONGS), 0.5)
            if (!hurry && !kids) {
                val more = favourites.filter { f -> seeds.none { it.first.id == f.id } }.distinctBy { it.artists().first() }.take(2)
                withTimeoutOrNull(5_000) { stations(more) }?.forEach { sources += Taste.Source(it?.songs.orEmpty(), 0.4) }
            }
            val songs = taste.pick(sources, queue, NEXT_SONGS, anchor)
            Timber.i("after \"${anchor.title}\"${if (kids) " (kids)" else ""}, ${sources.map { it.songs.size }} songs found: ${songs.joinToString { "${it.title} - ${it.artist}" }}")
            Next(songs, kids)
        }

    private fun taste(context: Context, kids: Boolean): Taste {
        val library = Library.get(context)
        // The account's history has no hours, and does not say how much was heard: it only hints.
        val (at, history) = Account.history(context)
        val elsewhere = history.map { Listen(it, at - ELSEWHERE_AGE, 0.4f, Taste.isKids(it)) }
        return Taste(elsewhere + library.listens(), library.liked(), kids, System.currentTimeMillis())
    }

    /** The part of the home page made for the driver. Everything may be empty until there are some songs to go by. */
    @Serializable
    class Personal(
        val at: Long, val mix: List<Song> = emptyList(), val because: List<Because> = emptyList(),
        val artists: List<Card> = emptyList(), val kids: List<Song> = emptyList(),
    )

    @Serializable
    class Because(val seed: Song, val songs: List<Song>)

    private fun personalFile(context: Context) = AtomicFile(File(context.filesDir, "personal.json"))

    fun forget(context: Context) = personalFile(context).delete()

    suspend fun cachedPersonal(context: Context): Personal? = withContext(Dispatchers.IO) {
        runCatching { Catalog.json.decodeFromString<Personal>(personalFile(context).readFully().decodeToString()) }.getOrNull()
    }

    /** New every few hours. */
    suspend fun personal(context: Context): Personal = withContext(Dispatchers.IO) {
        val saved = cachedPersonal(context)
        val now = System.currentTimeMillis()
        // The car's clock may be wrong until it finds the time.
        if (saved != null && saved.mix.isNotEmpty() && abs(now - saved.at) < MIX_LIFE) return@withContext saved
        coroutineScope {
            val kids = async { kidsCorner(context) }
            val taste = taste(context, kids = false)
            if (taste.favourites.size < 3) return@coroutineScope Personal(now, kids = kids.await())
            val artists = async { artists(taste, saved?.artists.orEmpty()) }
            val seeds = taste.favourites.take(12).shuffled().distinctBy { it.artists().firstOrNull() }.take(3)
            val found = seeds.zip(seeds.map { seed -> async { withTimeoutOrNull(8_000) { station(seed.id) }?.songs.orEmpty() } }.awaitAll())
                .filter { it.second.isNotEmpty() }
            if (found.isEmpty()) return@coroutineScope saved ?: Personal(now, kids = kids.await())
            val mix = taste.pick(
                found.map { Taste.Source(it.second, 1.0) } + Taste.Source(taste.favourites.take(MIX_SONGS), 0.8), emptyList(), MIX_SONGS,
            )
            val because = found.take(2).map { (seed, songs) ->
                Because(seed, taste.pick(listOf(Taste.Source(songs, 1.0)), mix + seed, SHELF_SONGS, seed))
            }.filter { it.songs.size >= 4 }
            Timber.i("mix from ${seeds.map { it.title }}: ${mix.joinToString { "${it.title} - ${it.artist}" }}")
            Personal(now, mix, because, artists.await(), kids.await())
        }.also { made ->
            runCatching { personalFile(context).write(Catalog.json.encodeToString(Personal.serializer(), made)) }
        }
    }

    /** Pictures of the artists, asked once each. */
    private suspend fun artists(taste: Taste, known: List<Card>): List<Card> = coroutineScope {
        taste.favouriteArtists.take(SHELF_ARTISTS).map { name ->
            async { known.firstOrNull { normalize(it.title) == normalize(name) } ?: withTimeoutOrNull(8_000) { Catalog.artist(name) } }
        }.awaitAll().filterNotNull().distinctBy { it.id }
    }

    private suspend fun kidsCorner(context: Context): List<Song> {
        val taste = taste(context, kids = true)
        val first = taste.favourites.firstOrNull() ?: return emptyList()
        val sources = withTimeoutOrNull(8_000) { kidsSongs(first, round = (0..2).random()) }.orEmpty()
        return taste.pick(sources + Taste.Source(taste.favourites.take(SHELF_SONGS), 1.0), emptyList(), SHELF_SONGS)
    }
}
