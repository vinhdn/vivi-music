/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.utils

import android.net.ConnectivityManager
import android.util.Log
import androidx.media3.common.PlaybackException
import com.music.innertube.NewPipeExtractor
import com.music.innertube.YouTube
import com.music.innertube.models.YouTubeClient
import com.music.innertube.models.YouTubeClient.Companion.ANDROID_CREATOR
import com.music.vivi.utils.BotDetectionMitigator
import com.music.innertube.models.YouTubeClient.Companion.ANDROID_VR_1_43_32
import com.music.innertube.models.YouTubeClient.Companion.ANDROID_VR_1_61_48
import com.music.innertube.models.YouTubeClient.Companion.ANDROID_VR_NO_AUTH
import com.music.innertube.models.YouTubeClient.Companion.IOS
import com.music.innertube.models.YouTubeClient.Companion.IPADOS
import com.music.innertube.models.YouTubeClient.Companion.MOBILE
import com.music.innertube.models.YouTubeClient.Companion.TVHTML5
import com.music.innertube.models.YouTubeClient.Companion.TVHTML5_SIMPLY_EMBEDDED_PLAYER
import com.music.innertube.models.YouTubeClient.Companion.WEB
import com.music.innertube.models.YouTubeClient.Companion.WEB_CREATOR
import com.music.innertube.models.YouTubeClient.Companion.WEB_REMIX
import com.music.innertube.models.response.PlayerResponse
import com.music.vivi.constants.AudioQuality
import com.music.vivi.constants.EnableSaavnStreamingKey
import com.music.vivi.constants.SaavnAudioQuality
import com.music.vivi.constants.SaavnAudioQualityKey
import com.music.vivi.utils.cipher.CipherDeobfuscator
import com.music.vivi.utils.sabr.EjsNTransformSolver
import com.music.vivi.playback.PlaybackAvailability
import com.music.vivi.utils.PlaybackLogLevel
import com.music.vivi.utils.PlaybackLogManager
import com.music.innertube.models.IpVersion
import com.music.innertube.models.WatchEndpoint
import com.music.innertube.models.YouTubeClient.Companion.VISIONOS
import com.music.innertube.strategy.ContentAwareFallbackStrategy
import com.music.innertube.strategy.ContentHints
import com.music.jiosaavn.SaavnService
import com.music.jiosaavn.cache.SaavnCache
import com.music.jiosaavn.matcher.SaavnMatcher
import com.music.vivi.di.DatabaseEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.firstOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import timber.log.Timber
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

object YTPlayerUtils {
    private const val logTag = "YTPlayerUtils"
    private const val TAG = "YTPlayerUtils"

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = Dns.SYSTEM.lookup(hostname)
                return when (YouTube.ipVersion) {
                    IpVersion.IPV4 -> addresses.filter { it is Inet4Address }.ifEmpty { addresses }
                    IpVersion.IPV6 -> addresses.filter { it is Inet6Address }.ifEmpty { addresses }
                    IpVersion.AUTO -> addresses
                }
            }
        })
        .proxySelector(object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOfNotNull(YouTube.proxy ?: Proxy.NO_PROXY)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                Timber.tag(TAG).e(ioe, "Proxy connection failed for URI: $uri")
            }
        })
        .proxyAuthenticator { _, response ->
            YouTube.proxyAuth?.let { auth ->
                response.request.newBuilder()
                    .header("Proxy-Authorization", auth)
                    .build()
            } ?: response.request
        }
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .build()



    /**
     * Client used for fast, low-latency stream resolution.
     * ANDROID_VR clients don't require PoToken and start instantly.
     * Note: ANDROID_VR has loginSupported=false, so metadata like audioConfig and
     * playbackTracking must be supplemented from an authenticated client (WEB_REMIX)
     * when the user is logged in.
     */
    private val MAIN_CLIENT: YouTubeClient = ANDROID_VR_1_43_32

    /**
     * Client used to fetch metadata (audioConfig, playbackTracking) when the user is
     * logged in. This ensures remote YouTube history is correctly updated.
     */
    private val METADATA_CLIENT: YouTubeClient = WEB_REMIX
    private val fallbackStrategy = ContentAwareFallbackStrategy()

    private val STREAM_FALLBACK_CLIENTS: Array<YouTubeClient> = arrayOf(
        IOS,
        VISIONOS,
        ANDROID_VR_1_43_32,
        WEB_REMIX,
        TVHTML5,
        TVHTML5_SIMPLY_EMBEDDED_PLAYER,
        ANDROID_CREATOR,
        WEB_CREATOR
    )

    private const val MAX_STREAM_CLIENTS = 5

    /** Clients whose direct URLs may be cut off after roughly a minute without a PO token. */
    private val PO_TOKEN_GATED_CLIENTS = setOf(
        "IOS",
        "ANDROID",
        "ANDROID_NO_SDK",
        "MWEB",
        "WEB",
        "WEB_REMIX",
        "WEB_CREATOR",
        "TVHTML5",
        "TVHTML5_SIMPLY",
        "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
    )

    /**
     * Custom player response intended to use for playback.
     * Stream URLs come from [MAIN_CLIENT] or [STREAM_FALLBACK_CLIENTS] for fast loading.
     * Metadata (audioConfig, playbackTracking) come from [METADATA_CLIENT] (WEB_REMIX)
     * when the user is logged in, to ensure remote history recording works correctly.
     */
    suspend fun playerResponseForPlayback(
        videoId: String,
        playlistId: String? = null,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
        context: android.content.Context? = null,
        contentHints: ContentHints = ContentHints(),
    ): Result<InnerTubeXPlayer.PlaybackData> {
        // ── JioSaavn intercept ───────────────────────────────────────────────
        // If the user has enabled JioSaavn streaming, try to resolve the stream
        // URL from JioSaavn first. We fall through to YouTube on ANY failure so
        // the user always hears audio.
        if (context != null) {
            val saavnEnabled = context.dataStore.get(EnableSaavnStreamingKey, false)
            if (saavnEnabled) {
                Timber.tag(TAG).d("JioSaavn streaming enabled — trying Saavn for videoId=$videoId")
                val saavnResult = runCatching {
                    val qualityKey = context.dataStore.get(SaavnAudioQualityKey, SaavnAudioQuality.QUALITY_320.name)
                    val quality = runCatching { SaavnAudioQuality.valueOf(qualityKey) }
                        .getOrDefault(SaavnAudioQuality.QUALITY_320)

                    coroutineScope {
                        // Launch YouTube player metadata fetch concurrently for history/scrobbling
                        val metaDeferred = async {
                            playerResponseForMetadata(videoId, playlistId).getOrNull()
                        }

                        // 1. Fast Cache Check: If this videoId was already matched in-memory, reuse it (< 5ms)
                        var bestSong: com.music.jiosaavn.models.SaavnSong? = SaavnCache.getMatchedSong(videoId)

                        // 2. Fast local database lookup: Try reading track info locally in < 2ms
                        val database = runCatching {
                            val appContext = context.applicationContext ?: context
                            EntryPointAccessors.fromApplication(appContext, DatabaseEntryPoint::class.java).database()
                        }.getOrNull()

                        val localSong = runCatching { database?.song(videoId)?.firstOrNull() }.getOrNull()

                        if (bestSong == null) {
                            val title = localSong?.song?.title
                                ?.takeIf { it.isNotBlank() }
                                ?: metaDeferred.await()?.videoDetails?.title.orEmpty()

                            val artistNames: List<String> = if (!localSong?.artists.isNullOrEmpty()) {
                                localSong!!.artists.map { it.name }
                            } else {
                                listOf(metaDeferred.await()?.videoDetails?.author.orEmpty()).filter { it.isNotBlank() }
                            }

                            if (title.isBlank()) return@coroutineScope null

                            val expectedDuration = localSong?.song?.duration
                                ?: metaDeferred.await()?.videoDetails?.lengthSeconds?.toIntOrNull()
                            val albumName = localSong?.album?.title.orEmpty()
                            val wantedExplicit = localSong?.song?.explicit

                            val target = SaavnMatcher.Target(
                                title = title,
                                artist = artistNames.joinToString(", "),
                                durationSec = expectedDuration,
                                album = albumName.ifBlank { null },
                                isExplicit = wantedExplicit,
                                isVideo = false,
                            )

                            val queries = SaavnMatcher.queries(target)
                            Timber.tag(TAG).d("Saavn: generated queries for \"$title\": $queries")

                            for (query in queries) {
                                val rawSongs = SaavnService.searchSongs(query).getOrNull()
                                if (!rawSongs.isNullOrEmpty()) {
                                    val matched = SaavnMatcher.best(rawSongs, target)
                                    if (matched != null) {
                                        bestSong = matched
                                        Timber.tag(TAG).d("Saavn: query \"$query\" matched: \"${matched.name}\" by ${matched.artists.primary.joinToString { it.name }} (id=${matched.id})")
                                        break
                                    }
                                }
                            }

                            if (bestSong != null) {
                                SaavnCache.putMatchedSong(videoId, bestSong)
                            }
                        }

                        if (bestSong == null) {
                            Timber.tag(TAG).d("Saavn: no matching candidate found — falling back to YT")
                            return@coroutineScope null
                        }

                        Timber.tag(TAG).i("Saavn: matched \"${bestSong.name}\" (id=${bestSong.id})")

                        // Step 3: Resolve stream URL (check cache first)
                        var streamUrl = SaavnCache.getStreamUrl(bestSong.id, quality.toApiValue())
                        if (streamUrl.isNullOrBlank()) {
                            streamUrl = SaavnService.selectBestUrl(bestSong.downloadUrl, quality.toApiValue())
                            if (streamUrl.isNullOrBlank()) {
                                streamUrl = SaavnService.getBestStreamUrl(bestSong.id, quality.toApiValue())
                            }
                            if (!streamUrl.isNullOrBlank()) {
                                SaavnCache.putStreamUrl(bestSong.id, quality.toApiValue(), streamUrl)
                            }
                        }

                        if (streamUrl.isNullOrBlank()) {
                            Timber.tag(TAG).d("Saavn: no stream URL for songId=${bestSong.id} — falling back to YT")
                            return@coroutineScope null
                        }

                        // Step 4: Calculate instantaneous content length without blocking HTTP ping
                        val bitrateBps = when (quality) {
                            SaavnAudioQuality.QUALITY_320 -> 320_000
                            SaavnAudioQuality.QUALITY_160 -> 160_000
                            SaavnAudioQuality.QUALITY_96  -> 96_000
                        }
                        val durSec = localSong?.song?.duration ?: bestSong.duration
                        val contentLength = durSec?.let { dur ->
                            (dur.toLong() * (bitrateBps / 8L))
                        }

                        // Await concurrent YouTube metadata for playbackTracking and audioConfig
                        val meta = metaDeferred.await()

                        Timber.tag(TAG).i("Saavn: streaming from JioSaavn (quality=${quality.toApiValue()}) resolved url in ultra-fast path for videoId=$videoId")

                        InnerTubeXPlayer.PlaybackData(
                            audioConfig      = meta?.playerConfig?.audioConfig,
                            videoDetails     = meta?.videoDetails,
                            playbackTracking = meta?.playbackTracking,
                            format           = PlayerResponse.StreamingData.Format(
                                itag             = when (quality) {
                                    SaavnAudioQuality.QUALITY_320 -> 141
                                    SaavnAudioQuality.QUALITY_160 -> 140
                                    SaavnAudioQuality.QUALITY_96  -> 139
                                },
                                url              = streamUrl,
                                mimeType         = "audio/mp4; codecs=\"mp4a.40.2\"",
                                bitrate          = bitrateBps,
                                width            = null,
                                height           = null,
                                contentLength    = contentLength,
                                quality          = quality.toApiValue(),
                                fps              = null,
                                qualityLabel     = null,
                                averageBitrate   = null,
                                audioQuality     = quality.toApiValue(),
                                approxDurationMs = null,
                                audioSampleRate  = null,
                                audioChannels    = null,
                                loudnessDb       = null,
                                lastModified     = null,
                                signatureCipher  = null,
                                cipher           = null,
                                audioTrack       = null,
                            ),
                            streamUrl              = streamUrl,
                            streamExpiresInSeconds = 3600,
                            streamClient           = "JioSaavn",
                            streamHeaders          = emptyMap(),
                            requireBoundedRange    = false,
                            rangeChunkSizeBytes    = 0L,
                            useRangeChunks         = false,
                            isSaavnStream          = true,
                        )
                    }
                }.getOrNull()

                if (saavnResult != null) {
                    return Result.success(saavnResult)
                }
                // Any exception or null → fall through to YouTube below
                Timber.tag(TAG).d("Saavn intercept failed or returned null — falling back to YouTube")
            }
        }
        // ── End JioSaavn intercept ───────────────────────────────────────────

        if (YouTube.cookie == null && YouTube.visitorData.isNullOrBlank()) {
            BotDetectionMitigator.rotateGuestSession()
        }

        context?.let { VideoSubstitute.remembered(it, videoId) }?.let { substituteId ->
            resolveSubstitute(videoId, substituteId, audioQuality, connectivityManager)
                .onSuccess { return Result.success(it) }
        }

        val firstAttempt = resolvePlaybackData(videoId, playlistId, audioQuality, connectivityManager, contentHints)

        if (firstAttempt.isFailure && YouTube.cookie == null) {
            Timber.tag(TAG).w("Playback failed for guest. Rotating session and retrying...")
            PlaybackLogManager.log(PlaybackLogLevel.BOT, "Playback failed for guest", "Triggering bot detection mitigation (rotating guest session)")
            BotDetectionMitigator.rotateGuestSession()
            val retryResult = resolvePlaybackData(videoId, playlistId, audioQuality, connectivityManager, contentHints)
            retryResult.onSuccess { BotDetectionMitigator.notifyPlaybackSuccess() }
            if (retryResult.isFailure) {
                val err = retryResult.exceptionOrNull()
                Timber.tag(TAG).e(err, "Stream resolution exhausted for $videoId after session rotation")
                PlaybackLogManager.log(
                    PlaybackLogLevel.ERROR,
                    "No playable stream",
                    "All clients failed for $videoId: ${err?.message ?: "unknown"}"
                )
            }
            return retryResult.orOtherSource(context, videoId, audioQuality, connectivityManager)
        }

        firstAttempt.onSuccess { BotDetectionMitigator.notifyPlaybackSuccess() }
        return firstAttempt.orOtherSource(context, videoId, audioQuality, connectivityManager)
    }

    /** A video of the song, else the stream that was turned down for being cut off: a part is better than nothing. */
    private suspend fun Result<InnerTubeXPlayer.PlaybackData>.orOtherSource(
        context: android.content.Context?,
        videoId: String,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
    ): Result<InnerTubeXPlayer.PlaybackData> {
        if (context == null || !isRefusedSong(this)) return this
        val substitute = playSubstitute(context, videoId, audioQuality, connectivityManager)
        if (substitute?.isSuccess == true) return substitute
        (exceptionOrNull() as? TruncatedStreamException)?.let { return Result.success(it.data) }
        return substitute ?: this
    }

    // The reason comes in the content language: "not a bot", "không phải là robot", "不是机器人".
    private val botWord = Regex("bot\\b|机器人|機器人", RegexOption.IGNORE_CASE)

    /** YouTube wants a sign-in from this network: every id is refused for now, which says nothing about the song. */
    fun isBotCheck(error: Throwable?): Boolean =
        generateSequence(error) { it.cause }.any { botWord.containsMatchIn(it.message.orEmpty()) }

    private fun isRefusedSong(result: Result<*>): Boolean {
        val error = result.exceptionOrNull() ?: return false
        return shouldTryVideoFallback(error) && !isBotCheck(error)
    }

    private suspend fun playSubstitute(
        context: android.content.Context,
        videoId: String,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
    ): Result<InnerTubeXPlayer.PlaybackData>? {
        for (substituteId in VideoSubstitute.candidates(videoId)) {
            val result = resolveSubstitute(videoId, substituteId, audioQuality, connectivityManager)
            if (result.isSuccess) {
                VideoSubstitute.remember(context, videoId, substituteId)
                PlaybackAvailability.markPlayable(videoId)
                return result
            }
            // More requests would only prolong the block.
            if (isBotCheck(result.exceptionOrNull())) return result
        }
        return null
    }

    /** The stream of the video [substituteId], played in place of [videoId]. */
    private suspend fun resolveSubstitute(
        videoId: String,
        substituteId: String,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
    ): Result<InnerTubeXPlayer.PlaybackData> =
        completeStream(substituteId) {
            InnerTubeXPlayer.playerResponseForPlayback(
                videoId = substituteId,
                audioQuality = audioQuality,
                connectivityManager = connectivityManager,
                allowBoundedRange = false,
            )
        }.onSuccess {
            Timber.tag(TAG).i("Playing video $substituteId in place of $videoId")
            PlaybackLogManager.log(PlaybackLogLevel.INFO, "Substitute video", "Playing $substituteId in place of $videoId")
        }

    private suspend fun resolvePlaybackData(
        videoId: String,
        playlistId: String? = null,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
        contentHints: ContentHints = ContentHints(),
    ): Result<InnerTubeXPlayer.PlaybackData> {
        Timber.tag(logTag).d("Fetching player response for videoId: ${videoId} via InnerTubeX")
        PlaybackLogManager.log(PlaybackLogLevel.INFO, "Resolving playback data", "Video: ${videoId}")
        println("[PLAYBACK_DEBUG] resolvePlaybackData (InnerTubeX) called: videoId=${videoId}")
        
        val mappedHints = com.vivimusic.tubex.extraction.ContentHints(
            isKidsContent = contentHints.isKidsContent,
            isExplicit = contentHints.isExplicit,
            isLive = contentHints.isLive,
            isUploaded = contentHints.isUploaded
        )
        return completeStream(videoId) {
            InnerTubeXPlayer.playerResponseForPlayback(
                videoId = videoId,
                playlistId = playlistId,
                audioQuality = audioQuality,
                connectivityManager = connectivityManager,
                contentHints = mappedHints,
                allowBoundedRange = false
            )
        }.let { audioResult ->
            if (audioResult.isSuccess || !shouldTryVideoFallback(audioResult.exceptionOrNull())) {
                audioResult
            } else {
                val fallback = FallbackStreamResolver.resolve(videoId, audioQuality)
                if (fallback == null) {
                    audioResult
                } else {
                    PlaybackLogManager.log(
                        PlaybackLogLevel.INFO,
                        "Fallback stream",
                        "Playing $videoId via ${fallback.client.clientName}"
                    )
                    PlaybackAvailability.markPlayable(videoId)
                    Result.success(
                        InnerTubeXPlayer.PlaybackData(
                            audioConfig = fallback.audioConfig,
                            videoDetails = fallback.videoDetails,
                            playbackTracking = fallback.playbackTracking,
                            format = fallback.format,
                            streamUrl = fallback.url,
                            streamExpiresInSeconds = 3600,
                            streamClient = if (fallback.isVideo) {
                                "video:${fallback.client.clientName}"
                            } else {
                                "fallback:${fallback.client.clientName}"
                            },
                            streamHeaders = mapOf(
                                "User-Agent" to fallback.client.userAgent,
                                "Referer" to YouTubeClient.REFERER_YOUTUBE,
                                "Origin" to YouTubeClient.ORIGIN_YOUTUBE,
                            ),
                            requireBoundedRange = fallback.format.itag != 0,
                            rangeChunkSizeBytes = 1024L * 1024L,
                            useRangeChunks = fallback.format.itag != 0,
                        )
                    )
                }
            }
        }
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
            val trusted = truncated == null && data.streamClient !in PO_TOKEN_GATED_CLIENTS
            if (trusted || FallbackStreamResolver.isFullyAccessible(
                    data.streamUrl,
                    data.format.contentLength,
                    data.streamHeaders["User-Agent"].orEmpty(),
                )
            ) {
                Timber.tag(TAG).i("Stream for $videoId from ${data.streamClient}")
                return result
            }
            Timber.tag(TAG).w("Direct stream for $videoId (${data.streamClient}) is truncated; trying another client")
            InnerTubeXPlayer.markStreamClientFailed(videoId, data.streamClient)
            if (truncated == null) truncated = Result.failure(TruncatedStreamException(data))
        }
        return truncated!!
    }

    private class TruncatedStreamException(val data: InnerTubeXPlayer.PlaybackData) :
        IllegalStateException("no playable stream: direct URL is truncated")

    private fun shouldTryVideoFallback(error: Throwable?): Boolean {
        var cause = error
        while (cause != null) {
            if (cause.javaClass.name.contains("StreamResolveException")) return true
            val message = cause.message.orEmpty()
            if (message.contains("no playable stream", ignoreCase = true) ||
                message.contains("UNPLAYABLE", ignoreCase = true) ||
                message.contains("playability status", ignoreCase = true)
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    /**
     * Simple player response intended to use for metadata only.
     * Stream URLs of this response might not work so don't use them.
     */
    suspend fun playerResponseForMetadata(
        videoId: String,
        playlistId: String? = null,
    ): Result<PlayerResponse> {
        Timber.tag(logTag).d("Fetching metadata-only player response for videoId: $videoId")
        return YouTube.player(videoId, playlistId, client = WEB_REMIX) // ANDROID_VR does not work with history
            .onSuccess { Timber.tag(logTag).d("Successfully fetched metadata") }
            .onFailure { Timber.tag(logTag).e(it, "Failed to fetch metadata") }
    }
}
