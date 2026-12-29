package com.x7.music.yt

import android.content.Context
import android.content.SharedPreferences

enum class AudioQuality { AUTO, HIGH, LOW }

/** Small settings of the YouTube code. Only the player process uses them. */
object YtPrefs {
    const val VISITOR_DATA = "visitor_data"

    fun of(context: Context): SharedPreferences = context.getSharedPreferences("yt", Context.MODE_PRIVATE)
}
