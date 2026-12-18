/*
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.playback

import android.content.Context
import androidx.datastore.preferences.core.edit
import com.music.vivi.constants.UnplayableSongIdsKey
import com.music.vivi.utils.dataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Song ids that YouTube reports as having no playable stream.
 *
 * These are remembered so they can be removed from queues and hidden in
 * lists instead of failing every time the user taps them.
 */
object PlaybackAvailability {
    private lateinit var appContext: Context

    private val _unplayableSongIds = MutableStateFlow<Set<String>>(emptySet())
    val unplayableSongIds: StateFlow<Set<String>> = _unplayableSongIds.asStateFlow()

    fun init(context: Context, scope: CoroutineScope) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            appContext.dataStore.data
                .map { it[UnplayableSongIdsKey].orEmpty() }
                .collect { _unplayableSongIds.value = it }
        }
    }

    fun isUnplayable(mediaId: String): Boolean = mediaId in _unplayableSongIds.value

    suspend fun markUnplayable(mediaId: String) {
        if (mediaId.isBlank()) return
        if (!::appContext.isInitialized) return
        appContext.dataStore.edit { prefs ->
            prefs[UnplayableSongIdsKey] = prefs[UnplayableSongIdsKey].orEmpty() + mediaId
        }
        _unplayableSongIds.value = _unplayableSongIds.value + mediaId
    }

    suspend fun markPlayable(mediaId: String) {
        if (mediaId.isBlank() || !::appContext.isInitialized) return
        appContext.dataStore.edit { prefs ->
            prefs[UnplayableSongIdsKey] = prefs[UnplayableSongIdsKey].orEmpty() - mediaId
        }
        _unplayableSongIds.value = _unplayableSongIds.value - mediaId
    }

    suspend fun clear() {
        if (!::appContext.isInitialized) return
        appContext.dataStore.edit { prefs ->
            prefs.remove(UnplayableSongIdsKey)
        }
        _unplayableSongIds.value = emptySet()
    }
}
