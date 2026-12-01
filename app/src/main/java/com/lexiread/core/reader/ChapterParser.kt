package com.lexiread.core.reader

import android.text.Html
import com.lexiread.core.util.HtmlStripper
import com.lexiread.domain.model.BookChapter

object ChapterParser {

    fun cleanHtmlText(htmlContent: String): String {
        if (htmlContent.isBlank()) return ""
        val spanned = try {
            Html.fromHtml(htmlContent, Html.FROM_HTML_MODE_LEGACY)
        } catch (e: Exception) {
            null
        }
        val text = spanned?.toString() ?: stripTags(htmlContent)
        return cleanParagraphs(text)
    }

    /**
     * Fallback for when [android.text.Html.fromHtml] throws.
     *
     * Tag removal goes through [HtmlStripper] so the pass is linear. The regexes
     * this used to run (`<style[\s\S]*?</style>`, `<script[\s\S]*?</script>`,
     * `<[^>]*>`) each rescanned to EOF from every opener on malformed input, and
     * the input here is up to 15 MB of a chapter out of an untrusted archive —
     * a document of nothing but `<script` with no closer blocked the thread for
     * minutes instead of failing.
     */
    private fun stripTags(raw: String): String {
        return HtmlStripper.stripTags(raw, tagReplacement = " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            // Numeric entities survive verbatim otherwise, so the fallback path
            // renders "&#8217;" in the middle of a page.
            .let(::decodeNumericEntities)
    }

    private fun decodeNumericEntities(text: String): String =
        text.replace(Regex("&#(\\d+);")) { match ->
            match.groupValues[1].toIntOrNull()
                ?.takeIf { it in 0..0x10FFFF }
                ?.let { String(intArrayOf(it), 0, 1) }
                ?: match.value
        }

    fun cleanParagraphs(rawText: String): String {
        val lines = rawText.split("\n")
            .map { it.trim() }
        
        val result = StringBuilder()
        var currentParagraph = StringBuilder()

        for (line in lines) {
            if (line.isEmpty()) {
                if (currentParagraph.isNotEmpty()) {
                    result.append(currentParagraph.toString().trim()).append("\n\n")
                    currentParagraph = StringBuilder()
                }
            } else {
                if (currentParagraph.isNotEmpty()) {
                    currentParagraph.append(" ")
                }
                currentParagraph.append(line)
            }
        }
        if (currentParagraph.isNotEmpty()) {
            result.append(currentParagraph.toString().trim())
        }

        return result.toString().trim()
    }

    fun splitIntoChapters(rawText: String): List<BookChapter> {
        val cleaned = cleanParagraphs(rawText.removePrefix("\uFEFF"))
        if (cleaned.isBlank()) return listOf(BookChapter("Chapter 1", "No content available.", 0))

        // Detect chapter markers like "Chapter 1", "CHAPTER I", "Глава 1", "BOOK 1",
        // "Part 2", "Prologue", "Epilogue" and their Russian equivalents.
        // Uses strictly anchored, non-backtracking line-based regex
        val chapterRegex = Regex(
            pattern = "(?im)^[ \\t]*(?:(?:chapter|глава|book|part|часть|книга)[ \\t]+([0-9]{1,4}|[ivxlcdm]{1,10})|(?:prologue|epilogue|preface|предисловие|пролог|эпилог))[.: \\t]*([^\\n\\r]{0,80})$",
            options = setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)
        )
        val matches = chapterRegex.findAll(cleaned).toList()

        if (matches.isNotEmpty()) {
            val chapters = mutableListOf<BookChapter>()
            for (i in matches.indices) {
                val match = matches[i]
                val title = match.value.trim().take(80)
                // Front matter before the first marker belongs to the first chapter
                val start = if (i == 0) 0 else match.range.last + 1
                val end = if (i < matches.size - 1) matches[i + 1].range.first else cleaned.length
                val content = if (start < end && start < cleaned.length) {
                    cleaned.substring(start.coerceAtMost(cleaned.length), end.coerceAtMost(cleaned.length)).trim()
                } else ""

                if (content.isNotBlank()) {
                    chapters.add(BookChapter(title = title, content = content, index = chapters.size))
                }
            }
            if (chapters.isNotEmpty()) return chapters
        }

        // Fallback: chunk by 15,000 characters (~3,000 words per chapter) on paragraph boundaries
        val paragraphs = cleaned.split("\n\n").filter { it.isNotBlank() }
        val chapters = mutableListOf<BookChapter>()
        var currentChapterText = StringBuilder()
        var chapterIndex = 0

        for (p in paragraphs) {
            if (currentChapterText.length + p.length > 15000 && currentChapterText.isNotEmpty()) {
                chapters.add(
                    BookChapter(
                        title = "Chapter ${chapterIndex + 1}",
                        content = currentChapterText.toString().trim(),
                        index = chapterIndex
                    )
                )
                chapterIndex++
                currentChapterText = StringBuilder()
            }
            if (currentChapterText.isNotEmpty()) {
                currentChapterText.append("\n\n")
            }
            currentChapterText.append(p)
        }

        if (currentChapterText.isNotEmpty()) {
            chapters.add(
                BookChapter(
                    title = "Chapter ${chapterIndex + 1}",
                    content = currentChapterText.toString().trim(),
                    index = chapterIndex
                )
            )
        }

        return if (chapters.isEmpty()) {
            listOf(BookChapter("Chapter 1", cleaned, 0))
        } else {
            chapters
        }
    }
}
