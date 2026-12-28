/*
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.music.vivi.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BotCheckTest {
    private fun isBotCheck(message: String) =
        YTPlayerUtils.isBotCheck(RuntimeException("outer", IllegalStateException(message)))

    @Test
    fun `bot check is recognised in the content language`() {
        assertTrue(isBotCheck("VISIONOS: LOGIN_REQUIRED (Sign in to confirm you’re not a bot)"))
        assertTrue(isBotCheck("VISIONOS: UNPLAYABLE (Đăng nhập để xác nhận bạn không phải là robot)"))
        assertTrue(isBotCheck("VISIONOS: LOGIN_REQUIRED (请登录，以确认您不是机器人)"))
    }

    @Test
    fun `a song that is really refused is not a bot check`() {
        assertFalse(isBotCheck("VISIONOS: UNPLAYABLE (This video is not available)"))
        assertFalse(isBotCheck("VISIONOS: LOGIN_REQUIRED (Sign in to confirm your age)"))
        assertFalse(isBotCheck("no playable stream: direct URL is truncated"))
    }
}
