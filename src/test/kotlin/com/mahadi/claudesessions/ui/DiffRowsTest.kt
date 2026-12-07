package com.mahadi.claudesessions.ui

import com.mahadi.claudesessions.FileEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffRowsTest {

    private fun linesOf(rows: List<DiffRow>, kind: DiffKind): List<String> = rows.filter { it.kind == kind }.map { it.text }

    @Test
    fun `a one line change inside a block shows that line and a little context, not the whole block`() {
        val before = (1..20).joinToString("\n") { "line $it" }
        val after = before.replace("line 10", "line ten")

        val rows = diffRows(FileEdit("/work/Retry.kt", before, after))

        assertEquals(listOf("line 10"), linesOf(rows, DiffKind.REMOVED))
        assertEquals(listOf("line ten"), linesOf(rows, DiffKind.ADDED))
        assertEquals(listOf("line 8", "line 9", "line 11", "line 12"), linesOf(rows, DiffKind.CONTEXT))
    }

    @Test
    fun `a new file is all additions`() {
        val rows = diffRows(FileEdit("/work/New.kt", "", "first\nsecond"))

        assertEquals(listOf("first", "second"), linesOf(rows, DiffKind.ADDED))
        assertTrue(linesOf(rows, DiffKind.REMOVED).isEmpty())
    }

    @Test
    fun `an edit that changes nothing shows no additions or removals`() {
        val rows = diffRows(FileEdit("/work/Same.kt", "same\ntext", "same\ntext"))

        assertTrue(linesOf(rows, DiffKind.ADDED).isEmpty())
        assertTrue(linesOf(rows, DiffKind.REMOVED).isEmpty())
    }

    @Test
    fun `a very long addition is cut and says how much is hidden`() {
        val added = (1..200).joinToString("\n") { "row $it" }

        val rows = diffRows(FileEdit("/work/Big.kt", "", added))

        assertEquals(60, linesOf(rows, DiffKind.ADDED).size)
        assertEquals(listOf("… 140 more lines"), linesOf(rows, DiffKind.GAP))
    }
}
