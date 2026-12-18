package io.github.trespssr.vagwine

import io.github.trespssr.vagwine.x11.LorieSurfaceBridge
import org.junit.Assert.assertEquals
import org.junit.Test

class LorieViewportTest {
    @Test
    fun `scales short ultrawide head units up to at least 640px height keeping aspect ratio`() {
        val dims = LorieSurfaceBridge.computeFullscreenFramebufferSize(1280, 480)
        assertEquals(1708, dims[0])
        assertEquals(640, dims[1])
    }

    @Test
    fun `scales 1024x600 head unit up to 640px height`() {
        val dims = LorieSurfaceBridge.computeFullscreenFramebufferSize(1024, 600)
        assertEquals(1092, dims[0])
        assertEquals(640, dims[1])
    }

    @Test
    fun `scales 800x480 screen up to 1068x640`() {
        val dims = LorieSurfaceBridge.computeFullscreenFramebufferSize(800, 480)
        assertEquals(1068, dims[0])
        assertEquals(640, dims[1])
    }

    @Test
    fun `preserves native 1920x720 ultrawide resolution`() {
        val dims = LorieSurfaceBridge.computeFullscreenFramebufferSize(1920, 720)
        assertEquals(1920, dims[0])
        assertEquals(720, dims[1])
    }

    @Test
    fun `scales high-dpi landscape phone down to 768px height`() {
        val dims = LorieSurfaceBridge.computeFullscreenFramebufferSize(2992, 1344)
        assertEquals(1710, dims[0])
        assertEquals(768, dims[1])
    }

    @Test
    fun `scales high-dpi portrait phone down to 960px width`() {
        val dims = LorieSurfaceBridge.computeFullscreenFramebufferSize(1344, 2992)
        assertEquals(960, dims[0])
        assertEquals(2138, dims[1])
    }

    @Test
    fun `scales narrow portrait phone up to 800px width`() {
        val dims = LorieSurfaceBridge.computeFullscreenFramebufferSize(720, 1600)
        assertEquals(800, dims[0])
        assertEquals(1778, dims[1])
    }

    @Test
    fun `scales square 640x640 display up to 800x800`() {
        val dims = LorieSurfaceBridge.computeFullscreenFramebufferSize(640, 640)
        assertEquals(800, dims[0])
        assertEquals(800, dims[1])
    }

    @Test
    fun `caps extreme aspect ratios to 2560px maximum framebuffer dimension`() {
        val ultraWide = LorieSurfaceBridge.computeFullscreenFramebufferSize(4000, 800)
        assertEquals(2560, ultraWide[0])
        assertEquals(512, ultraWide[1])

        val tallPortrait = LorieSurfaceBridge.computeFullscreenFramebufferSize(600, 3000)
        assertEquals(512, tallPortrait[0])
        assertEquals(2560, tallPortrait[1])
    }
}
