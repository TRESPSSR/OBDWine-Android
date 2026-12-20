package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.x11.X11StackEntry
import io.github.trespssr.vagwine.x11.X11TransientStacking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class X11WindowGuardTest {
    @Test
    fun `raises modal popup currently buried behind its owner`() {
        // Bottom-to-top: modal (0x200) sits below main window (0x100)
        val (finalOrder, raises) = X11TransientStacking.computeRaises(
            listOf(
                X11StackEntry(win = 0x200L, transientFor = 0x100L),
                X11StackEntry(win = 0x100L, transientFor = 0L),
            ),
        )
        assertEquals(listOf(0x100L, 0x200L), finalOrder)
        assertEquals(listOf(0x200L to 0x100L), raises)
    }

    @Test
    fun `preserves nested dialog chain Main below Options below TestResult`() {
        val (finalOrder, _) = X11TransientStacking.computeRaises(
            listOf(
                X11StackEntry(win = 0x300L, transientFor = 0x200L),
                X11StackEntry(win = 0x200L, transientFor = 0x100L),
                X11StackEntry(win = 0x100L, transientFor = 0L),
            ),
        )
        assertEquals(listOf(0x100L, 0x200L, 0x300L), finalOrder)
    }

    @Test
    fun `no-ops when transient dialog is already above its owner`() {
        val (finalOrder, raises) = X11TransientStacking.computeRaises(
            listOf(
                X11StackEntry(win = 0x100L, transientFor = 0L),
                X11StackEntry(win = 0x200L, transientFor = 0x100L),
            ),
        )
        assertEquals(listOf(0x100L, 0x200L), finalOrder)
        assertTrue(raises.isEmpty())
    }

    @Test
    fun `handles transient cycles safely without infinite loop`() {
        val (finalOrder, raises) = X11TransientStacking.computeRaises(
            listOf(
                X11StackEntry(win = 0x100L, transientFor = 0x200L),
                X11StackEntry(win = 0x200L, transientFor = 0x100L),
            ),
        )
        assertEquals(2, finalOrder.size)
        assertTrue(finalOrder.containsAll(listOf(0x100L, 0x200L)))
        assertTrue(raises.isEmpty())
    }

    @Test
    fun `raises unowned newly mapped popup above existing controller window`() {
        // Unowned popup (0x300, transientFor=0) mapped below Open Controller (0x200)
        val (finalOrder, raises) = X11TransientStacking.computeRaises(
            initialBottomToTop = listOf(
                X11StackEntry(win = 0x300L, transientFor = 0L),
                X11StackEntry(win = 0x100L, transientFor = 0L),
                X11StackEntry(win = 0x200L, transientFor = 0x100L),
            ),
            newlyMappedWin = 0x300L,
        )
        assertEquals(listOf(0x100L, 0x200L, 0x300L), finalOrder)
        assertEquals(listOf(0x300L to 0L), raises)
    }

    @Test
    fun `raises newly mapped dialog whose owner is hidden`() {
        // Owner 0x999 is unmapped/hidden, so transient stacking alone would not raise 0x300
        val (finalOrder, raises) = X11TransientStacking.computeRaises(
            initialBottomToTop = listOf(
                X11StackEntry(win = 0x300L, transientFor = 0x999L),
                X11StackEntry(win = 0x200L, transientFor = 0L),
            ),
            newlyMappedWin = 0x300L,
        )
        assertEquals(listOf(0x200L, 0x300L), finalOrder)
        assertEquals(listOf(0x300L to 0L), raises)
    }

    @Test
    fun `raises newly mapped owner while keeping its viewable transient dialog above it`() {
        val (finalOrder, _) = X11TransientStacking.computeRaises(
            initialBottomToTop = listOf(
                X11StackEntry(win = 0x200L, transientFor = 0x100L),
                X11StackEntry(win = 0x100L, transientFor = 0L),
                X11StackEntry(win = 0x150L, transientFor = 0L),
            ),
            newlyMappedWin = 0x100L,
        )
        assertEquals(listOf(0x150L, 0x100L, 0x200L), finalOrder)
    }

    @Test
    fun `preserves stacking order for multiple sibling transients of same owner`() {
        // Bottom-to-top: [A=0x201, B=0x202, C=0x203] are all owned by main window 0x100 which sits on top.
        val (finalOrder, raises) = X11TransientStacking.computeRaises(
            listOf(
                X11StackEntry(win = 0x201L, transientFor = 0x100L),
                X11StackEntry(win = 0x202L, transientFor = 0x100L),
                X11StackEntry(win = 0x203L, transientFor = 0x100L),
                X11StackEntry(win = 0x100L, transientFor = 0L),
            ),
        )
        assertEquals(listOf(0x100L, 0x201L, 0x202L, 0x203L), finalOrder)
        assertEquals(listOf(0x201L to 0x100L, 0x202L to 0x201L, 0x203L to 0x202L), raises)
    }
}
