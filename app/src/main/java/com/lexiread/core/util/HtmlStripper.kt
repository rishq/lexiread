package com.lexiread.core.util

/**
 * Linear HTML tag stripper for untrusted markup.
 *
 * The regexes this replaces (`<[^>]*>` and
 * `<(script|style|head)[^>]*>.*?</\1>`) backtrack: on input such as a run of
 * `<` with no `>`, each start position rescans the whole remainder, so the cost
 * is quadratic in the input length. The callers feed up to tens of megabytes of
 * attacker-controlled text (scraped catalogue pages, Google Books/Gutendex
 * descriptions), which turns a hostile body into seconds of blocked CPU.
 *
 * This scanner walks the string once. Every character is examined a constant
 * number of times, so the cost is O(n) regardless of how the markup is shaped.
 *
 * Behaviour:
 * - `<script>`, `<style>` and `<head>` blocks (with their content) are dropped.
 * - `<br>` emits a newline; `</p>` emits a blank line, so callers that keep
 *   line breaks still see paragraph structure.
 * - every other tag is replaced by [tagReplacement].
 * - an unterminated `<` ends the scan (the tail is treated as markup).
 */
object HtmlStripper {

    private val DROP_BLOCKS = setOf("script", "style", "head")

    fun stripTags(html: String, tagReplacement: String = ""): String {
        val length = html.length
        val out = StringBuilder(length)
        val blocks = BlockScanner(html)
        var i = 0
        while (i < length) {
            val c = html[i]
            if (c != '<') {
                out.append(c)
                i++
                continue
            }

            // Locate the end of this tag. `i` jumps past it afterwards, so this
            // inner scan never revisits characters.
            var j = i + 1
            while (j < length && html[j] != '>') j++
            if (j >= length) break

            val raw = html.substring(i + 1, j)
            val closing = raw.startsWith("/")
            val name = tagName(raw)

            if (!closing && name in DROP_BLOCKS) {
                val end = blocks.endOf(name, j + 1)
                if (end < 0) break
                i = end
                out.append('\n')
                continue
            }

            when {
                name == "br" -> out.append('\n')
                closing && name == "p" -> out.append("\n\n")
                else -> if (tagReplacement.isNotEmpty()) out.append(tagReplacement)
            }
            i = j + 1
        }
        return out.toString()
    }

    /** Extracts the lowercased element name from a tag body (no `<`/`>`). */
    private fun tagName(raw: String): String {
        var start = 0
        while (start < raw.length && raw[start] == '/') start++
        var end = start
        while (end < raw.length && !raw[end].isWhitespace() && raw[end] != '/') end++
        return raw.substring(start, end).lowercase()
    }

    /**
     * Removes `script`/`style`/`head` blocks *with their content*, leaving every
     * other tag intact.
     *
     * [stripTags] cannot be used for this: callers such as
     * `HtmlParser.extractBody` have to keep `<h1>`/`<p>`/`<body>` so the chapter
     * splitter that runs next still sees the structure.
     *
     * The regex this replaces — `<script[\s\S]*?</script>` and two siblings —
     * rescanned to the end of the document from **every** opener when the closer
     * was absent, so a document that is nothing but `<script` with no
     * `</script>` cost O(n²). These callers read up to 20 MB of a file the
     * catalogue controls, which turns that into minutes of blocked CPU. This
     * walks the string once.
     *
     * A body opener implicitly closes the head. Otherwise an unterminated
     * block stays in place so a malformed document retains its readable text.
     */
    fun dropBlocks(html: String): String {
        val length = html.length
        val out = StringBuilder(length)
        val blocks = BlockScanner(html)
        var copied = 0
        var i = 0
        while (i < length) {
            if (html[i] != '<') {
                i++
                continue
            }

            var j = i + 1
            while (j < length && html[j] != '>') j++
            if (j >= length) break

            val raw = html.substring(i + 1, j)
            val name = tagName(raw)
            if (!raw.startsWith("/") && name in DROP_BLOCKS) {
                val end = blocks.endOf(name, j + 1)
                if (end < 0) {
                    // Unterminated: keep the block, resume after its opener.
                    i = j + 1
                    continue
                }
                out.append(html, copied, i)
                i = end
                copied = i
                continue
            }

            i = j + 1
        }
        out.append(html, copied, length)
        return out.toString()
    }

    private class BlockScanner(private val html: String) {
        // Each missing closer can cause at most one scan to the end of the document.
        private val noCloser = mutableSetOf<String>()

        /** Exclusive end of the block, or -1 if it is unterminated. */
        fun endOf(name: String, from: Int): Int {
            if (name in noCloser) return -1
            val closing = "</$name"
            var bodyStart = -1
            var i = html.indexOf('<', from)
            while (i >= 0) {
                if (html.regionMatches(i, closing, 0, closing.length, ignoreCase = true)) {
                    // Require the entire name so </header> cannot close <head>.
                    var end = i + closing.length
                    while (end < html.length && html[end].isWhitespace()) end++
                    if (html.getOrNull(end) == '>') return end + 1
                } else if (name == "head" && bodyStart < 0 &&
                    html.regionMatches(i, "<body", 0, 5, ignoreCase = true)
                ) {
                    // Prefer an explicit </head> over a literal "<body>" in a script.
                    val boundary = html.getOrNull(i + 5)
                    if (boundary == '>' || boundary?.isWhitespace() == true) bodyStart = i
                }
                i = html.indexOf('<', i + 1)
            }
            noCloser.add(name)
            return bodyStart
        }
    }
}
