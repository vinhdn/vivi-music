package com.x7.music.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.x7.music.MainActivity
import com.x7.music.R
import com.x7.music.data.Catalog
import com.x7.music.data.Library
import com.x7.music.data.Recommender
import com.x7.music.data.Song
import com.x7.music.data.Taste
import com.x7.music.data.toMediaItem
import com.x7.music.data.toSong
import com.x7.music.yt.InnerTubeXPlayer
import com.x7.music.yt.StreamResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Plays the music, in a process of its own (`:player`). Finding a stream may need a WebView, which only works on a
 * main thread: here that is never the thread that draws the window and takes the driver's touches.
 */
@OptIn(UnstableApi::class)
class PlayerService : MediaSessionService() {
    private val scope = MainScope()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private lateinit var cache: SimpleCache
    private lateinit var streams: Streams

    private var saveJob: Job? = null
    private var aheadJob: Job? = null
    private var radioJob: Job? = null
    private var skipWhenRadioComes: String? = null
    private var failures = 0

    /** The song the driver asked for, that the ones added after it go by. */
    private var anchor: Song? = null
    private var savedAnchor: Song? = null
    private var enjoyed: Song? = null
    private var kids = false
    private var hearing: Hearing? = null
    private var skipAsked = false
    private var skipsInARow = 0
    private val suggested = HashSet<String>()
    private var retried: String? = null
    private var waitingForNetwork = false

    override fun onCreate() {
        super.onCreate()
        Catalog.setLocale()
        streams = Streams(io, io.async { StreamResolver.initialize(this@PlayerService) })
        cache = SimpleCache(
            File(cacheDir, "songs"), LeastRecentlyUsedCacheEvictor(CACHE_BYTES), StandaloneDatabaseProvider(this)
        )
        player = buildPlayer().apply { addListener(listener) }
        session = MediaSession.Builder(this, NextAlways(player))
            .setCallback(callback)
            .setSessionActivity(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            )
            .build()
        scope.launch { restoreQueue() }
        scope.launch {
            // The car cuts the power without a warning.
            while (true) {
                delay(20_000)
                if (player.isPlaying) saveQueue()
            }
        }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
        scope.launch {
            // The first song starts sooner when the scripts and the connection are there; it must not delay the start.
            delay(2_000)
            withContext(Dispatchers.IO) {
                StreamResolver.initialize(this@PlayerService)
                runCatching { InnerTubeXPlayer.prewarm() }
            }
        }
    }

    private fun buildPlayer(): ExoPlayer {
        val okHttp = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        val http = OkHttpDataSource.Factory(okHttp)
        val source = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory { SongDataSource(streams, http.createDataSource()) }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val extractors = ExtractorsFactory {
            arrayOf(
                MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED),
                FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
                Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
            )
        }
        // Sound only: some streams carry a picture too, which is never decoded.
        val renderers = RenderersFactory { handler, _, audioListener, _, _ ->
            arrayOf(MediaCodecAudioRenderer(this, MediaCodecSelector.DEFAULT, handler, audioListener))
        }
        return ExoPlayer.Builder(this, renderers, ProgressiveMediaSource.Factory(source, extractors)
            .setLoadErrorHandlingPolicy(retryPolicy))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setLoadControl(
                // Starts on little, then keeps minutes ahead: a car drives through gaps in the network.
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(120_000, 300_000, 500, 2_000)
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
            )
            .build()
    }

    /** "Next" on the last song waits for the radio instead of doing nothing: right after a search there is only one song. */
    private inner class NextAlways(player: Player) : ForwardingSimpleBasePlayer(player) {
        override fun getState(): State = super.getState().let { state ->
            if (state.timeline.isEmpty) return state
            state.buildUpon().setAvailableCommands(
                state.availableCommands.buildUpon()
                    .addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).build()
            ).build()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            val next = seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
            if (next) skipAsked = true
            if (!next || player.hasNextMediaItem()) return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
            skipWhenRadioComes = player.currentMediaItem?.mediaId
            addRadio()
            return Futures.immediateVoidFuture()
        }
    }

    private val retryPolicy = object : DefaultLoadErrorHandlingPolicy(3) {
        // The resolver has already tried every client; asking again only makes YouTube block the network.
        override fun getRetryDelayMsFor(info: LoadErrorInfo): Long =
            if (generateSequence<Throwable>(info.exception) { it.cause }.any { it is SongException }) C.TIME_UNSET
            else super.getRetryDelayMsFor(info).let { if (it == C.TIME_UNSET && info.errorCount <= 2) 200L else it }
    }

    private val callback = object : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> = Futures.immediateFuture(mediaItems.map(::playable))

        /** The play button of the steering wheel, before the app was opened. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            scope.launch {
                val saved = withContext(Dispatchers.IO) { readQueue() }
                savedAnchor = saved?.anchor
                if (saved == null) result.setException(UnsupportedOperationException("nothing was played yet"))
                else result.set(
                    MediaSession.MediaItemsWithStartPosition(
                        saved.songs.map { playable(it.toMediaItem()) }, saved.index, saved.position
                    )
                )
            }
            return result
        }
    }

    /** The address is found when the song loads; until then it only needs one that is its own. */
    private fun playable(item: MediaItem): MediaItem =
        item.buildUpon().setUri("song://${item.mediaId}").setCustomCacheKey(item.mediaId).build()

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            heard(finished = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
            hearing = mediaItem?.let { Hearing(it.toSong(), player.isPlaying) }
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) newQueue(mediaItem?.toSong())
            saveQueueSoon()
            lookAhead()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) saveQueueSoon()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_ENDED) return
            heard(finished = true)
            hearing = player.currentMediaItem?.let { Hearing(it.toSong(), false) }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            hearing?.playing(isPlaying, player.duration)
            if (isPlaying) {
                failures = 0
                waitingForNetwork = false
                lookAhead()
            } else {
                saveQueueSoon()
            }
        }

        override fun onPlayerError(error: PlaybackException) = recover(error)
    }

    /** How long a song was really heard, however much of it was skipped over or paused. */
    private class Hearing(val song: Song, playing: Boolean) {
        private var since = if (playing) SystemClock.elapsedRealtime() else 0L
        private var heard = 0L
        private var length = (song.seconds ?: 0) * 1000L

        fun playing(now: Boolean, duration: Long) {
            if (length == 0L && duration > 0) length = duration
            if (since > 0) heard += SystemClock.elapsedRealtime() - since
            since = if (now) SystemClock.elapsedRealtime() else 0L
        }

        fun value(finished: Boolean, skipped: Boolean): Float? {
            playing(false, 0)
            return Taste.value(heard, length, finished, skipped)
        }
    }

    /** Learns from the song that ends here. */
    private fun heard(finished: Boolean) {
        val skipped = skipAsked && !finished
        skipAsked = false
        val song = hearing?.song ?: return
        val value = hearing?.value(finished, skipped) ?: return
        hearing = null
        val forKids = kids || Taste.isKids(song)
        Timber.i("heard \"${song.title}\": $value${if (forKids) " (kids)" else ""}")
        io.launch { runCatching { Library.get(this@PlayerService).heard(song, value, forKids) }.onFailure(Timber::w) }
        if (value > 0) enjoyed = song
        skipsInARow = if (value < 0) skipsInARow + 1 else 0
        // Two in a row: what comes next is wrong too.
        if (skipsInARow >= 2 && !player.shuffleModeEnabled) scope.launch { addRadio(replace = true) }
    }

    private fun newQueue(first: Song?) {
        radioJob?.cancel()
        skipWhenRadioComes = null
        anchor = savedAnchor ?: first
        savedAnchor = null
        enjoyed = null
        skipsInARow = 0
        suggested.clear()
        kids = anchor?.let(Taste::isKids) == true
    }

    private fun recover(error: PlaybackException) {
        Timber.w(error, "cannot play ${player.currentMediaItem?.mediaId}")
        val refused = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<SongException>().firstOrNull()
        val id = player.currentMediaItem?.mediaId
        val reason = refused?.reason ?: when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> SongException.Reason.NETWORK
                else -> SongException.Reason.UNAVAILABLE
            }
        if (reason == SongException.Reason.UNAVAILABLE && id != null && id != retried) {
            // Often a passing refusal: a new address usually plays.
            retried = id
            streams.forget(id)
            player.prepare()
            return
        }
        when (reason) {
            SongException.Reason.NETWORK -> {
                waitingForNetwork = true
                say(R.string.error_network)
            }
            SongException.Reason.BLOCKED -> say(R.string.error_blocked)
            SongException.Reason.UNAVAILABLE -> {
                say(R.string.error_unavailable)
                if (player.playWhenReady && ++failures < MAX_FAILURES) {
                    if (player.hasNextMediaItem()) {
                        player.seekToNextMediaItem()
                        player.prepare()
                    } else {
                        skipWhenRadioComes = id
                        addRadio()
                    }
                }
            }
        }
    }

    private fun say(message: Int) = session.broadcastCustomCommand(
        SessionCommand(COMMAND_MESSAGE, Bundle.EMPTY), Bundle().apply { putString(EXTRA_TEXT, getString(message)) }
    )

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scope.launch {
                if (!waitingForNetwork) return@launch
                waitingForNetwork = false
                delay(1_000)
                if (player.playerError != null) player.prepare()
            }
        }
    }

    /** Once the song plays: notes it as played, finds the next song's address, and adds more songs near the end. */
    private fun lookAhead() {
        aheadJob?.cancel()
        aheadJob = scope.launch {
            val song = player.currentMediaItem?.toSong() ?: return@launch
            delay(5_000)
            if (!player.isPlaying) return@launch
            withContext(Dispatchers.IO) { runCatching { Library.get(this@PlayerService).played(song) } }
            val left = player.mediaItemCount - player.currentMediaItemIndex - 1
            if (left <= 2 && player.repeatMode == Player.REPEAT_MODE_OFF) addRadio()
            player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let { next ->
                val id = player.getMediaItemAt(next).mediaId
                if (cache.getCachedSpans(id).isEmpty()) runCatching { streams.get(id).await() }
            }
        }
    }

    /** Adds songs at the end. With [replace], they take the place of the suggestions that were not played yet. */
    private fun addRadio(replace: Boolean = false) {
        if (radioJob?.isActive == true) return
        val anchor = anchor ?: player.currentMediaItem?.toSong() ?: return
        skipsInARow = 0
        radioJob = scope.launch {
            val current = player.currentMediaItem?.toSong()
            val queue = songsInQueue()
            val next = Recommender.next(
                this@PlayerService, anchor, enjoyed, current.takeIf { !skipAsked }, queue, hurry = skipWhenRadioComes != null,
            )
            kids = next.kids
            val wanted = skipWhenRadioComes
            skipWhenRadioComes = null
            if (player.mediaItemCount == 0) return@launch
            if (replace && next.songs.isNotEmpty()) {
                for (i in player.mediaItemCount - 1 downTo player.currentMediaItemIndex + 1) {
                    if (player.getMediaItemAt(i).mediaId in suggested) player.removeMediaItem(i)
                }
            }
            val known = songsInQueue().mapTo(HashSet()) { it.id }
            val songs = next.songs.filter { known.add(it.id) }
            songs.mapTo(suggested) { it.id }
            player.addMediaItems(songs.map { playable(it.toMediaItem()) })
            if (wanted != null && wanted == player.currentMediaItem?.mediaId && player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                if (player.playerError != null) player.prepare()
            }
        }
    }

    private fun songsInQueue() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toSong() }

    @Serializable
    private data class SavedQueue(val songs: List<Song>, val index: Int, val position: Long, val anchor: Song? = null)

    private val queueFile by lazy { AtomicFile(File(filesDir, "queue.json")) }

    private fun readQueue(): SavedQueue? = runCatching {
        Catalog.json.decodeFromString<SavedQueue>(queueFile.readFully().decodeToString())
    }.getOrNull()?.takeIf { it.index in it.songs.indices }

    private suspend fun restoreQueue() {
        val saved = withContext(Dispatchers.IO) { readQueue() } ?: return
        if (player.mediaItemCount == 0) {
            savedAnchor = saved.anchor
            player.setMediaItems(saved.songs.map { playable(it.toMediaItem()) }, saved.index, saved.position)
        }
    }

    private fun saveQueueSoon() {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(1_000)
            saveQueue()
        }
    }

    private suspend fun saveQueue() {
        if (player.mediaItemCount == 0) return
        val index = player.currentMediaItemIndex
        val first = (index - SAVED_SONGS / 4).coerceAtLeast(0)
        val last = (first + SAVED_SONGS).coerceAtMost(player.mediaItemCount)
        val queue = SavedQueue((first until last).map { player.getMediaItemAt(it).toSong() }, index - first, player.currentPosition, anchor)
        withContext(Dispatchers.IO) {
            runCatching {
                val out = queueFile.startWrite()
                try {
                    out.write(Catalog.json.encodeToString(SavedQueue.serializer(), queue).toByteArray())
                    queueFile.finishWrite(out)
                } catch (e: Exception) {
                    queueFile.failWrite(out)
                    throw e
                }
            }
        }
    }

    /**
     * With the app closed, Android 9 starts the service in the foreground for every media key. A key that plays nothing
     * (pause, next) shows no notification, and the process is killed for it: show one for the moment the key takes.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val key = intent?.action == Intent.ACTION_MEDIA_BUTTON && !player.isPlaying
        if (key) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(KEY_CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
            )
            startForeground(KEY_NOTIFICATION, Notification.Builder(this, KEY_CHANNEL).setSmallIcon(R.drawable.ic_play).build())
        }
        val result = super.onStartCommand(intent, flags, startId)
        if (key) stopForeground(STOP_FOREGROUND_REMOVE)
        return result
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    override fun onDestroy() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        scope.cancel()
        io.cancel()
        session.release()
        player.release()
        cache.release()
        super.onDestroy()
    }

    companion object {
        const val COMMAND_MESSAGE = "com.x7.music.MESSAGE"
        const val EXTRA_TEXT = "text"
        private const val CACHE_BYTES = 1024L * 1024 * 1024
        private const val KEY_CHANNEL = "keys"
        private const val KEY_NOTIFICATION = 2
        private const val MAX_FAILURES = 3
        private const val SAVED_SONGS = 200
    }
}
