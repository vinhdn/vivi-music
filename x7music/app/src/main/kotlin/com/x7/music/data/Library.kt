package com.x7.music.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Liked and recently played songs, and how each listen went. Every call reads or writes the disk: use it off the main thread. */
class Library private constructor(context: Context) : SQLiteOpenHelper(context, "library.db", null, 3) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE song (id TEXT PRIMARY KEY, title TEXT NOT NULL, artist TEXT NOT NULL, thumbnail TEXT, " +
                "seconds INTEGER, liked_at INTEGER NOT NULL DEFAULT 0, played_at INTEGER NOT NULL DEFAULT 0, " +
                "remote INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX song_liked ON song(liked_at)")
        db.execSQL("CREATE INDEX song_played ON song(played_at)")
        addListens(db)
        addSaved(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        addListens(db)
        addSaved(db)
        val columns = db.rawQuery("PRAGMA table_info(song)", null).use { c -> List(c.count) { c.moveToNext(); c.getString(1) } }
        if ("remote" !in columns) db.execSQL("ALTER TABLE song ADD COLUMN remote INTEGER NOT NULL DEFAULT 0")
    }

    /** Artists, albums and playlists. Here and for songs, remote says that the like came from the account, or is there too. */
    private fun addSaved(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS saved (kind TEXT NOT NULL, id TEXT NOT NULL, title TEXT NOT NULL, subtitle TEXT NOT NULL, " +
                "thumbnail TEXT, at INTEGER NOT NULL, remote INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (kind, id))"
        )
    }

    /** Both processes may come here one after the other: the second must find nothing left to do. */
    private fun addListens(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS listen (song TEXT NOT NULL, at INTEGER NOT NULL, value REAL NOT NULL, kids INTEGER NOT NULL)")
    }

    fun liked(): List<Song> = songs("liked_at", 1000)
    fun recent(limit: Int = 100): List<Song> = songs("played_at", limit)

    fun likedIds(): Set<String> = readableDatabase.rawQuery("SELECT id FROM song WHERE liked_at > 0", null).use { c ->
        HashSet<String>(c.count * 2).apply { while (c.moveToNext()) add(c.getString(0)) }
    }

    fun saved(kind: Card.Kind): List<Card> = readableDatabase.rawQuery(
        "SELECT id, title, subtitle, thumbnail FROM saved WHERE kind = ? ORDER BY at DESC", arrayOf(kind.name)
    ).use { c -> List(c.count) { c.moveToNext(); Card(kind, c.getString(0), c.getString(1), c.getString(2), c.getString(3)) } }

    fun isSaved(card: Card): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM saved WHERE kind = ? AND id = ?", arrayOf(card.kind.name, card.id)).use { it.moveToFirst() }

    fun setSaved(card: Card, saved: Boolean) {
        if (saved) writableDatabase.save(card, System.currentTimeMillis(), remote = false)
        else writableDatabase.delete("saved", "kind = ? AND id = ?", arrayOf(card.kind.name, card.id))
    }

    private fun SQLiteDatabase.save(card: Card, at: Long, remote: Boolean) {
        val row = ContentValues().apply {
            put("kind", card.kind.name)
            put("id", card.id)
            put("title", card.title)
            put("subtitle", card.subtitle)
            put("thumbnail", card.thumbnail)
            put("at", at)
            put("remote", remote)
        }
        insertWithOnConflict("saved", null, row, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // region Account

    /** [songs] are the likes of the account, the latest first. Those taken back there go here too, when all were [complete]. */
    fun syncLikes(songs: List<Song>, complete: Boolean) = transaction {
        val old = rawQuery("SELECT id FROM song WHERE remote = 1", null).use { c -> List(c.count) { c.moveToNext(); c.getString(0) } }
        if (complete) for (id in old - songs.mapTo(HashSet()) { it.id }) {
            execSQL("UPDATE song SET liked_at = 0, remote = 0 WHERE id = ?", arrayOf(id))
        }
        val now = System.currentTimeMillis()
        songs.forEachIndexed { i, song ->
            insertWithOnConflict("song", null, song.row(), SQLiteDatabase.CONFLICT_IGNORE)
            execSQL("UPDATE song SET liked_at = CASE liked_at WHEN 0 THEN ? ELSE liked_at END, remote = 1 WHERE id = ?", arrayOf<Any>(now - i * 1000L, song.id))
        }
    }

    fun likedOnAccount(id: String) = writableDatabase.execSQL("UPDATE song SET remote = 1 WHERE id = ? AND liked_at > 0", arrayOf(id))

    fun syncSaved(kind: Card.Kind, cards: List<Card>) = transaction {
        delete("saved", "kind = ? AND remote = 1", arrayOf(kind.name))
        val now = System.currentTimeMillis()
        cards.forEachIndexed { i, card -> save(card, now - i * 1000L, remote = true) }
    }

    fun forgetAccount() = transaction {
        execSQL("UPDATE song SET liked_at = 0, remote = 0 WHERE remote = 1")
        delete("saved", "remote = 1", null)
    }

    private fun transaction(work: SQLiteDatabase.() -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.work()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // endregion

    private fun Song.row() = ContentValues().apply {
        put("id", id)
        put("title", title)
        put("artist", artist)
        put("thumbnail", thumbnail)
        put("seconds", seconds)
    }

    fun setLiked(song: Song, liked: Boolean) = stamp(song, "liked_at", if (liked) System.currentTimeMillis() else 0L)
    fun played(song: Song) = stamp(song, "played_at", System.currentTimeMillis())

    /** See [Listen]. */
    fun heard(song: Song, value: Float, kids: Boolean) {
        writableDatabase.insertWithOnConflict("song", null, song.row(), SQLiteDatabase.CONFLICT_IGNORE)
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
