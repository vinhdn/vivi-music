/*
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.utils

import com.music.innertube.YouTube
import com.music.innertube.models.YouTubeClient
import com.music.innertube.models.response.PlayerResponse
import com.music.vivi.constants.AudioQuality
import com.music.vivi.utils.cipher.CipherDeobfuscator
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Extra stream resolution using clients that the main extractor does not cover.
 *
 * Some uploads are rejected by the extractor's client set even though another
 * client returns a perfectly usable audio stream. When no audio-only stream
 * exists, a muxed video format (video + audio in one file) is used instead:
 * ExoPlayer plays its audio track, so the song still works.
 */
object FallbackStreamResolver {
    private const val TAG = "FallbackStreamResolver"

    data class ResolvedStream(
        val url: String,
        val format: PlayerResponse.StreamingData.Format,
        val client: YouTubeClient,
        val videoDetails: PlayerResponse.VideoDetails?,
        val playbackTracking: PlayerResponse.PlaybackTracking?,
        val audioConfig: PlayerResponse.PlayerConfig.AudioConfig?,
        val isVideo: Boolean,
    )

    private val clients = listOf(
        YouTubeClient.IOS,
        YouTubeClient.ANDROID_NO_SDK,
        YouTubeClient.MWEB,
        YouTubeClient.TVHTML5,
        YouTubeClient.WEB,
    )

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    suspend fun resolve(videoId: String, audioQuality: AudioQuality): ResolvedStream? {
        for (client in clients) {
            val response = runCatching {
                YouTube.player(videoId, client = client).getOrNull()
            }.getOrNull() ?: continue
            if (response.playabilityStatus.status != "OK") {
                Timber.tag(TAG).d("${client.clientName}: ${response.playabilityStatus.status}")
                continue
            }
            val streaming = response.streamingData ?: continue

            val audioFormats = streaming.adaptiveFormats
                .filter { it.mimeType.startsWith("audio/") }
                .sortedBy { it.bitrate }
            val preferredAudio = when (audioQuality) {
                AudioQuality.LOW -> audioFormats.firstOrNull()
                else -> audioFormats.lastOrNull()
            }
            if (preferredAudio != null) {
                val url = resolveUrl(preferredAudio, videoId)
                if (url != null && isFullyAccessible(url, preferredAudio.contentLength, client.userAgent)) {
                    Timber.tag(TAG).i("Using ${client.clientName} audio itag=${preferredAudio.itag} for $videoId")
                    return ResolvedStream(
                        url = url,
                        format = preferredAudio,
                        client = client,
                        videoDetails = response.videoDetails,
                        playbackTracking = response.playbackTracking,
                        audioConfig = response.playerConfig?.audioConfig,
                        isVideo = false,
                    )
                }
                if (url != null) {
                    Timber.tag(TAG).w(
                        "${client.clientName} audio itag=${preferredAudio.itag} is truncated for $videoId"
                    )
                }
            }

            val muxed = streaming.formats.orEmpty()
                .filter { it.width != null && it.mimeType.startsWith("video/") }
            val videoWithAudio = streaming.adaptiveFormats
                .filter { it.width != null && it.mimeType.startsWith("video/") && hasAudioCodec(it) }
            val videoFormat = (muxed + videoWithAudio)
                .sortedBy { it.height ?: Int.MAX_VALUE }
                .firstOrNull()
            if (videoFormat != null) {
                val url = resolveUrl(videoFormat, videoId)
                if (url != null && isFullyAccessible(url, videoFormat.contentLength, client.userAgent)) {
                    Timber.tag(TAG).i(
                        "Using ${client.clientName} muxed itag=${videoFormat.itag} " +
                            "${videoFormat.width}x${videoFormat.height} for $videoId"
                    )
                    return ResolvedStream(
                        url = url,
                        format = videoFormat,
                        client = client,
                        videoDetails = response.videoDetails,
                        playbackTracking = response.playbackTracking,
                        audioConfig = response.playerConfig?.audioConfig,
                        isVideo = true,
                    )
                }
                if (url != null) {
                    Timber.tag(TAG).w(
                        "${client.clientName} muxed itag=${videoFormat.itag} is truncated for $videoId"
                    )
                }
            }

            val manifestUrl = streaming.hlsManifestUrl ?: streaming.dashManifestUrl
            if (manifestUrl != null) {
                val mimeType = if (streaming.hlsManifestUrl != null) {
                    "application/x-mpegURL"
                } else {
                    "application/dash+xml"
                }
                Timber.tag(TAG).i("Using ${client.clientName} manifest for $videoId")
                return ResolvedStream(
                    url = manifestUrl,
                    format = PlayerResponse.StreamingData.Format(
                        itag = 0,
                        url = manifestUrl,
                        mimeType = mimeType,
                        bitrate = 0,
                        width = null,
                        height = null,
                        contentLength = null,
                        quality = "",
                        fps = null,
                        qualityLabel = null,
                        averageBitrate = null,
                        audioQuality = null,
                        approxDurationMs = null,
                        audioSampleRate = null,
                        audioChannels = null,
                        loudnessDb = null,
                        lastModified = null,
                        signatureCipher = null,
                        cipher = null,
                        audioTrack = null,
                    ),
                    client = client,
                    videoDetails = response.videoDetails,
                    playbackTracking = response.playbackTracking,
                    audioConfig = response.playerConfig?.audioConfig,
                    isVideo = true,
                )
            }
        }
        return null
    }

    /**
     * YouTube may serve only the first minute of a direct URL unless the request
     * carries a platform PO token. ExoPlayer would play that prefix and then hit
     * a 403, so only accept URLs that can also serve the end of the file.
     */
    fun isFullyAccessible(
        url: String,
        contentLength: Long?,
        userAgent: String,
    ): Boolean {
        val length = contentLength?.takeIf { it > 1L } ?: return true
        val start = length - 2
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Referer", YouTubeClient.REFERER_YOUTUBE)
            .header("Origin", YouTubeClient.ORIGIN_YOUTUBE)
            .header("Range", "bytes=$start-${start + 1}")
            .build()
        return runCatching {
            probeClient.newCall(request).execute().use { response ->
                response.code == 200 || response.code == 206
            }
        }.getOrDefault(false)
    }

    private fun hasAudioCodec(format: PlayerResponse.StreamingData.Format): Boolean {
        if (format.audioTrack != null) return true
        val mime = format.mimeType.lowercase()
        return mime.contains("mp4a") ||
            mime.contains("opus") ||
            mime.contains("vorbis") ||
            mime.contains("ac-3") ||
            mime.contains("ec-3")
    }

    private suspend fun resolveUrl(
        format: PlayerResponse.StreamingData.Format,
        videoId: String,
    ): String? {
        val directUrl = format.url
        val ciphered = format.signatureCipher ?: format.cipher
        val url = when {
            !directUrl.isNullOrBlank() -> directUrl
            !ciphered.isNullOrBlank() -> CipherDeobfuscator.deobfuscateStreamUrl(ciphered, videoId)
            else -> null
        } ?: return null
        if (url.isBlank()) return null
        return CipherDeobfuscator.transformNParamInUrl(url)
    }
}
