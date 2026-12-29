package com.x7.music.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.x7.music.yt.InnerTubeXPlayer
import com.x7.music.yt.StreamResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Why a song did not play, for the message on screen and for what the player does next. */
class SongException(val reason: Reason, cause: Throwable?) : IOException(cause) {
    enum class Reason { NETWORK, BLOCKED, UNAVAILABLE }
}

/** The stream address of each song, asked for once and shared by the player and the look-ahead for the next song. */
class Streams(private val scope: CoroutineScope, private val ready: Deferred<Unit>) {
    class Stream(val url: String, val headers: Map<String, String>, val client: String, val chunk: Long, val length: Long, val expiresAt: Long)

    private val streams = ConcurrentHashMap<String, Deferred<Stream>>()

    @Synchronized
    fun get(id: String): Deferred<Stream> {
        streams[id]?.let { if (isUsable(it)) return it }
        return scope.async {
            ready.await()
            val data = StreamResolver.resolve(id).getOrElse { throw SongException(reason(it), it) }
            data.toStream()
        }.also { streams[id] = it }
    }

    private fun isUsable(stream: Deferred<Stream>): Boolean {
        if (!stream.isCompleted) return true
        if (stream.isCancelled || stream.getCompletionExceptionOrNull() != null) return false
        return stream.getCompleted().expiresAt > System.currentTimeMillis()
    }

    /** YouTube refused the address after all: the next [get] must come from another client. */
    fun rejected(id: String, stream: Stream) {
        InnerTubeXPlayer.markStreamClientFailed(id, stream.client)
        streams.remove(id)
    }

    fun forget(id: String) {
        streams.remove(id)
    }

    private fun InnerTubeXPlayer.PlaybackData.toStream() = Stream(
        url = streamUrl,
        headers = streamHeaders,
        client = streamClient,
        chunk = if (requireBoundedRange || useRangeChunks) rangeChunkSizeBytes else 0L,
        length = format.contentLength ?: C.LENGTH_UNSET.toLong(),
        expiresAt = System.currentTimeMillis() + (streamExpiresInSeconds - 60).coerceAtLeast(30) * 1000L,
    )

    private fun reason(error: Throwable) = when {
        StreamResolver.isBotCheck(error) -> SongException.Reason.BLOCKED
        StreamResolver.isRefusedSong(error) -> SongException.Reason.UNAVAILABLE
        generateSequence(error) { it.cause }.any { it is IOException } -> SongException.Reason.NETWORK
        else -> SongException.Reason.UNAVAILABLE
    }
}

/**
 * Reads a song from its stream address, found when first needed: below the disk cache, so a cached song never asks
 * YouTube. Some addresses only serve bounded ranges; those are read one [Streams.Stream.chunk] after the other.
 */
@OptIn(UnstableApi::class)
class SongDataSource(private val streams: Streams, private val http: DataSource) : BaseDataSource(true) {
    private var stream: Streams.Stream? = null
    private var spec: DataSpec? = null
    private var position = 0L
    private var end = C.LENGTH_UNSET.toLong()
    private var chunkLeft = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val id = requireNotNull(dataSpec.key) { "a song without its id" }
        val found = runBlocking { streams.get(id).await() }
        stream = found
        spec = dataSpec
        position = dataSpec.position
        end = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> position + dataSpec.length
            else -> found.length
        }
        val length = openRange()
        opened = true
        transferStarted(dataSpec)
        if (end != C.LENGTH_UNSET.toLong()) return end - position
        if (found.chunk == 0L && length != C.LENGTH_UNSET.toLong()) end = position + length
        return if (found.chunk == 0L) length else C.LENGTH_UNSET.toLong()
    }

    private fun openRange(): Long {
        val found = stream!!
        val left = if (end == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else end - position
        chunkLeft = when {
            found.chunk == 0L -> left
            left == C.LENGTH_UNSET.toLong() -> found.chunk
            else -> minOf(left, found.chunk)
        }
        val request = spec!!.buildUpon()
            .setUri(found.url)
            .setHttpRequestHeaders(spec!!.httpRequestHeaders + found.headers)
            .setPosition(position)
            .setLength(chunkLeft)
            .build()
        try {
            return http.open(request)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode == 403 || e.responseCode == 410) streams.rejected(spec!!.key!!, found)
            throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            if (end != C.LENGTH_UNSET.toLong() && position >= end) return C.RESULT_END_OF_INPUT
            val read = if (chunkLeft == 0L) C.RESULT_END_OF_INPUT else http.read(buffer, offset, length)
            if (read != C.RESULT_END_OF_INPUT) {
                position += read
                if (chunkLeft != C.LENGTH_UNSET.toLong()) chunkLeft -= read
                bytesTransferred(read)
                return read
            }
            // The end of a chunk is the end of the song only when the server had less than was asked for.
            if (stream!!.chunk == 0L || chunkLeft != 0L) return C.RESULT_END_OF_INPUT
            http.close()
            openRange()
        }
    }

    override fun getUri(): Uri? = http.uri

    override fun close() {
        try {
            http.close()
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
