package com.mahadi.claudesessions.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {

    private fun html(text: String): String = (Markdown.parse(text).single() as MarkdownBlock.Prose).html

    private fun anchor(address: String) = "<a href=\"$address\">$address</a>"

    @Test
    fun `a bare web address becomes a link without the punctuation that ends the sentence`() {
        val address = "https://claude.ai/artifact/YZD5u6BdTZ61c2CDeyA5GJ"

        val result = html("The artifact is republished: $address (version 1796804016-dce0).")

        assertTrue(result, result.contains(anchor(address) + " (version"))
        assertTrue(html("See $address.").contains(anchor(address) + "."))
        assertTrue(html("Open ($address)").contains("(" + anchor(address) + ")"))
    }

    @Test
    fun `underscores and asterisks inside an address stay part of it`() {
        val address = "https://example.com/a_b_c/*star*/end"

        assertTrue(html("Go to $address now").contains(anchor(address)))
    }

    @Test
    fun `an address that is already a link target or in code is left as it was`() {
        val linked = html("[the page](https://example.com/page)")
        assertEquals(1, Regex("<a ").findAll(linked).count())
        assertTrue(linked, linked.contains("<a href=\"https://example.com/page\">the page</a>"))

        val code = html("Run `curl https://example.com/x` first")
        assertTrue(code, code.contains("<code>curl https://example.com/x</code>"))
        assertFalse(code, code.contains("<a "))
    }

    @Test
    fun `a query string and angle brackets around an address are handled`() {
        assertTrue(html("Search https://example.com/?a=1&b=2 here").contains(anchor("https://example.com/?a=1&amp;b=2")))
        assertTrue(html("Link: <https://example.com/x>").contains("&lt;" + anchor("https://example.com/x") + "&gt;"))
    }

    @Test
    fun `bold around an address still bolds it`() {
        val result = html("**https://example.com/x**")

        assertTrue(result, result.contains("<b>" + anchor("https://example.com/x") + "</b>"))
    }
}
