package com.mahadi.claudesessions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatStatusTest {

    @Test
    fun `a span under a day is hours and minutes, from a day on days and hours`() {
        assertEquals("00h 53m", ChatStatus.span(53 * 60L))
        assertEquals("01h 22m", ChatStatus.span(82 * 60L))
        assertEquals("1d 04h", ChatStatus.span(28 * 3600L))
        assertEquals("1d 01h", ChatStatus.span(90_000L))
    }

    @Test
    fun `a span that has already passed reads as zero`() {
        assertEquals("00h 00m", ChatStatus.span(0))
        assertEquals("00h 00m", ChatStatus.span(-5))
    }

    @Test
    fun `context shows used over window in thousands, or just used when the window is unknown`() {
        assertEquals("353k/1000k", ChatStatus.context(353_000, 1_000_000))
        assertEquals("353k", ChatStatus.context(353_400, null))
        assertEquals("200k/200k", ChatStatus.context(199_800, 200_000))
    }

    @Test
    fun `the home folder is written as a tilde`() {
        assertEquals("~/Documents/claude-session-browser", ChatStatus.shortPath("/Users/me/Documents/claude-session-browser", "/Users/me"))
        assertEquals("~", ChatStatus.shortPath("/Users/me", "/Users/me"))
    }

    @Test
    fun `a folder that only starts like the home folder is not shortened`() {
        assertEquals("/Users/mexyz/work", ChatStatus.shortPath("/Users/mexyz/work", "/Users/me"))
    }

    @Test
    fun `a long path keeps its last two folders`() {
        assertEquals("…/payments/payments-api-service", ChatStatus.shortPath("/Users/me/Documents/clients/acme/payments/payments-api-service", "/Users/me"))
    }

    @Test
    fun `a percentage rounds to a whole number`() {
        assertEquals(32, ChatStatus.percent(0.32))
        assertEquals(29, ChatStatus.percent(0.29))
    }

    @Test
    fun `rate limits survive being saved and read back`() {
        val limits = RateLimits(RateWindow(0.32, 1_796_631_000), RateWindow(0.48, 1_796_731_200))
        assertEquals(limits, RateLimits.decode(limits.encode()))
    }

    @Test
    fun `a window that was never reported stays empty when saved and read back`() {
        val limits = RateLimits(RateWindow(0.32, 1_796_631_000), null)
        assertEquals(limits, RateLimits.decode(limits.encode()))
    }

    @Test
    fun `unreadable saved limits are ignored`() {
        assertNull(RateLimits.decode("garbage"))
        assertNull(RateLimits.decode(null))
    }

    @Test
    fun `a newer report replaces only the windows it carries`() {
        val old = RateLimits(RateWindow(0.2, 100), RateWindow(0.4, 200))
        val merged = old.mergedWith(RateLimits(RateWindow(0.5, 300), null))
        assertEquals(RateLimits(RateWindow(0.5, 300), RateWindow(0.4, 200)), merged)
    }
}
