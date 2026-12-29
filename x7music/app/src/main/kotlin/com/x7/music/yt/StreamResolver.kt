package com.x7.music.yt

import android.content.Context
import android.net.ConnectivityManager
import com.music.innertube.YouTube
import com.music.innertube.models.YouTubeClient
import com.vivimusic.tubex.cipher.CipherDeobfuscator
import timber.log.Timber

/**
 * Finds a playable stream of a song. Ported from Vivi Music's YTPlayerUtils (GPL-3.0): the same order of clients, guest
 * session rotation and substitute videos, without the other music services and the settings behind them.
 */
object StreamResolver {
    private const val TAG = "StreamResolver"
    private const val MAX_STREAM_CLIENTS = 5
    private lateinit var appContext: Context
    private lateinit var connectivity: ConnectivityManager

    /** Clients whose direct URLs may be cut off after roughly a minute without a PO token. */
    private val poTokenGatedClients = setOf(
        "IOS", "ANDROID", "ANDROID_NO_SDK", "MWEB", "WEB", "WEB_REMIX", "WEB_CREATOR", "TVHTML5", "TVHTML5_SIMPLY",
        "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
    )

    /** Reads files: call off the main thread. */
    @Synchronized
    fun initialize(context: Context) {
        if (::appContext.isInitialized) return
        connectivity = context.getSystemService(ConnectivityManager::class.java)
        YouTube.visitorData = YtPrefs.of(context).getString(YtPrefs.VISITOR_DATA, null)
        InnerTubeXPlayer.initialize(context)
        // The library initialises itself with a ContentProvider, which only runs in the main process.
        CipherDeobfuscator.initialize(context.applicationContext)
        appContext = context.applicationContext
    }

    suspend fun resolve(videoId: String): Result<InnerTubeXPlayer.PlaybackData> {
        if (YouTube.visitorData.isNullOrBlank()) rotateGuestSession()

        VideoSubstitute.remembered(appContext, videoId)?.let { substituteId ->
            fromSubstitute(videoId, substituteId).onSuccess { return Result.success(it) }
        }
        val first = fromSong(videoId)
        if (first.isSuccess) return first
        Timber.tag(TAG).w(first.exceptionOrNull(), "No stream for $videoId; trying again as a new guest")
        rotateGuestSession()
        return fromSong(videoId).orOtherSource(videoId)
    }

    private suspend fun rotateGuestSession() {
        val previous = YouTube.visitorData
        YouTube.visitorData = null
        YouTube.refreshVisitorData()
            .onSuccess { YtPrefs.of(appContext).edit().putString(YtPrefs.VISITOR_DATA, it).apply() }
            .onFailure { YouTube.visitorData = previous }
    }

    /** A video of the song, else the stream that was turned down for being cut off: a part is better than nothing. */
    private suspend fun Result<InnerTubeXPlayer.PlaybackData>.orOtherSource(
        videoId: String,
    ): Result<InnerTubeXPlayer.PlaybackData> {
        if (!isRefusedSong(exceptionOrNull())) return this
        val substitute = playSubstitute(videoId)
        if (substitute?.isSuccess == true) return substitute
        (exceptionOrNull() as? TruncatedStreamException)?.let { return Result.success(it.data) }
        return substitute ?: this
    }

    // The reason comes in the content language: "not a bot", "không phải là robot", "不是机器人".
    private val botWord = Regex("bot\\b|机器人|機器人", RegexOption.IGNORE_CASE)

    /** YouTube wants a sign-in from this network: every id is refused for now, which says nothing about the song. */
    fun isBotCheck(error: Throwable?): Boolean =
        generateSequence(error) { it.cause }.any { botWord.containsMatchIn(it.message.orEmpty()) }

    fun isRefusedSong(error: Throwable?): Boolean = isUnplayable(error) && !isBotCheck(error)

    private suspend fun playSubstitute(videoId: String): Result<InnerTubeXPlayer.PlaybackData>? {
        for (substituteId in VideoSubstitute.candidates(videoId)) {
            val result = fromSubstitute(videoId, substituteId)
            if (result.isSuccess) {
                VideoSubstitute.remember(appContext, videoId, substituteId)
                return result
            }
            // More requests would only prolong the block.
            if (isBotCheck(result.exceptionOrNull())) return result
        }
        return null
    }

    private suspend fun fromSubstitute(videoId: String, substituteId: String) =
        completeStream(substituteId) { extract(substituteId) }
            .onSuccess { Timber.tag(TAG).i("Playing video $substituteId in place of $videoId") }

    private suspend fun extract(videoId: String) = InnerTubeXPlayer.playerResponseForPlayback(
        videoId = videoId,
        audioQuality = AudioQuality.AUTO,
        connectivityManager = connectivity,
        allowBoundedRange = false,
    )

    private suspend fun fromSong(videoId: String): Result<InnerTubeXPlayer.PlaybackData> {
        val direct = completeStream(videoId) { extract(videoId) }
        if (direct.isSuccess || !isUnplayable(direct.exceptionOrNull())) return direct
        val fallback = FallbackStreamResolver.resolve(videoId, AudioQuality.AUTO) ?: return direct
        // A manifest needs another player pipeline than this app's plain audio files.
        if (fallback.format.itag == 0) return direct
        return Result.success(
            InnerTubeXPlayer.PlaybackData(
                audioConfig = fallback.audioConfig,
                videoDetails = fallback.videoDetails,
                playbackTracking = fallback.playbackTracking,
                format = fallback.format,
                streamUrl = fallback.url,
                streamExpiresInSeconds = 3600,
                streamClient = "fallback:${fallback.client.clientName}",
                streamHeaders = mapOf(
                    "User-Agent" to fallback.client.userAgent,
                    "Referer" to YouTubeClient.REFERER_YOUTUBE,
                    "Origin" to YouTubeClient.ORIGIN_YOUTUBE,
                ),
                requireBoundedRange = true,
                rangeChunkSizeBytes = 1024L * 1024L,
                useRangeChunks = true,
            )
        )
    }

    /**
     * The first stream from [extract] that can be read to its end. A client that hands out a cut-off URL is excluded and
     * the next one is asked: when YouTube distrusts the network, only one of the later clients may still work.
     */
    private suspend fun completeStream(
        videoId: String,
        extract: suspend () -> Result<InnerTubeXPlayer.PlaybackData>,
    ): Result<InnerTubeXPlayer.PlaybackData> {
        var truncated: Result<InnerTubeXPlayer.PlaybackData>? = null
        repeat(MAX_STREAM_CLIENTS) {
            val result = extract()
            val data = result.getOrNull() ?: return truncated ?: result
            // The usual clients are trusted without a probe, which would delay every song.
            val trusted = truncated == null && data.streamClient !in poTokenGatedClients
            if (trusted || FallbackStreamResolver.isFullyAccessible(
                    data.streamUrl,
                    data.format.contentLength,
                    data.streamHeaders["User-Agent"].orEmpty(),
                )
            ) {
                Timber.tag(TAG).i("Stream for $videoId from ${data.streamClient}")
                return result
            }
            InnerTubeXPlayer.markStreamClientFailed(videoId, data.streamClient)
            if (truncated == null) truncated = Result.failure(TruncatedStreamException(data))
        }
        return truncated!!
    }

    private class TruncatedStreamException(val data: InnerTubeXPlayer.PlaybackData) :
        IllegalStateException("no playable stream: direct URL is truncated")

    private fun isUnplayable(error: Throwable?): Boolean = generateSequence(error) { it.cause }.any { cause ->
        val message = cause.message.orEmpty()
        cause.javaClass.name.contains("StreamResolveException") ||
            message.contains("no playable stream", ignoreCase = true) ||
            message.contains("UNPLAYABLE", ignoreCase = true) ||
            message.contains("playability status", ignoreCase = true)
    }
}
