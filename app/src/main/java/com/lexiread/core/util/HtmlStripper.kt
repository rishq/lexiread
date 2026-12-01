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
                val close = indexOfIgnoreCase(html, "</$name", j + 1)
                if (close < 0) {
                    // No closing tag: drop the rest of the document.
                    i = length
                    break
                }
                var k = close + 1
                while (k < length && html[k] != '>') k++
                i = if (k < length) k + 1 else length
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
     * A block whose closer never appears is left in place, which is what the
     * regexes did (no match means no removal) — dropping the tail instead would
     * turn a merely malformed document into an unreadable one.
     */
    fun dropBlocks(html: String, blocks: Set<String> = DROP_BLOCKS): String {
        val length = html.length
        val out = StringBuilder(length)
        // Block names already proven to have no closer anywhere ahead. Without
        // this, every `<script>` opener in a document that never closes one
        // would rescan the whole tail — the exact quadratic the regexes had.
        val noCloser = mutableSetOf<String>()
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
            if (!raw.startsWith("/") && name in blocks && name !in noCloser) {
                val close = indexOfIgnoreCase(html, "</$name", j + 1)
                if (close < 0) {
                    // Unterminated: keep the block, resume after its opener.
                    noCloser.add(name)
                    i = j + 1
                    continue
                }
                out.append(html, copied, i)
                var k = close + 1
                while (k < length && html[k] != '>') k++
                i = if (k < length) k + 1 else length
                copied = i
                continue
            }

            i = j + 1
        }
        out.append(html, copied, length)
        return out.toString()
    }

    private fun indexOfIgnoreCase(haystack: String, needle: String, from: Int): Int {
        val limit = haystack.length - needle.length
        var i = from
        while (i <= limit) {
            if (haystack.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) return i
            i++
        }
        return -1
    }
}
