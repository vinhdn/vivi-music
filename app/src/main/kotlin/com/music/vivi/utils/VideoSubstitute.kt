/*
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.utils

import android.content.Context
import com.music.innertube.YouTube
import com.music.innertube.models.SongItem
import timber.log.Timber
import java.text.Normalizer
import kotlin.math.abs

/**
 * Ordinary YouTube videos of a song whose own id cannot be streamed.
 *
 * YouTube Music's own "song" ids are often refused to guests on every client, while a normal video of the same song
 * plays. The choice is remembered: the player cache is keyed by the song id, so the audio behind it must not change,
 * and later plays skip the slow round of refused clients.
 */
object VideoSubstitute {
    private const val TAG = "VideoSubstitute"
    private const val PREFS = "video_substitutes"

    /** Children's songs need several: their "made for kids" videos are refused to guests as well, in about 0.3 s each. */
    private const val MAX_CANDIDATES = 10
    private const val MAX_DURATION_DIFF_SECONDS = 60

    private val diacritics = Regex("\\p{Mn}+")
    private val bracketed = Regex("[(\\[].*?[)\\]]")
    private val notWord = Regex("[^\\p{L}\\p{N}]+")

    fun remembered(context: Context, videoId: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(videoId, null)

    fun remember(context: Context, videoId: String, substituteId: String) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(videoId, substituteId).apply()

    /** Ids of videos of the same song, best match first. */
    suspend fun candidates(videoId: String): List<String> {
        val song = YouTube.queue(listOf(videoId)).getOrNull()?.firstOrNull() ?: return emptyList()
        val query = (listOf(song.title) + song.artists.map { it.name }).joinToString(" ")
        val videos = YouTube.search(query, YouTube.SearchFilter.FILTER_VIDEO)
            .onFailure { Timber.tag(TAG).w(it, "video search failed for $videoId") }
            .getOrNull()?.items.orEmpty()
            .filterIsInstance<SongItem>()
        return rank(song, videos).take(MAX_CANDIDATES).map { it.id }
            .also { Timber.tag(TAG).i("${it.size} of ${videos.size} videos may stand in for $videoId: $it") }
    }

    /** Videos with the song's title and about its length; those by the same artist first, then the closest in length. */
    internal fun rank(song: SongItem, videos: List<SongItem>): List<SongItem> {
        val title = normalize(song.title.replace(bracketed, " ")).ifBlank { normalize(song.title) }
        if (title.isBlank()) return emptyList()
        val artists = song.artists.map { normalize(it.name) }.filter { it.isNotBlank() }

        fun durationDiff(video: SongItem): Int {
            val wanted = song.duration ?: return 0
            return abs((video.duration ?: return Int.MAX_VALUE) - wanted)
        }

        fun byArtist(video: SongItem): Boolean {
            val text = " ${normalize(video.title)} ${video.artists.joinToString(" ") { normalize(it.name) }} "
            return artists.any { " $it " in text }
        }

        return videos
            .filter { it.id != song.id && " $title " in " ${normalize(it.title)} " }
            .filter { durationDiff(it) <= MAX_DURATION_DIFF_SECONDS }
            .sortedWith(compareByDescending<SongItem> { byArtist(it) }.thenBy { durationDiff(it) })
    }

    private fun normalize(text: String): String =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            .replace(diacritics, "")
            .replace('đ', 'd')
            .replace(notWord, " ")
            .trim()
}
