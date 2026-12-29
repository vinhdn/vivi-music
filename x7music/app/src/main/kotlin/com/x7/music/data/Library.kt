package com.x7.music.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Liked and recently played songs, and how each listen went. Every call reads or writes the disk: use it off the main thread. */
class Library private constructor(context: Context) : SQLiteOpenHelper(context, "library.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE song (id TEXT PRIMARY KEY, title TEXT NOT NULL, artist TEXT NOT NULL, thumbnail TEXT, " +
                "seconds INTEGER, liked_at INTEGER NOT NULL DEFAULT 0, played_at INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX song_liked ON song(liked_at)")
        db.execSQL("CREATE INDEX song_played ON song(played_at)")
        addListens(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = addListens(db)

    /** Both processes may come here one after the other: the second must find nothing left to do. */
    private fun addListens(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS listen (song TEXT NOT NULL, at INTEGER NOT NULL, value REAL NOT NULL, kids INTEGER NOT NULL)")
    }

    fun liked(): List<Song> = songs("liked_at", 1000)
    fun recent(limit: Int = 100): List<Song> = songs("played_at", limit)

    fun isLiked(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM song WHERE id = ? AND liked_at > 0", arrayOf(id)).use { it.moveToFirst() }

    fun setLiked(song: Song, liked: Boolean) = stamp(song, "liked_at", if (liked) System.currentTimeMillis() else 0L)
    fun played(song: Song) = stamp(song, "played_at", System.currentTimeMillis())

    /** See [Listen]. */
    fun heard(song: Song, value: Float, kids: Boolean) {
        val known = ContentValues().apply {
            put("id", song.id)
            put("title", song.title)
            put("artist", song.artist)
            put("thumbnail", song.thumbnail)
            put("seconds", song.seconds)
        }
        writableDatabase.insertWithOnConflict("song", null, known, SQLiteDatabase.CONFLICT_IGNORE)
        val row = ContentValues().apply {
            put("song", song.id)
            put("at", System.currentTimeMillis())
            put("value", value)
            put("kids", kids)
        }
        val id = writableDatabase.insertOrThrow("listen", null, row)
        writableDatabase.delete("listen", "rowid <= ?", arrayOf("${id - MAX_LISTENS}"))
    }

    fun listens(): List<Listen> = readableDatabase.rawQuery(
        "SELECT id, title, artist, thumbnail, seconds, at, value, kids FROM listen JOIN song ON id = song", null
    ).use { c ->
        List(c.count) {
            c.moveToNext()
            Listen(c.song(), c.getLong(5), c.getFloat(6), c.getInt(7) != 0)
        }
    }

    private fun Cursor.song() = Song(getString(0), getString(1), getString(2), getString(3), if (isNull(4)) null else getInt(4))

    private fun songs(column: String, limit: Int): List<Song> = readableDatabase.rawQuery(
        "SELECT id, title, artist, thumbnail, seconds FROM song WHERE $column > 0 ORDER BY $column DESC LIMIT $limit", null
    ).use { c ->
        List(c.count) {
            c.moveToNext()
            c.song()
        }
    }

    private fun stamp(song: Song, column: String, value: Long) {
        val db = writableDatabase
        val row = ContentValues().apply {
            put("title", song.title)
            put("artist", song.artist)
            put("thumbnail", song.thumbnail)
            song.seconds?.let { put("seconds", it) }
            put(column, value)
        }
        db.beginTransaction()
        try {
            if (db.update("song", row, "id = ?", arrayOf(song.id)) == 0) {
                db.insertOrThrow("song", null, row.apply { put("id", song.id) })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        private const val MAX_LISTENS = 3000
        @Volatile private var instance: Library? = null

        /** The window and the player each have one, in their own process; SQLite's file locks keep them apart. */
        fun get(context: Context): Library =
            instance ?: synchronized(this) { instance ?: Library(context.applicationContext).also { instance = it } }
    }
}
