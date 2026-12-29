package com.x7.music.data

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.music.innertube.models.AlbumItem
import com.music.innertube.models.ArtistItem
import com.music.innertube.models.PlaylistItem
import com.music.innertube.models.SongItem
import com.music.innertube.models.YTItem
import kotlinx.serialization.Serializable

@Serializable
data class Song(
    val id: String,
    val title: String,
    val artist: String,
    val thumbnail: String?,
    val seconds: Int? = null,
)

/** Anything on a shelf. A [Kind.SONG] plays, the others open a page. */
@Serializable
data class Card(
    val kind: Kind,
    val id: String,
    val title: String,
    val subtitle: String,
    val thumbnail: String?,
    val seconds: Int? = null,
) {
    enum class Kind { SONG, ALBUM, PLAYLIST, ARTIST }

    fun toSong() = Song(id, title, subtitle, thumbnail, seconds)
}

@Serializable
data class Shelf(val title: String, val cards: List<Card>)

fun SongItem.toSong() = Song(id, title, artists.joinToString(", ") { it.name }, thumbnail, duration)

fun YTItem.toCard(): Card = when (this) {
    is SongItem -> toSong().toCard()
    is AlbumItem -> Card(Card.Kind.ALBUM, browseId, title, artists.orEmpty().joinToString(", ") { it.name }, thumbnail)
    is PlaylistItem -> Card(Card.Kind.PLAYLIST, id, title, author?.name.orEmpty(), thumbnail)
    is ArtistItem -> Card(Card.Kind.ARTIST, id, title, subtext.orEmpty(), thumbnail)
}

fun Song.toCard() = Card(Card.Kind.SONG, id, title, artist, thumbnail, seconds)

private val sizeSuffix = Regex("=[wsh]\\d[^/?]*$")

/** The picture at [px] instead of the size YouTube suggests: decoding large covers is what makes lists stutter. */
fun String.sized(px: Int): String =
    if ("googleusercontent.com" in this || "ggpht.com" in this) replace(sizeSuffix, "") + "=w$px-h$px-l90-rj" else this

private const val EXTRA_SECONDS = "seconds"

fun Song.toMediaItem(): MediaItem = MediaItem.Builder()
    .setMediaId(id)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setArtworkUri(thumbnail?.sized(480)?.let(Uri::parse))
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setExtras(Bundle().apply { putInt(EXTRA_SECONDS, seconds ?: 0) })
            .build()
    )
    .build()

fun MediaItem.toSong() = Song(
    id = mediaId,
    title = mediaMetadata.title?.toString().orEmpty(),
    artist = mediaMetadata.artist?.toString().orEmpty(),
    thumbnail = mediaMetadata.artworkUri?.toString(),
    seconds = mediaMetadata.extras?.getInt(EXTRA_SECONDS)?.takeIf { it > 0 },
)
