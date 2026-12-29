package com.x7.music

import com.x7.music.data.Catalog
import com.x7.music.data.Song
import com.x7.music.data.sized
import com.x7.music.yt.StreamResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    private fun song(title: String, artist: String) = Song(title, title, artist, null)

    @Test
    fun `the song asked for goes before another first result`() {
        val songs = listOf(song("Medley: Người Đánh Cắp Tim Em", "Cwhite"), song("Bắc Kim Thang", "Bé Ánh Kim"))
        assertEquals("Bắc Kim Thang", Catalog.bestMatch("bắc kim thang", songs)?.title)
        assertEquals("Bắc Kim Thang", Catalog.bestMatch("bac kim thang bé ánh kim", songs)?.title)
        assertEquals("Medley: Người Đánh Cắp Tim Em", Catalog.bestMatch("nothing like it", songs)?.title)
    }

    @Test
    fun `the title asked for goes before a title that only has the same words`() {
        val day = song("Một Ngày Của Chú Vịt Con", "Bảo Linh")
        val remix = song("Một Con Vịt (Remix)", "DJ")
        val duck = song("Một Con Vịt", "Xuân Mai")
        assertEquals(duck, Catalog.bestMatch("một con vịt", listOf(day, remix, duck)))
        assertEquals(remix, Catalog.bestMatch("một con vịt", listOf(day, remix)))
        assertEquals(duck, Catalog.bestMatch("một con vịt xuân mai", listOf(day, remix, duck)))
        assertEquals(day, Catalog.bestMatch("con vịt một ngày", listOf(remix, day)))
    }

    @Test
    fun `covers are asked for in the size shown`() {
        assertEquals("https://lh3.googleusercontent.com/abc=w64-h64-l90-rj", "https://lh3.googleusercontent.com/abc=w544-h544-l90-rj".sized(64))
        assertEquals("https://i.ytimg.com/vi/x/hq.jpg?a=1", "https://i.ytimg.com/vi/x/hq.jpg?a=1".sized(64))
    }

    @Test
    fun `a bot check is recognised in the content language, a refused song is not one`() {
        assertTrue(StreamResolver.isBotCheck(IllegalStateException("LOGIN_REQUIRED (Đăng nhập để xác nhận bạn không phải là robot)")))
        assertTrue(StreamResolver.isBotCheck(RuntimeException(IllegalStateException("Sign in to confirm you’re not a bot"))))
        assertFalse(StreamResolver.isBotCheck(IllegalStateException("UNPLAYABLE (Hiện không có video này)")))
        assertTrue(StreamResolver.isRefusedSong(IllegalStateException("VISIONOS: UNPLAYABLE (Hiện không có video này)")))
    }
}
