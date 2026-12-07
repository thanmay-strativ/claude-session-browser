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

    private val usageOutput = """
        You are currently using your subscription to power your Claude Code usage

        Current session: 49% used · resets Dec 7 at 2:10pm (Asia/Dhaka)
        Current week (all models): 51% used · resets Dec 8 at 6pm (Asia/Dhaka)

        What's contributing to your usage?
    """.trimIndent()

    private val fiveHourReset = 1_796_631_000L
    private val sevenDayReset = 1_796_731_200L

    @Test
    fun `the usage report gives both limits with their reset times`() {
        val limits = UsageText.parse(usageOutput, fiveHourReset - 3_000)

        assertEquals(RateLimits(RateWindow(0.49, fiveHourReset), RateWindow(0.51, sevenDayReset)), limits)
    }

    @Test
    fun `a reset time with no date is the next such time`() {
        val text = "Current session: 10% used \u00B7 resets 2:10pm (Asia/Dhaka)"

        assertEquals(fiveHourReset, UsageText.parse(text, fiveHourReset - 3_000)?.fiveHour?.resetsAtSeconds)
        assertEquals(fiveHourReset + 86_400, UsageText.parse(text, fiveHourReset + 60)?.fiveHour?.resetsAtSeconds)
    }

    @Test
    fun `a date in January read in December means next year`() {
        val december = 1_796_631_000L
        val text = "Current week (all models): 80% used \u00B7 resets Jan 3 at 9am (Asia/Dhaka)"

        val reset = UsageText.parse(text, december)?.sevenDay?.resetsAtSeconds

        assertEquals(1_798_945_200L, reset)
    }

    @Test
    fun `a limit whose reset time cannot be read is left out, not guessed`() {
        val text = "Current session: 49% used \u00B7 resets whenever\nCurrent week (all models): 51% used \u00B7 resets Dec 8 at 6pm (Asia/Dhaka)"

        val limits = UsageText.parse(text, fiveHourReset - 3_000)

        assertNull(limits?.fiveHour)
        assertEquals(sevenDayReset, limits?.sevenDay?.resetsAtSeconds)
    }

    @Test
    fun `text that is not a usage report gives nothing`() {
        assertNull(UsageText.parse("You are using API billing, there are no limits.", fiveHourReset))
        assertNull(UsageText.parse("", fiveHourReset))
    }
}
