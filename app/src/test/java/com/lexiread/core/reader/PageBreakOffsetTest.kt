package com.lexiread.core.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class PageBreakOffsetTest {
    @Test
    fun matchesPreviousBreaksForEveryRange() {
        val text = "a b\ncd efgh\n ijklmnop"
        for (start in text.indices) {
            for (end in start..text.length) {
                val last = maxOf(text.lastIndexOf(' ', end), text.lastIndexOf('\n', end))
                val expected = if (end < text.length && last > start + (end - start) / 2) {
                    last + 1
                } else end
                assertEquals(expected, pageBreakOffset(text, start, end))
            }
        }
    }

    @Test
    fun longUnbrokenTextOnlyScansSecondHalfOfPage() {
        val text = object : CharSequence by "x".repeat(100_000) {
            var reads = 0
            override fun get(index: Int): Char {
                reads++
                return 'x'
            }
        }
        assertEquals(99_000, pageBreakOffset(text, 98_000, 99_000))
        assertEquals(500, text.reads)
    }
}
