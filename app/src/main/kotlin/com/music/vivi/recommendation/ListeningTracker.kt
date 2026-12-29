/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.recommendation

import android.os.SystemClock
import com.music.vivi.models.MediaMetadata

/** Measures how long each song is really heard, and tells the [Recommender] what that says. */
class ListeningTracker {
    private var song: Track? = null
    private var since = 0L
    private var heard = 0L
    private var skips = 0

    fun playing(now: Boolean) {
        val time = SystemClock.elapsedRealtime()
        if (since > 0) heard += time - since
        since = if (now) time else 0L
    }

    /** The song heard until now ends. True when the last two were both [skipped]: what comes next is wrong too. */
    fun next(next: MediaMetadata?, playing: Boolean, finished: Boolean, skipped: Boolean, save: (Track, Float) -> Unit): Boolean {
        playing(false)
        val ended = song
        val value = ended?.let { Taste.value(heard, (it.seconds ?: 0) * 1000L, finished, skipped) }
        song = next?.toTrack()
        heard = 0
        playing(playing)
        if (ended == null || value == null) return false
        if (value < 0) {
            save(ended, value)
            skips++
        } else {
            skips = 0
        }
        if (value > 0) Recommender.enjoyed = ended
        return (skips >= 2).also { if (it) skips = 0 }
    }
}
