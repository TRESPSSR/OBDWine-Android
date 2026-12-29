package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.x11.SurfaceSlotTracker
import io.github.trespssr.vagwine.x11.SurfaceSlotTracker.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LorieSurfaceBridgeTest {
    @Test
    fun `first attach proceeds and identical duplicate call is skipped`() {
        val tracker = SurfaceSlotTracker()
        val cmd = Any()
        val surface = Any()

        val first = tracker.evaluate(cmd, surface, 32, 32)
        assertEquals(Action.ATTACH, first.action)
        tracker.markAttached(cmd, surface, 32, 32)

        val duplicate = tracker.evaluate(cmd, surface, 32, 32)
        assertEquals(Action.SKIP, duplicate.action)
    }

    @Test
    fun `cursor resize attaches again and subsequent duplicate is skipped`() {
        val tracker = SurfaceSlotTracker()
        val cmd = Any()
        val cursorSurface = Any()

        assertEquals(Action.ATTACH, tracker.evaluate(cmd, cursorSurface, 32, 32).action)
        tracker.markAttached(cmd, cursorSurface, 32, 32)

        // Simulates LorieView.placeCursor() resizing cursorView from 32x32 to 64x64.
        assertEquals(Action.ATTACH, tracker.evaluate(cmd, cursorSurface, 64, 64).action)
        tracker.markAttached(cmd, cursorSurface, 64, 64)

        assertEquals(Action.SKIP, tracker.evaluate(cmd, cursorSurface, 64, 64).action)
    }

    @Test
    fun `detach notifies once with previous cmd token and resets state`() {
        val tracker = SurfaceSlotTracker()
        val cmd = Any()
        val surface = Any()

        assertEquals(Action.ATTACH, tracker.evaluate(cmd, surface, 1024, 768).action)
        tracker.markAttached(cmd, surface, 1024, 768)

        val firstDetach = tracker.evaluate(null, null, 0, 0)
        assertEquals(Action.DETACH, firstDetach.action)
        assertSame(cmd, firstDetach.detachCmdToken)

        val secondDetach = tracker.evaluate(cmd, null, 0, 0)
        assertEquals(Action.SKIP, secondDetach.action)
    }

    @Test
    fun `same SurfaceView mSurface reference reattaches cleanly after detach`() {
        val tracker = SurfaceSlotTracker()
        val cmd = Any()
        val reusedSurface = Any()

        assertEquals(Action.ATTACH, tracker.evaluate(cmd, reusedSurface, 64, 64).action)
        tracker.markAttached(cmd, reusedSurface, 64, 64)

        assertEquals(Action.DETACH, tracker.evaluate(cmd, null, 0, 0).action)

        // Simulates onResume()/surfaceChanged() after background/resume with the same SurfaceView instance.
        assertEquals(Action.ATTACH, tracker.evaluate(cmd, reusedSurface, 64, 64).action)
    }

    @Test
    fun `new CmdEntryPoint token triggers reattach for existing valid surface`() {
        val tracker = SurfaceSlotTracker()
        val cmd1 = Any()
        val cmd2 = Any()
        val surface = Any()

        assertEquals(Action.ATTACH, tracker.evaluate(cmd1, surface, 32, 32).action)
        tracker.markAttached(cmd1, surface, 32, 32)

        assertEquals(Action.ATTACH, tracker.evaluate(cmd2, surface, 32, 32).action)
    }

    @Test
    fun `null cmd defers attach until server entry point is ready`() {
        val tracker = SurfaceSlotTracker()
        val cmd = Any()
        val surface = Any()

        assertEquals(Action.SKIP, tracker.evaluate(null, surface, 32, 32).action)
        assertEquals(Action.ATTACH, tracker.evaluate(cmd, surface, 32, 32).action)
    }

    @Test
    fun `non-positive dimensions skip attach while null surface still detaches`() {
        val tracker = SurfaceSlotTracker()
        val cmd = Any()
        val surface = Any()

        assertEquals(Action.SKIP, tracker.evaluate(cmd, surface, 0, 0).action)
        assertEquals(Action.SKIP, tracker.evaluate(cmd, surface, 0, 480).action)
        assertEquals(Action.SKIP, tracker.evaluate(cmd, surface, 640, 0).action)
        assertEquals(Action.SKIP, tracker.evaluate(cmd, surface, -1, 480).action)

        assertEquals(Action.ATTACH, tracker.evaluate(cmd, surface, 640, 480).action)
        tracker.markAttached(cmd, surface, 640, 480)
        assertEquals(Action.SKIP, tracker.evaluate(cmd, surface, 0, 0).action)
        assertEquals(Action.DETACH, tracker.evaluate(cmd, null, 0, 0).action)
    }
}
