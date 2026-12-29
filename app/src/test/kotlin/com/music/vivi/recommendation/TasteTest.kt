/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.recommendation

import com.music.vivi.recommendation.Track
import com.music.vivi.recommendation.Taste.Companion.artists
import com.music.vivi.recommendation.Taste.Companion.titleKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TasteTest {
    private val now = 1_800_000_000_000L
    private val day = 24 * 60 * 60 * 1000L
    private fun song(title: String, artist: String, seconds: Int? = 240) = Track("$title/$artist", title, artist, seconds)
    private fun listen(song: Track, value: Float, daysAgo: Int, kids: Boolean = false) = Listen(song, now - daysAgo * day, value, kids)
    private fun taste(listens: List<Listen> = emptyList(), liked: List<Track> = emptyList(), kids: Boolean = false, seed: Int = 1) =
        Taste(listens, liked, kids, now, Random(seed))

    /** 40 songs by 20 artists, two each. */
    private val radio = List(40) { song("Bài số $it", "Ca sĩ ${'a' + it % 20}") }
    private fun source(songs: List<Track> = radio) = listOf(Taste.Source(songs, 1.0))

    @Test
    fun `an artist enjoyed comes more often, one skipped less often`() {
        val liked = List(6) { listen(song("Hay $it", "Ca sĩ m"), 1f, 5) }
        val skipped = List(6) { listen(song("Dở $it", "Ca sĩ c"), -1f, 5) }
        fun times(artist: String, listens: List<Listen>) =
            (1..200).count { seed -> taste(listens, seed = seed).pick(source(), emptyList(), 10).any { it.artist == artist } }
        assertTrue(times("Ca sĩ m", liked) > times("Ca sĩ m", emptyList()) + 40)
        assertTrue(times("Ca sĩ c", skipped) < times("Ca sĩ c", emptyList()) - 40)
    }

    @Test
    fun `the same artist never comes twice in a row while there are others`() {
        val fan = List(20) { listen(song("Hay $it", "Ca sĩ a"), 1f, 3) }
        val songs = List(10) { song("Của a $it", "Ca sĩ a") } + radio
        repeat(50) { seed ->
            val queue = listOf(song("Đang nghe", "Ca sĩ a"))
            val all = queue + taste(fan, seed = seed).pick(source(songs), queue, 10)
            assertTrue(all.zipWithNext().none { (a, b) -> a.artist == b.artist })
        }
        val only = List(5) { song("Của a $it", "Ca sĩ a") }
        assertEquals(5, taste().pick(source(only), emptyList(), 10).size)
    }

    @Test
    fun `a song just heard, a skipped one and another version of one in the queue stay out`() {
        val heard = radio[0]
        val skipped = radio[1]
        val picked = taste(listOf(listen(heard, 1f, 0), listen(skipped, -1f, 1)))
            .pick(source(radio + song("Lạc Trôi (Remix) | Official", "DJ")), listOf(song("Lạc Trôi", "Sơn Tùng M-TP")), 40)
        assertFalse(skipped in picked)
        assertTrue(picked.none { it.artist == "DJ" })
        assertTrue(heard !in picked.take(10))
    }

    @Test
    fun `at least one song in four is by someone new`() {
        val known = ('a'..'o').flatMap { a -> List(4) { listen(song("Hay $it", "Ca sĩ $a"), 1f, 2) } }
        val old = ('a'..'o').map { "Ca sĩ $it" }
        val picked = taste(known).pick(source(), emptyList(), 12)
        assertTrue(picked.count { it.artist !in old } >= 3)
        assertTrue(picked.count { it.artist in old } >= 6)
    }

    @Test
    fun `songs for children and the others do not mix`() {
        val duck = song("Một Con Vịt", "Xuân Mai")
        val history = List(9) { listen(duck, 1f, 1, kids = true) } + listen(radio[3], 1f, 9)
        assertEquals(listOf(radio[3]), taste(history).favourites)
        assertEquals(listOf(duck), taste(history, kids = true).favourites)
        assertFalse(duck in taste(history).pick(source(listOf(duck) + radio), emptyList(), 40))
        assertTrue(duck in taste(history, kids = true).pick(source(listOf(duck) + radio), emptyList(), 10))
        assertTrue(Taste.isKids(song("Chú Ếch Con", "Bé Bảo An")))
        for (adult in listOf(song("Em Bé", "AMEE, Karik"), song("Lớn Rồi Còn Khóc Nhè", "Trúc Nhân"), song("Chờ Em", "Bích Phương")))
            assertFalse(adult.title, Taste.isKids(adult))
    }

    @Test
    fun `a song in several radios goes before one that is high in a single one`() {
        val shared = radio[12]
        val sources = listOf(radio, radio.reversed().filter { it != shared }.toMutableList().apply { add(2, shared) }).map { Taste.Source(it, 1.0) }
        val first = (1..200).count { taste(seed = it).pick(sources, emptyList(), 5).contains(shared) }
        val alone = (1..200).count { taste(seed = it).pick(source(), emptyList(), 5).contains(shared) }
        assertTrue("$first > $alone", first > alone + 60)
    }

    @Test
    fun `remixes stay back unless one was asked for`() {
        val songs = List(10) { song("Bản $it Remix", "DJ $it") } + radio.take(20)
        fun remixes(anchor: Track) = (1..50).sumOf { seed -> taste(seed = seed).pick(source(songs), emptyList(), 10, anchor).count(Taste::isRemix) }
        assertTrue(remixes(radio[30]) < remixes(song("Bài khác Remix", "DJ Đông")) / 2)
    }

    @Test
    fun `songs in the language asked for come first`() {
        val foreign = List(10) { song("Dibawa $it", "Suara $it") }
        fun foreign(anchor: Track) = (1..50).sumOf { seed -> taste(seed = seed).pick(source(foreign + radio), emptyList(), 10, anchor).count { !Taste.isVietnamese(it) } }
        assertTrue(foreign(song("Diễm Xưa", "Khánh Ly")) < foreign(song("Imagine", "John Lennon")) / 2)
        assertFalse(Taste.isVietnamese(song("Corazón Español", "Mercedes Sosa")))
    }

    @Test
    fun `what a listen says`() {
        assertEquals(1f, Taste.value(230_000, 240_000, finished = true, skipped = false))
        assertEquals(-1f, Taste.value(10_000, 240_000, finished = false, skipped = true))
        assertEquals(0f, Taste.value(10_000, 240_000, finished = false, skipped = false))
        assertEquals(0.5f, Taste.value(220_000, 240_000, finished = false, skipped = true))
        assertNull(Taste.value(1_000, 240_000, finished = false, skipped = true))
    }

    @Test
    fun `names are compared without what differs between versions`() {
        assertEquals(listOf("son tung m tp", "snoop dogg"), song("x", "Sơn Tùng M-TP, Snoop Dogg").artists())
        assertEquals(song("Hãy Trao Cho Anh", "").titleKey(), song("Hãy Trao Cho Anh ft. Snoop Dogg (Official MV)", "").titleKey())
        assertEquals("live", song("Live", "").titleKey())
    }
}
