package com.termux.x11;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.Surface;

/**
 * Minimal JNI host base class expected by termux-x11's `libXlorie.so` (`activity.cpp`).
 */
public class MainActivity extends Activity {
    public static final Handler handler = new Handler(Looper.getMainLooper());

    @SuppressWarnings("unused")
    public long lastServerHeartbeat = 0L;

    static {
        CmdEntryPoint.ensureLoaded();
    }

    public void clientConnectedStateChanged() {
        // Subclasses override to update UI / connection state.
    }

    public void windowChanged(Surface surface) {
        // Subclasses override to forward surface to CmdEntryPoint.
    }

    public void windowChanged(Surface surface, int width, int height) {
        windowChanged(surface);
    }

    public void cursorWindowChanged(Surface surface) {
        // Subclasses override to forward cursor surface to CmdEntryPoint.
    }

    public void cursorWindowChanged(Surface surface, int width, int height) {
        cursorWindowChanged(surface);
    }

    public boolean handleKey(KeyEvent event) {
        return false;
    }

    @SuppressWarnings("unused")
    public static native void nativeSetLaunchWindowingModeFreeform(Object options);
}
