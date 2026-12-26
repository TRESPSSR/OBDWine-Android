package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.x11.DirectTouchDoubleTapSnapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectTouchDoubleTapSnapperTest {
    @Test
    fun `snaps second tap within timeout and jitter box`() {
        val snapper = DirectTouchDoubleTapSnapper()
        val first = snapper.commitTap(120f, 240f, 1000L)
        assertFalse(first.snapped)
        assertEquals(120f, first.fbX, 0f)
        assertEquals(240f, first.fbY, 0f)

        val second = snapper.commitTap(136f, 230f, 1480L)
        assertTrue(second.snapped)
        assertEquals(120f, second.fbX, 0f)
        assertEquals(240f, second.fbY, 0f)
    }

    @Test
    fun `does not snap tap on adjacent listbox row`() {
        val snapper = DirectTouchDoubleTapSnapper()
        snapper.commitTap(120f, 240f, 1000L)

        val nextRow = snapper.commitTap(120f, 255f, 1200L)
        assertFalse(nextRow.snapped)
        assertEquals(120f, nextRow.fbX, 0f)
        assertEquals(255f, nextRow.fbY, 0f)
    }

    @Test
    fun `does not snap horizontally distant tap`() {
        val snapper = DirectTouchDoubleTapSnapper()
        snapper.commitTap(120f, 240f, 1000L)

        val farX = snapper.commitTap(140f, 240f, 1200L)
        assertFalse(farX.snapped)
        assertEquals(140f, farX.fbX, 0f)
        assertEquals(240f, farX.fbY, 0f)
    }

    @Test
    fun `does not snap after timeout expires`() {
        val snapper = DirectTouchDoubleTapSnapper()
        snapper.commitTap(120f, 240f, 1000L)

        val late = snapper.commitTap(122f, 241f, 1481L)
        assertFalse(late.snapped)
        assertEquals(122f, late.fbX, 0f)
        assertEquals(241f, late.fbY, 0f)
    }

    @Test
    fun `triple tap resets anchor after snapped double tap`() {
        val snapper = DirectTouchDoubleTapSnapper()
        snapper.commitTap(100f, 200f, 1000L)
        val second = snapper.commitTap(105f, 203f, 1200L)
        assertTrue(second.snapped)

        val third = snapper.commitTap(106f, 204f, 1350L)
        assertFalse(third.snapped)
        assertEquals(106f, third.fbX, 0f)
        assertEquals(204f, third.fbY, 0f)
    }

    @Test
    fun `previewHover does not consume pending tap state before commitTap`() {
        val snapper = DirectTouchDoubleTapSnapper()
        snapper.commitTap(100f, 200f, 1000L)

        val hover = snapper.previewHover(108f, 206f, 1180L)
        assertTrue(hover.snapped)
        assertEquals(100f, hover.fbX, 0f)
        assertEquals(200f, hover.fbY, 0f)

        val commit = snapper.commitTap(109f, 207f, 1210L)
        assertTrue(commit.snapped)
        assertEquals(100f, commit.fbX, 0f)
        assertEquals(200f, commit.fbY, 0f)
    }

    @Test
    fun `reset clears pending anchor`() {
        val snapper = DirectTouchDoubleTapSnapper()
        snapper.commitTap(100f, 200f, 1000L)
        snapper.reset()

        val afterReset = snapper.commitTap(101f, 201f, 1100L)
        assertFalse(afterReset.snapped)
        assertEquals(101f, afterReset.fbX, 0f)
        assertEquals(201f, afterReset.fbY, 0f)
    }
}
