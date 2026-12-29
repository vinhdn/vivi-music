/*
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.x7.music.yt

import android.net.Uri
import com.music.innertube.YouTube
import com.music.innertube.models.YouTubeClient
import com.music.innertube.models.response.PlayerResponse
import com.vivimusic.tubex.cipher.CipherDeobfuscator
import com.vivimusic.tubex.cipher.EjsCipherSolver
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

    // MWEB first: the only one that still gives guests the whole of a video "made for kids".
    private val clients = listOf(
        YouTubeClient.MWEB,
        YouTubeClient.IOS,
        YouTubeClient.ANDROID_NO_SDK,
        YouTubeClient.TVHTML5,
        YouTubeClient.WEB,
    )

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    suspend fun resolve(videoId: String, audioQuality: AudioQuality): ResolvedStream? {
        // Without it the web clients answer "The page needs to be reloaded".
        val timestamp = runCatching { CipherDeobfuscator.signatureTimestamp() }.getOrNull()
        for (client in clients) {
            val response = runCatching {
                YouTube.player(videoId, client = client, signatureTimestamp = timestamp).getOrNull()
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

    private suspend fun resolveUrl(format: PlayerResponse.StreamingData.Format, videoId: String): String? {
        val direct = format.url?.takeIf { it.isNotBlank() }
        val cipher = format.signatureCipher ?: format.cipher
        val url = direct ?: cipher?.let { signed(it) ?: CipherDeobfuscator.deobfuscateStreamUrl(it, videoId) } ?: return null
        val uri = Uri.parse(url)
        val n = uri.getQueryParameter("n") ?: return url
        val solved = runCatching { EjsCipherSolver.transformN(n, false) }
            .onFailure { Timber.tag(TAG).w("n not solved: ${it.message}") }.getOrNull()
        if (solved.isNullOrEmpty() || solved == n) return CipherDeobfuscator.transformNParamInUrl(url)
        val rebuilt = uri.buildUpon().clearQuery()
        for (name in uri.queryParameterNames) rebuilt.appendQueryParameter(name, if (name == "n") solved else uri.getQueryParameter(name))
        return rebuilt.build().toString()
    }

    /** The address in a signatureCipher ("s=…&sp=sig&url=…"), with its signature solved by the player script itself. */
    private suspend fun signed(cipher: String): String? = runCatching {
        val parts = Uri.parse("?$cipher")
        val url = parts.getQueryParameter("url") ?: return null
        val signature = parts.getQueryParameter("s")?.let { EjsCipherSolver.deobfuscateSignature(it, false) } ?: return null
        Uri.parse(url).buildUpon().appendQueryParameter(parts.getQueryParameter("sp") ?: "signature", signature).build().toString()
    }.onFailure { Timber.tag(TAG).w("signature not solved: ${it.message}") }.getOrNull()
}
