package com.mahadi.claudesessions

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The event shapes below were captured from a real `claude -p --output-format stream-json` run. */
class ChatEventParsingTest {

    private fun json(text: String) = JsonParser.parseString(text).asJsonObject

    @Test
    fun `both usage windows are read from a rate limit event`() {
        val info = json(
            """{"status":"allowed","resetsAt":1796631000,"rateLimitType":"five_hour","unifiedWindows":{
                "five_hour":{"utilization":0.32,"resetsAt":1796631000,"status":"allowed"},
                "seven_day":{"utilization":0.48,"resetsAt":1796731200,"status":"allowed"}}}""",
        )
        assertEquals(RateLimits(RateWindow(0.32, 1_796_631_000), RateWindow(0.48, 1_796_731_200)), rateLimitsFrom(info))
    }

    @Test
    fun `an event with only one window leaves the other unknown`() {
        val info = json("""{"unifiedWindows":{"five_hour":{"utilization":0.1,"resetsAt":1796631000}}}""")
        assertEquals(RateLimits(RateWindow(0.1, 1_796_631_000), null), rateLimitsFrom(info))
    }

    @Test
    fun `an event with no windows gives nothing rather than a blank report`() {
        assertNull(rateLimitsFrom(json("""{"status":"allowed"}""")))
        assertNull(rateLimitsFrom(json("""{"unifiedWindows":{}}""")))
    }

    @Test
    fun `a window missing its reset time is ignored`() {
        assertNull(rateLimitsFrom(json("""{"unifiedWindows":{"five_hour":{"utilization":0.5}}}""")))
    }

    @Test
    fun `the context window of each model is read from a result`() {
        val result = json(
            """{"type":"result","modelUsage":{
                "claude-haiku-5-5":{"inputTokens":2,"contextWindow":1000000,"maxOutputTokens":128000},
                "claude-sonnet-5-5":{"contextWindow":200000}}}""",
        )
        assertEquals(mapOf("claude-haiku-5-5" to 1_000_000L, "claude-sonnet-5-5" to 200_000L), contextWindowsFrom(result))
    }

    @Test
    fun `a result without usage has no context windows`() {
        assertEquals(emptyMap<String, Long>(), contextWindowsFrom(json("""{"type":"result"}""")))
        assertEquals(emptyMap<String, Long>(), contextWindowsFrom(json("""{"modelUsage":{"m":{"costUSD":1}}}""")))
    }
}
