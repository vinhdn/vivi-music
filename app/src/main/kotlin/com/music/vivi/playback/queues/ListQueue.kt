/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.playback.queues

import androidx.media3.common.MediaItem
import com.music.vivi.extensions.metadata
import com.music.vivi.extensions.toMediaItem
import com.music.vivi.models.MediaMetadata
import com.music.vivi.recommendation.Recommender
import com.music.vivi.recommendation.toTrack

class ListQueue(
    val title: String? = null,
    val items: List<MediaItem>,
    val startIndex: Int = 0,
    val position: Long = 0L,
    val isRadio: Boolean = false,
) : SuggestingQueue {
    // A radio that was playing when the car was switched off goes on from the song it had reached.
    private val given = items.mapNotNullTo(ArrayList()) { it.metadata?.toTrack() }
    private var started = false
    override val suggested: Set<String>
        get() = if (isRadio) given.mapTo(HashSet()) { it.id } else emptySet()

    override val preloadItem: MediaMetadata?
        get() = items.getOrNull(startIndex)?.metadata

    override suspend fun getInitialStatus() = Queue.Status(title, items, startIndex, position).also { started = true }

    override fun hasNextPage(): Boolean = isRadio && started && preloadItem != null

    override suspend fun nextPage(): List<MediaItem> {
        val anchor = preloadItem?.toTrack() ?: return emptyList()
        return Recommender.next(anchor, given).onEach { given += it.toTrack() }.map { it.toMediaItem() }
    }
}
