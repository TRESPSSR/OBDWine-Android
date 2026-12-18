package io.github.trespssr.vagwine.x11

import android.os.Parcel
import android.util.Log
import android.view.Surface
import com.termux.x11.CmdEntryPoint

/**
 * Tracks the currently attached `(CmdEntryPoint, Surface, width, height)` for an X11 output slot
 * so redundant `sendSurface()` / `surfaceChanged()` deliveries are skipped without tearing down
 * live `ASurfaceControl` cursor outputs inside `libXlorie.so`.
 */
class SurfaceSlotTracker {
    enum class Action {
        ATTACH,
        DETACH,
        SKIP,
    }

    data class Decision(
        val action: Action,
        val detachCmdToken: Any? = null,
    )

    private var attachedCmdToken: Any? = null
    private var attachedSurfaceToken: Any? = null
    private var attachedWidth: Int = -1
    private var attachedHeight: Int = -1

    @Synchronized
    fun evaluate(cmdToken: Any?, surfaceToken: Any?, width: Int, height: Int): Decision {
        if (surfaceToken == null) {
            val prevCmd = attachedCmdToken
            return if (prevCmd != null) {
                resetLocked()
                Decision(Action.DETACH, detachCmdToken = prevCmd)
            } else {
                Decision(Action.SKIP)
            }
        }
        if (cmdToken == null) {
            return Decision(Action.SKIP)
        }
        val normW = if (width > 0) width else 0
        val normH = if (height > 0) height else 0
        if (attachedCmdToken === cmdToken &&
            attachedSurfaceToken === surfaceToken &&
            attachedWidth == normW &&
            attachedHeight == normH
        ) {
            return Decision(Action.SKIP)
        }
        return Decision(Action.ATTACH)
    }

    @Synchronized
    fun markAttached(cmdToken: Any, surfaceToken: Any, width: Int, height: Int) {
        attachedCmdToken = cmdToken
        attachedSurfaceToken = surfaceToken
        attachedWidth = if (width > 0) width else 0
        attachedHeight = if (height > 0) height else 0
    }

    @Synchronized
    fun reset() {
        resetLocked()
    }

    private fun resetLocked() {
        attachedCmdToken = null
        attachedSurfaceToken = null
        attachedWidth = -1
        attachedHeight = -1
    }
}

/**
 * Safeguards in-process `Surface` handoffs to `libXlorie.so`.
 *
 * `libXlorie.so` calls `Surface.release()` and `Surface.destroy()` when closing or replacing an
 * output (`renderer.cpp:releaseWinAndSurface`). Because `:x11` runs Xlorie in the same process as
 * `EmbeddedX11Activity`, passing `SurfaceView.getHolder().getSurface()` directly lets Xlorie
 * destroy the `SurfaceView`'s own `mSurface`. Cloning via `Parcel` with flags `0` mimics Binder
 * IPC semantics so Xlorie owns an independent Java `Surface` wrapper while `SurfaceView`'s live
 * `Surface` remains intact.
 */
object LorieSurfaceBridge {
    const val TAG = "VagWineX11Surface"

    @JvmStatic
    fun computeFullscreenFramebufferSize(measuredW: Int, availH: Int): IntArray {
        val w = maxOf(2, measuredW)
        val h = maxOf(2, availH)
        var targetW = w
        var targetH = h
        if (w < h) {
            if (w > 960) {
                targetW = 960
                targetH = maxOf(2, Math.round(h * 960f / w))
            } else if (w < 800) {
                targetW = 800
                targetH = maxOf(2, Math.round(h * 800f / w))
            }
        } else {
            if (h > 768) {
                targetH = 768
                targetW = maxOf(2, Math.round(w * 768f / h))
            } else if (h < 640) {
                targetH = 640
                targetW = maxOf(2, Math.round(w * 640f / h))
            }
            if (targetW < 800) {
                targetW = 800
                targetH = maxOf(640, Math.round(h * 800f / w))
            }
        }
        val maxDim = 2560
        if (targetW > maxDim || targetH > maxDim) {
            val scale = maxDim.toFloat() / maxOf(targetW, targetH).toFloat()
            targetW = maxOf(2, Math.round(targetW * scale))
            targetH = maxOf(2, Math.round(targetH * scale))
        }
        targetW = maxOf(2, (targetW + 1) and 1.inv())
        targetH = maxOf(2, (targetH + 1) and 1.inv())
        return intArrayOf(targetW, targetH)
    }

    fun cloneSurfaceForInProcessXlorie(surface: Surface): Surface? {
        if (!surface.isValid) return null
        val parcel = Parcel.obtain()
        return try {
            // Flags MUST be 0 so writeToParcel copies without releasing the source Surface.
            surface.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val cloned = Surface.CREATOR.createFromParcel(parcel)
            if (cloned !== surface && cloned.isValid) {
                cloned
            } else {
                runCatching { cloned.release() }
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Parcel Surface clone threw: ${t.message}")
            null
        } finally {
            parcel.recycle()
        }
    }

    fun dispatchSurfaceChange(
        slotName: String,
        tracker: SurfaceSlotTracker,
        cmd: CmdEntryPoint?,
        surface: Surface?,
        width: Int,
        height: Int,
        deliver: (CmdEntryPoint, Surface?) -> Unit,
    ) {
        val effectiveSurface = surface?.takeIf { it.isValid }
        val decision = tracker.evaluate(cmd, effectiveSurface, width, height)
        when (decision.action) {
            SurfaceSlotTracker.Action.SKIP -> return
            SurfaceSlotTracker.Action.DETACH -> {
                val detachCmd = (decision.detachCmdToken as? CmdEntryPoint) ?: cmd
                if (detachCmd != null) {
                    runCatching { deliver(detachCmd, null) }
                        .onFailure { err -> Log.w(TAG, "Failed to detach $slotName surface: ${err.message}") }
                    Log.i(TAG, "Detached $slotName surface")
                }
            }
            SurfaceSlotTracker.Action.ATTACH -> {
                val targetCmd = cmd ?: return
                val src = effectiveSurface ?: return
                val cloned = cloneSurfaceForInProcessXlorie(src)
                if (cloned == null) {
                    Log.w(
                        TAG,
                        "Failed to clone $slotName surface via Parcel (${width}x${height}); skipping attach to protect SurfaceView",
                    )
                    return
                }
                runCatching { deliver(targetCmd, cloned) }
                    .onSuccess {
                        tracker.markAttached(targetCmd, src, width, height)
                        Log.i(
                            TAG,
                            "Attached $slotName surface ${width}x${height} (cloned=true origValid=${src.isValid})",
                        )
                    }
                    .onFailure { err ->
                        runCatching { cloned.release() }
                        Log.w(TAG, "Failed to deliver $slotName surface: ${err.message}")
                    }
            }
        }
    }
}
