package com.x7.music.data

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import com.music.innertube.YouTube
import com.music.innertube.models.SongItem
import com.music.innertube.pages.LibraryPage
import com.music.innertube.utils.completed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import timber.log.Timber
import java.io.File

/**
 * The driver's YouTube Music account: its likes, playlists and history. Only the window's process signs in; the player
 * stays a guest, so that nothing about finding a stream depends on an account.
 */
object Account {
    private const val COOKIE = "cookie"
    private const val DATA_SYNC_ID = "data_sync_id"
    private const val VISITOR_DATA = "visitor_data"
    private const val NAME = "name"
    private const val EMAIL = "email"
    private const val PHOTO = "photo"
    private const val SYNCED = "synced"
    private const val SYNC_EVERY = 60 * 60 * 1000L
    private const val MAX_LIKES = 1000

    private lateinit var prefs: SharedPreferences

    val signedIn: Boolean get() = prefs.getString(COOKIE, null) != null
    val name: String get() = prefs.getString(NAME, null).orEmpty()
    val email: String get() = prefs.getString(EMAIL, null).orEmpty()
    val photo: String? get() = prefs.getString(PHOTO, null)

    fun initialize(context: Context) {
        prefs = context.getSharedPreferences("account", Context.MODE_PRIVATE)
        if (signedIn) use(prefs.getString(COOKIE, null), prefs.getString(DATA_SYNC_ID, null), prefs.getString(VISITOR_DATA, null))
        YouTube.onCookieChanged = { fresh -> if (signedIn) prefs.edit().putString(COOKIE, fresh).apply() }
    }

    private fun use(cookie: String?, dataSyncId: String?, visitorData: String?) {
        YouTube.cookie = cookie
        YouTube.dataSyncId = dataSyncId
        YouTube.visitorData = visitorData
        YouTube.useLoginForBrowse = cookie != null
    }

    /** Checks what the sign-in page gave before keeping it. */
    suspend fun signIn(cookie: String, dataSyncId: String?, visitorData: String?): Boolean = withContext(Dispatchers.IO) {
        val id = dataSyncId?.let { raw -> raw.substringAfter("||", raw).ifEmpty { raw.substringBefore("||") } }?.ifEmpty { null }
        use(cookie, id, visitorData?.ifEmpty { null })
        val info = YouTube.accountInfo().onFailure { Timber.w(it, "cannot sign in") }.getOrNull()
        if (info == null) {
            use(null, null, null)
            return@withContext false
        }
        prefs.edit().putString(COOKIE, YouTube.cookie ?: cookie).putString(DATA_SYNC_ID, id).putString(VISITOR_DATA, visitorData)
            .putString(NAME, info.name).putString(EMAIL, info.email ?: info.channelHandle).putString(PHOTO, info.thumbnailUrl).apply()
        true
    }

    /** Forgets the account and everything that came from it; songs liked while signed out stay. */
    suspend fun signOut(context: Context) = withContext(Dispatchers.IO) {
        prefs.edit().clear().commit()
        use(null, null, null)
        historyFile(context).delete()
        Library.get(context).forgetAccount()
        Recommender.forget(context)
        Catalog.forgetHome(context)
    }

    // region Copies of what the account holds

    @Serializable
    private data class History(val at: Long, val songs: List<Song>)

    private fun historyFile(context: Context) = AtomicFile(File(context.filesDir, "history.json"))

    /** Songs heard on any device, the latest first, and when that was asked. */
    fun history(context: Context): Pair<Long, List<Song>> = runCatching {
        Catalog.json.decodeFromString<History>(historyFile(context).readFully().decodeToString()).let { it.at to it.songs }
    }.getOrDefault(0L to emptyList())

    /** Whether anything was brought in. With [now], even when the last time was only just. Throws when YouTube refuses. */
    suspend fun sync(context: Context, now: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (!signedIn) return@withContext false
        val time = System.currentTimeMillis()
        if (!now && time - prefs.getLong(SYNCED, 0) in 0 until SYNC_EVERY) return@withContext false
        val library = Library.get(context)
        coroutineScope {
            val shelves = listOf(
                Card.Kind.PLAYLIST to "FEmusic_liked_playlists",
                Card.Kind.ALBUM to "FEmusic_liked_albums",
                Card.Kind.ARTIST to "FEmusic_library_corpus_artists",
            ).map { (kind, id) -> kind to async { YouTube.library(id).completed() } }
            val history = async { YouTube.musicHistory() }

            val (likes, complete) = likes()
            library.syncLikes(likes, complete)
            for ((kind, found) in shelves) found.await().onSuccess { page -> library.syncSaved(kind, page.cards(kind)) }
                .onFailure { Timber.w(it, "no $kind from the account") }
            history.await().onSuccess { page ->
                val songs = page.sections.orEmpty().flatMap { it.songs }.map { it.toSong() }.distinctBy { it.id }
                historyFile(context).write(Catalog.json.encodeToString(History.serializer(), History(time, songs)))
            }.onFailure { Timber.w(it, "no history from the account") }
            Timber.i("synced ${likes.size} likes${if (complete) "" else " (not all)"}")
        }
        prefs.edit().putLong(SYNCED, time).apply()
        true
    }

    /** "LM" is the list of liked songs, shown apart; "SE" the podcasts saved for later. */
    private fun LibraryPage.cards(kind: Card.Kind) = items.map { it.toCard() }.filter { it.kind == kind && it.id != "LM" && it.id != "SE" }

    private suspend fun likes(): Pair<List<Song>, Boolean> {
        val page = YouTube.playlist("LM").getOrThrow()
        val songs = page.songs.mapTo(ArrayList(), SongItem::toSong)
        var next = page.songsContinuation
        while (next != null && songs.size < MAX_LIKES) {
            val more = YouTube.playlistContinuation(next).getOrNull() ?: return songs to false
            more.songs.mapTo(songs, SongItem::toSong)
            next = more.continuation.takeIf { more.songs.isNotEmpty() }
        }
        return songs.distinctBy { it.id } to (next == null)
    }

    // endregion

    /** Tells the account about a heart that was pressed here. */
    suspend fun like(context: Context, song: Song, liked: Boolean) {
        if (signedIn) YouTube.likeVideo(song.id, liked)
            .onSuccess { if (liked) withContext(Dispatchers.IO) { Library.get(context).likedOnAccount(song.id) } }
            .onFailure { Timber.w(it, "the account did not take the like") }
    }

    suspend fun save(card: Card, playlistId: String?, channelId: String?, saved: Boolean) {
        if (!signedIn) return
        when (card.kind) {
            Card.Kind.ARTIST -> channelId?.let { YouTube.subscribeChannel(it, saved) }
            else -> playlistId?.let { YouTube.likePlaylist(it, saved) }
        }?.onFailure { Timber.w(it, "the account did not take it") }
    }
}

fun AtomicFile.write(text: String) {
    val out = startWrite()
    try {
        out.write(text.toByteArray())
        finishWrite(out)
    } catch (e: Exception) {
        failWrite(out)
        throw e
    }
}
