package com.lexiread.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the linear tag stripper that replaced the quadratic
 * `Regex("<[^>]*>")` / block-removal regexes on the catalogue and PGA HTML paths.
 */
class HtmlStripperTest {

    @Test
    fun `drops tags and script blocks`() {
        val html = "<html><body><p>Hello <b>world</b></p><script>bad()</script></body></html>"

        val text = HtmlStripper.stripTags(html)

        assertTrue(text.contains("Hello"))
        assertTrue(text.contains("world"))
        assertFalse("script content must be dropped", text.contains("bad()"))
        assertFalse(text.contains("<"))
    }

    @Test
    fun `br becomes a newline and a closing p a blank line`() {
        val text = HtmlStripper.stripTags("a<br>b</p>c")

        assertEquals("a\nb\n\nc", text)
    }

    @Test
    fun `tagReplacement keeps words separated`() {
        val text = HtmlStripper.stripTags("<b>foo</b><i>bar</i>", tagReplacement = " ")

        assertEquals("foo bar", text.replace(Regex("\\s+"), " ").trim())
    }

    /**
     * Regression: a run of `<` with no `>` used to make the regex rescan the
     * remainder from every position (Θ(n²)). The scanner must stay linear, so
     * this large adversarial input has to finish well inside the timeout.
     */
    @Test(timeout = 5_000)
    fun `handles an unterminated tag run without quadratic cost`() {
        val html = "<".repeat(400_000) + "tail"

        val text = HtmlStripper.stripTags(html)

        // An unterminated `<` ends the scan: nothing after it is emitted.
        assertEquals("", text)
    }

    @Test
    fun `both scanners require a complete end tag and accept mixed case and whitespace`() {
        val html = "start<script>let x = '</scripture>'; hide()</ScRiPt \t>end"

        assertEquals("startend", HtmlStripper.dropBlocks(html))
        assertEquals("start\nend", HtmlStripper.stripTags(html))
        val truncated = "start<script>keep</script"
        assertEquals(truncated, HtmlStripper.dropBlocks(truncated))
    }

    @Test
    fun `a body string in a script does not end an explicitly closed head`() {
        val body = "<body><p>Text</p></body>"
        val html = "<head><script>let template = '<body>';</script></head>" + body

        assertEquals(body, HtmlStripper.dropBlocks(html))
        assertEquals("Text", HtmlStripper.stripTags(html).trim())
    }

    @Test
    fun `an implicit head end keeps the body and its header in both scanners`() {
        val body = "<body><header>One</header><p>Text</p></body>"
        val html = "<head><title>Book</title>" + body

        assertEquals(body, HtmlStripper.dropBlocks(html))
        assertEquals(HtmlStripper.stripTags(body).trim(), HtmlStripper.stripTags(html).trim())
    }

    @Test
    fun `dropBlocks removes the block and its content but keeps other markup`() {
        val html = "<html><head><title>t</title></head>" +
            "<body><h1>Chapter</h1><p>Text</p><script>bad()</script><style>.a{}</style></body></html>"

        val out = HtmlStripper.dropBlocks(html)

        assertFalse("head block must go", out.contains("<title>"))
        assertFalse("script content must go", out.contains("bad()"))
        assertFalse("style content must go", out.contains(".a{}"))
        assertTrue("headings drive the chapter split, they must survive", out.contains("<h1>Chapter</h1>"))
        assertTrue(out.contains("<body>"))
        assertTrue(out.contains("<p>Text</p>"))
    }

    /**
     * The regex form (`<script[\s\S]*?</script>`) rescanned to EOF from every
     * opener when no closer existed, so this input was Θ(n²) — minutes of
     * blocked CPU on a 20 MB HTML book. `HtmlParser.extractBody` is fed exactly
     * this kind of catalogue-controlled input, so the scanner has to stay linear.
     */
    @Test
    fun `dropBlocks stays linear on many unterminated block openers`() {
        val html = "<script>".repeat(200_000)
        // Untimed warm-up: the first call pays class init and the JIT.
        HtmlStripper.dropBlocks("<script>x</script>")

        val started = System.nanoTime()
        val out = HtmlStripper.dropBlocks(html)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        // An unterminated block is kept verbatim, matching the regexes.
        assertEquals(html.length, out.length)
        assertTrue(
            "dropBlocks must not be quadratic, took ${elapsedMs}ms for ${html.length} chars",
            elapsedMs < 10_000
        )
    }

    @Test
    fun `dropBlocks keeps an unterminated block instead of eating the document`() {
        val html = "<body><p>before</p><script>no closer<p>after</p></body>"

        val out = HtmlStripper.dropBlocks(html)

        // No `</script>`: the regexes did not match either, so nothing is removed.
        assertEquals(html, out)
    }
}
