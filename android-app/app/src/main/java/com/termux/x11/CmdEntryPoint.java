package com.termux.x11;

import android.os.Binder;
import android.os.ParcelFileDescriptor;
import android.view.Surface;

public class CmdEntryPoint extends Binder {
    public interface Listener {
        default void onBroadcast() {}
        default void onBroadcastDelayed() {}
        default void onDocumentTag(String tag) {}
    }

    private static volatile boolean libraryLoaded = false;
    private static volatile Listener listener = null;

    public static void ensureLoaded() {
        ensureLoaded(null);
    }

    public static void ensureLoaded(String customLibPath) {
        if (!libraryLoaded) {
            synchronized (CmdEntryPoint.class) {
                if (!libraryLoaded) {
                    if (customLibPath != null && !customLibPath.isEmpty()) {
                        System.load(customLibPath);
                    } else {
                        System.loadLibrary("Xlorie");
                    }
                    libraryLoaded = true;
                }
            }
        }
    }

    public static void setListener(Listener l) {
        listener = l;
    }

    public CmdEntryPoint() {
        ensureLoaded();
    }

    public native boolean start(String[] args);

    public native ParcelFileDescriptor getXConnection();

    public native void windowChanged(Surface surface);

    public native void cursorWindowChanged(Surface surface);

    public native ParcelFileDescriptor getLogcatOutput();

    public native void reportFatalError(String message);

    public static native boolean connected();

    @SuppressWarnings("unused")
    void sendBroadcast() {
        Listener l = listener;
        if (l != null) {
            l.onBroadcast();
        }
    }

    @SuppressWarnings("unused")
    void sendBroadcastDelayed() {
        Listener l = listener;
        if (l != null) {
            l.onBroadcastDelayed();
        }
    }

    @SuppressWarnings("unused")
    void setDocumentTag(String tag) {
        Listener l = listener;
        if (l != null) {
            l.onDocumentTag(tag);
        }
    }
}
