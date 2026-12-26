package io.github.trespssr.vagwine.x11

import kotlin.math.abs

class DirectTouchDoubleTapSnapper(
    private val maxIntervalMs: Long = DEFAULT_MAX_INTERVAL_MS,
    private val maxFbDx: Float = DEFAULT_MAX_FB_DX,
    private val maxFbDy: Float = DEFAULT_MAX_FB_DY,
) {
    data class SnapResult(
        val fbX: Float,
        val fbY: Float,
        val snapped: Boolean,
    )

    private var hasLastTap = false
    private var lastTapTimeMs = 0L
    private var lastFbX = 0f
    private var lastFbY = 0f

    fun previewHover(fbX: Float, fbY: Float, nowMs: Long): SnapResult =
        if (matchesLastTap(fbX, fbY, nowMs)) {
            SnapResult(fbX = lastFbX, fbY = lastFbY, snapped = true)
        } else {
            SnapResult(fbX = fbX, fbY = fbY, snapped = false)
        }

    fun commitTap(fbX: Float, fbY: Float, nowMs: Long): SnapResult {
        if (matchesLastTap(fbX, fbY, nowMs)) {
            val snappedX = lastFbX
            val snappedY = lastFbY
            reset()
            return SnapResult(fbX = snappedX, fbY = snappedY, snapped = true)
        }
        hasLastTap = true
        lastTapTimeMs = nowMs
        lastFbX = fbX
        lastFbY = fbY
        return SnapResult(fbX = fbX, fbY = fbY, snapped = false)
    }

    fun reset() {
        hasLastTap = false
        lastTapTimeMs = 0L
        lastFbX = 0f
        lastFbY = 0f
    }

    private fun matchesLastTap(fbX: Float, fbY: Float, nowMs: Long): Boolean {
        if (!hasLastTap) return false
        val dt = nowMs - lastTapTimeMs
        if (dt < 0L || dt > maxIntervalMs) return false
        return abs(fbX - lastFbX) <= maxFbDx && abs(fbY - lastFbY) <= maxFbDy
    }

    companion object {
        const val DEFAULT_MAX_INTERVAL_MS = 480L
        const val DEFAULT_MAX_FB_DX = 16f
        const val DEFAULT_MAX_FB_DY = 10f
    }
}
