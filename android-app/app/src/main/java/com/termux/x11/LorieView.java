package com.termux.x11;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.Region;
import android.graphics.drawable.ColorDrawable;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.util.AttributeSet;
import android.view.Choreographer;
import android.view.Display;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import java.nio.charset.StandardCharsets;

public class LorieView extends FrameLayout {
    public static final int BUTTON_UNDEFINED = 0;
    public static final int BUTTON_LEFT = 1;
    public static final int BUTTON_MIDDLE = 2;
    public static final int BUTTON_RIGHT = 3;
    public static final int BUTTON_SCROLL = 4;

    public interface OnFramebufferResizeListener {
        void onFramebufferResized(int width, int height);
    }

    public MainActivity activity;

    private volatile long mNativeContext = 0L;
    private final Point framebufferSize = new Point(1024, 768);
    private boolean fixedResolution = true;
    private int lastNotifiedFbW = -1;
    private int lastNotifiedFbH = -1;
    private OnFramebufferResizeListener framebufferResizeListener;
    private float rendererZoom = 100f;
    private final Rect viewport = new Rect();
    private final Rect inputViewport = new Rect();
    private float inputSourceLeft = 0f;
    private float inputSourceTop = 0f;
    private float inputSourceWidth = 1024f;
    private float inputSourceHeight = 768f;
    private int obscuredBottom = 0;
    private boolean clipboardSyncEnabled = true;
    private volatile boolean paused = false;
    private boolean cursorCallbackScheduled = false;
    private long cursorActiveUntilNanos = 0L;
    private final int[] lastCursorState = new int[6];
    private boolean hasLastCursorState = false;
    private int lastPlacedVpLeft = -1;
    private int lastPlacedVpTop = -1;
    private int lastPlacedVpW = -1;
    private int lastPlacedVpH = -1;
    private float lastPlacedSrcLeft = -1f;
    private float lastPlacedSrcTop = -1f;
    private float lastPlacedSrcW = -1f;
    private float lastPlacedSrcH = -1f;
    private static final long CURSOR_IDLE_GRACE_NANOS = 500_000_000L;

    public void setPaused(boolean paused) {
        this.paused = paused;
        cursorCallbackScheduled = false;
        Choreographer.getInstance().removeFrameCallback(cursorPlacer);
        if (!paused && isAttachedToWindow() && mNativeContext != 0L) {
            scheduleCursorUpdate();
        }
    }

    private void scheduleCursorUpdate() {
        if (paused || mNativeContext == 0L || !isAttachedToWindow()) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post(this::scheduleCursorUpdate);
            return;
        }
        long deadline = System.nanoTime() + CURSOR_IDLE_GRACE_NANOS;
        if (deadline > cursorActiveUntilNanos) {
            cursorActiveUntilNanos = deadline;
        }
        if (!cursorCallbackScheduled) {
            cursorCallbackScheduled = true;
            Choreographer.getInstance().postFrameCallback(cursorPlacer);
        }
    }
    private long lastClipboardTimestamp = 0L;
    private final ClipboardManager clipboard;
    private final InputMethodManager imm;
    private final int[] cursorState = new int[6];

    private final HoleSurfaceView pictureView;
    private final HoleSurfaceView cursorView;

    static {
        CmdEntryPoint.ensureLoaded();
    }

    @SuppressWarnings("unused")
    static class CriticalNativeProbe {
        static native boolean probe(long value);
    }

    private static final class HoleSurfaceView extends SurfaceView {
        private final Rect hole = new Rect();
        private final int[] location = new int[2];

        HoleSurfaceView(Context context) {
            super(context);
        }

        void setHole(Rect rect) {
            if (hole.equals(rect)) return;
            hole.set(rect);
            invalidate();
        }

        private void punchHole(Canvas canvas) {
            if (hole.isEmpty()) return;
            canvas.save();
            canvas.clipRect(hole);
            canvas.drawColor(0, PorterDuff.Mode.CLEAR);
            canvas.restore();
        }

        @SuppressLint("MissingSuperCall")
        @Override
        public void draw(Canvas canvas) {
            punchHole(canvas);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            punchHole(canvas);
        }

        @Override
        public boolean gatherTransparentRegion(Region region) {
            if (region != null && !hole.isEmpty()) {
                getLocationInWindow(location);
                region.op(
                        location[0] + hole.left,
                        location[1] + hole.top,
                        location[0] + hole.right,
                        location[1] + hole.bottom,
                        Region.Op.UNION);
            }
            return true;
        }
    }

    private final Choreographer.FrameCallback cursorPlacer = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            cursorCallbackScheduled = false;
            if (paused || mNativeContext == 0L || !isAttachedToWindow()) return;
            boolean changed = placeCursor();
            long now = System.nanoTime();
            if (changed) {
                long extended = now + CURSOR_IDLE_GRACE_NANOS;
                if (extended > cursorActiveUntilNanos) {
                    cursorActiveUntilNanos = extended;
                }
            }
            if (now < cursorActiveUntilNanos) {
                cursorCallbackScheduled = true;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    };

    private final SurfaceHolder.Callback surfaceCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {}

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (activity != null) {
                activity.windowChanged(holder.getSurface(), width, height);
            }
            updateViewport();
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            if (activity != null) {
                activity.windowChanged(null);
            }
        }
    };

    private final SurfaceHolder.Callback cursorSurfaceCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {}

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (activity != null) {
                activity.cursorWindowChanged(holder.getSurface(), width, height);
            }
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            if (activity != null) {
                activity.cursorWindowChanged(null);
            }
        }
    };

    public LorieView(Context context) {
        this(context, null);
    }

    public LorieView(Context context, AttributeSet attrs) {
        super(context, attrs);
        if (context instanceof MainActivity) {
            this.activity = (MainActivity) context;
        }
        clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);

        pictureView = new HoleSurfaceView(context);
        cursorView = new HoleSurfaceView(context);
        pictureView.getHolder().addCallback(surfaceCallback);
        cursorView.getHolder().addCallback(cursorSurfaceCallback);
        cursorView.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        cursorView.setZOrderMediaOverlay(true);
        addView(pictureView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        addView(cursorView, new LayoutParams(32, 32));

        mNativeContext = nativeInit();
        if (mNativeContext != 0L) {
            setFiltering(mNativeContext, GLES20.GL_LINEAR);
            setClipboardSyncEnabled(mNativeContext, true, true);
        }

        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackground(new ColorDrawable(Color.TRANSPARENT) {
            @Override public boolean isStateful() { return true; }
            @Override public boolean hasFocusStateSpecified() { return true; }
        });
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!paused) {
            scheduleCursorUpdate();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        cursorCallbackScheduled = false;
        Choreographer.getInstance().removeFrameCallback(cursorPlacer);
        if (mNativeContext != 0L) {
            nativeDestroy(mNativeContext);
            mNativeContext = 0L;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        updateViewport();
    }

    public void setTargetResolution(int width, int height) {
        if (width > 0 && height > 0) {
            fixedResolution = true;
            framebufferSize.set(width, height);
        } else {
            fixedResolution = false;
            int w = getMeasuredWidth();
            int h = getMeasuredHeight();
            if (w > 0 && h > 0) {
                framebufferSize.set(w, h);
            }
        }
        updateViewport();
    }

    public Point getFramebufferSize() {
        return new Point(framebufferSize);
    }

    public void setOnFramebufferResizeListener(OnFramebufferResizeListener listener) {
        this.framebufferResizeListener = listener;
        if (listener != null && fixedResolution && framebufferSize.x > 0 && framebufferSize.y > 0) {
            listener.onFramebufferResized(framebufferSize.x, framebufferSize.y);
        }
    }

    public Rect getInputViewport() {
        return new Rect(inputViewport);
    }

    public void setObscuredBottom(int height) {
        if (obscuredBottom != height) {
            obscuredBottom = Math.max(0, height);
            updateViewport();
        }
    }

    public void sendSurface() {
        if (activity == null) return;
        Surface surface = pictureView.getHolder().getSurface();
        Surface cursorSurface = cursorView.getHolder().getSurface();
        Rect picFrame = pictureView.getHolder().getSurfaceFrame();
        int picW = picFrame != null && picFrame.width() > 0 ? picFrame.width() : pictureView.getWidth();
        int picH = picFrame != null && picFrame.height() > 0 ? picFrame.height() : pictureView.getHeight();
        Rect curFrame = cursorView.getHolder().getSurfaceFrame();
        int curW = curFrame != null && curFrame.width() > 0 ? curFrame.width() : cursorView.getWidth();
        int curH = curFrame != null && curFrame.height() > 0 ? curFrame.height() : cursorView.getHeight();
        activity.windowChanged(surface != null && surface.isValid() ? surface : null, picW, picH);
        activity.cursorWindowChanged(cursorSurface != null && cursorSurface.isValid() ? cursorSurface : null, curW, curH);
        updateViewport();
    }

    public void connectFd(int fd) {
        if (mNativeContext != 0L) {
            hasLastCursorState = false;
            connect(mNativeContext, fd);
            scheduleCursorUpdate();
        }
    }

    public boolean isConnected() {
        return mNativeContext != 0L && connected(mNativeContext);
    }

    public void disconnect() {
        if (mNativeContext != 0L) {
            connect(mNativeContext, -1);
        }
    }

    public int getZoomPercent() {
        return Math.round(rendererZoom);
    }

    public int adjustZoomByFactor(float factor) {
        return setZoomPercent(Math.round(rendererZoom * factor));
    }

    public int setZoomPercent(int percent) {
        int clamped = Math.max(100, Math.min(350, percent));
        rendererZoom = clamped;
        if (mNativeContext != 0L) {
            setRendererZoom(mNativeContext, clamped);
            scheduleCursorUpdate();
        }
        return clamped;
    }

    public void resetZoom() {
        setZoomPercent(100);
        if (mNativeContext != 0L) {
            clearZoomAnchor(mNativeContext);
            scheduleCursorUpdate();
        }
    }

    public void setPinchZoomFocus(float sourceX, float sourceY, float fracX, float fracY) {
        if (mNativeContext != 0L) {
            setZoomAnchor(mNativeContext, sourceX, sourceY, fracX, fracY);
            scheduleCursorUpdate();
        }
    }

    public void clearPinchZoomFocus() {
        if (mNativeContext != 0L) {
            clearZoomAnchor(mNativeContext);
            scheduleCursorUpdate();
        }
    }

    public PointF mapViewToFramebuffer(float viewX, float viewY) {
        float vpW = Math.max(1f, (float) inputViewport.width());
        float vpH = Math.max(1f, (float) inputViewport.height());
        float srcW = inputSourceWidth > 0f ? inputSourceWidth : (float) framebufferSize.x;
        float srcH = inputSourceHeight > 0f ? inputSourceHeight : (float) framebufferSize.y;
        float fx = inputSourceLeft + ((viewX - inputViewport.left) / vpW) * srcW;
        float fy = inputSourceTop + ((viewY - inputViewport.top) / vpH) * srcH;
        fx = Math.max(0f, Math.min(framebufferSize.x - 1f, fx));
        fy = Math.max(0f, Math.min(framebufferSize.y - 1f, fy));
        return new PointF(fx, fy);
    }

    public PointF getCursorPositionPoint() {
        if (mNativeContext == 0L) return new PointF(0f, 0f);
        long packed = getCursorPosition(mNativeContext);
        return new PointF((float) (packed >>> 32), (float) (packed & 0xFFFFFFFFL));
    }

    public void sendPointerEvent(float x, float y, int whichButton, boolean buttonDown, boolean relative) {
        if (mNativeContext != 0L) {
            sendMouseEvent(mNativeContext, x, y, whichButton, buttonDown, relative);
            scheduleCursorUpdate();
        }
    }

    public boolean sendKey(int scanCode, int keyCode, boolean keyDown) {
        if (mNativeContext == 0L) return false;
        boolean handled = sendKeyEvent(mNativeContext, scanCode, keyCode, keyDown);
        scheduleCursorUpdate();
        return handled;
    }

    public void sendText(String text) {
        if (mNativeContext != 0L && text != null && !text.isEmpty()) {
            sendTextEvent(mNativeContext, text.getBytes(StandardCharsets.UTF_8));
        }
    }

    public void toggleKeyboardVisible() {
        if (imm == null) return;
        requestFocus();
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            android.view.WindowInsets insets = getRootWindowInsets();
            boolean imeVisible = insets != null && insets.isVisible(android.view.WindowInsets.Type.ime());
            if (imeVisible) {
                imm.hideSoftInputFromWindow(getWindowToken(), 0);
            } else {
                imm.showSoftInput(this, 0);
            }
            return;
        }
        @SuppressWarnings("deprecation")
        boolean ignored = false;
        imm.toggleSoftInput(0, 0);
    }

    private void updateViewport() {
        if (mNativeContext == 0L) return;
        int measuredW = getMeasuredWidth();
        int measuredH = getMeasuredHeight();
        if (measuredW <= 0 || measuredH <= 0) return;

        if (!fixedResolution) {
            int[] dims = io.github.trespssr.vagwine.x11.LorieSurfaceBridge
                    .computeFullscreenFramebufferSize(measuredW, measuredH);
            framebufferSize.set(dims[0], dims[1]);
        }
        int fbW = Math.max(1, framebufferSize.x);
        int fbH = Math.max(1, framebufferSize.y);

        int visibleH = Math.max(1, measuredH - obscuredBottom);
        int drawW = measuredW;
        int drawH = visibleH;
        if (drawW * fbH > drawH * fbW) {
            drawW = Math.max(1, drawH * fbW / fbH);
        } else {
            drawH = Math.max(1, drawW * fbH / fbW);
        }
        int left = (measuredW - drawW) / 2;
        int top = Math.max(0, (visibleH - drawH) / 2);

        viewport.set(left, top, left + drawW, top + drawH);
        int hiddenBottom = Math.max(0, viewport.bottom - visibleH);
        if ((Math.round(rendererZoom) == 100 && hiddenBottom == 0) || inputSourceWidth <= 0f || inputSourceHeight <= 0f) {
            inputViewport.set(viewport);
            inputSourceLeft = 0f;
            inputSourceTop = 0f;
            inputSourceWidth = fbW;
            inputSourceHeight = fbH;
        }
        setViewport(mNativeContext, viewport.left, viewport.top, viewport.width(), viewport.height(), fbW, fbH, hiddenBottom);
        pictureView.setHole(inputViewport);

        Display d = getDisplay();
        int framerate = d != null ? Math.max(30, Math.round(d.getRefreshRate())) : 60;
        String displayName = (d == null || d.getDisplayId() == Display.DEFAULT_DISPLAY) ? "builtin" : "external";
        sendWindowChange(mNativeContext, fbW, fbH, framerate, displayName);
        if (framebufferResizeListener != null && (fbW != lastNotifiedFbW || fbH != lastNotifiedFbH)) {
            lastNotifiedFbW = fbW;
            lastNotifiedFbH = fbH;
            framebufferResizeListener.onFramebufferResized(fbW, fbH);
        }
        scheduleCursorUpdate();
    }

    private boolean placeCursor() {
        if (mNativeContext == 0L || inputSourceWidth <= 0f || inputSourceHeight <= 0f) return false;
        if (!getCursorState(mNativeContext, cursorState)) return false;
        boolean stateChanged = !hasLastCursorState
                || cursorState[0] != lastCursorState[0]
                || cursorState[1] != lastCursorState[1]
                || cursorState[2] != lastCursorState[2]
                || cursorState[3] != lastCursorState[3]
                || cursorState[4] != lastCursorState[4]
                || cursorState[5] != lastCursorState[5];
        boolean vpChanged = lastPlacedVpLeft != inputViewport.left
                || lastPlacedVpTop != inputViewport.top
                || lastPlacedVpW != inputViewport.width()
                || lastPlacedVpH != inputViewport.height()
                || lastPlacedSrcLeft != inputSourceLeft
                || lastPlacedSrcTop != inputSourceTop
                || lastPlacedSrcW != inputSourceWidth
                || lastPlacedSrcH != inputSourceHeight;
        if (!stateChanged && !vpChanged) return false;

        System.arraycopy(cursorState, 0, lastCursorState, 0, 6);
        hasLastCursorState = true;
        lastPlacedVpLeft = inputViewport.left;
        lastPlacedVpTop = inputViewport.top;
        lastPlacedVpW = inputViewport.width();
        lastPlacedVpH = inputViewport.height();
        lastPlacedSrcLeft = inputSourceLeft;
        lastPlacedSrcTop = inputSourceTop;
        lastPlacedSrcW = inputSourceWidth;
        lastPlacedSrcH = inputSourceHeight;

        float scaleX = inputViewport.width() / inputSourceWidth;
        float scaleY = inputViewport.height() / inputSourceHeight;
        int w = Math.max(32, (Math.round(cursorState[4] * scaleX) + 31) / 32 * 32);
        int h = Math.max(32, (Math.round(cursorState[5] * scaleY) + 31) / 32 * 32);
        ViewGroup.LayoutParams params = cursorView.getLayoutParams();
        if (params.width != w || params.height != h) {
            params.width = w;
            params.height = h;
            cursorView.setLayoutParams(params);
        }
        cursorView.setTranslationX(Math.round(inputViewport.left + (cursorState[0] - cursorState[2] - inputSourceLeft) * scaleX));
        cursorView.setTranslationY(Math.round(inputViewport.top + (cursorState[1] - cursorState[3] - inputSourceTop) * scaleY));
        return true;
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_ACTION_NONE;
        return new BaseInputConnection(this, false) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                if (text != null && text.length() > 0) {
                    sendText(text.toString());
                }
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                for (int i = 0; i < beforeLength; i++) {
                    sendKey(0, KeyEvent.KEYCODE_DEL, true);
                    sendKey(0, KeyEvent.KEYCODE_DEL, false);
                }
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                return LorieView.this.dispatchKeyEvent(event);
            }

            @Override
            public Editable getEditable() {
                return null;
            }
        };
    }

    @Override
    public boolean dispatchKeyEventPreIme(KeyEvent event) {
        if (activity != null && activity.handleKey(event)) {
            return true;
        }
        return super.dispatchKeyEventPreIme(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_BACK
                || code == KeyEvent.KEYCODE_VOLUME_UP
                || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE
                || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || code == KeyEvent.KEYCODE_MEDIA_PLAY
                || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                || code == KeyEvent.KEYCODE_MEDIA_NEXT
                || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                || code == KeyEvent.KEYCODE_MEDIA_STOP
                || code == KeyEvent.KEYCODE_HEADSETHOOK) {
            return super.dispatchKeyEvent(event);
        }
        if (code != KeyEvent.KEYCODE_UNKNOWN) {
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
            if (down || event.getAction() == KeyEvent.ACTION_UP) {
                if (event.getUnicodeChar() > 0 && down && event.getAction() == KeyEvent.ACTION_DOWN
                        && (code == KeyEvent.KEYCODE_SPACE || Character.isLetterOrDigit(event.getUnicodeChar()))) {
                    sendKey(event.getScanCode(), code, true);
                    return true;
                }
                sendKey(event.getScanCode(), code, down);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @SuppressWarnings("unused")
    private void setRendererViewport(
            int viewportLeft,
            int viewportTop,
            int viewportWidth,
            int viewportHeight,
            float sourceLeft,
            float sourceTop,
            float sourceWidth,
            float sourceHeight) {
        MainActivity.handler.post(() -> {
            inputViewport.set(viewportLeft, viewportTop, viewportLeft + viewportWidth, viewportTop + viewportHeight);
            inputSourceLeft = sourceLeft;
            inputSourceTop = sourceTop;
            inputSourceWidth = sourceWidth;
            inputSourceHeight = sourceHeight;
            pictureView.setHole(inputViewport);
            scheduleCursorUpdate();
        });
    }

    @SuppressWarnings("unused")
    void resetIme() {
        MainActivity.handler.post(() -> {
            if (imm != null) {
                imm.restartInput(this);
            }
        });
    }

    @SuppressWarnings("unused")
    void setClipboardText(String text) {
        if (text == null) return;
        MainActivity.handler.post(() -> {
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("OBDWine X11", text));
                lastClipboardTimestamp = System.currentTimeMillis() + 150;
            }
        });
    }

    @SuppressWarnings("unused")
    void requestClipboard() {
        MainActivity.handler.post(() -> {
            ClipDescription desc = clipboardSyncEnabled && clipboard != null ? clipboard.getPrimaryClipDescription() : null;
            boolean isText = desc != null && (desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)
                    || desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML));
            CharSequence clip = isText ? clipboard.getText() : null;
            String text = clip != null ? clip.toString() : "";
            long ctx = mNativeContext;
            if (ctx != 0L) {
                sendClipboardEvent(ctx, text.getBytes(StandardCharsets.UTF_8));
            }
        });
    }

    @SuppressWarnings("unused")
    private void onSyncReply(int serial) {}

    public void checkClipboardChange() {
        if (!clipboardSyncEnabled || clipboard == null || mNativeContext == 0L) return;
        ClipDescription desc = clipboard.getPrimaryClipDescription();
        long ts = (desc == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
                ? lastClipboardTimestamp + 1
                : desc.getTimestamp();
        if (desc != null && ts > lastClipboardTimestamp &&
                (desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                        desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML))) {
            lastClipboardTimestamp = ts;
            sendClipboardAnnounce(mNativeContext);
        }
    }

    private native long nativeInit();
    private native void nativeDestroy(long ptr);
    private native void setFiltering(long ptr, int filtering);
    private native void setClipboardSyncEnabled(long ptr, boolean enabled, boolean ignored);
    private native void sendClipboardAnnounce(long ptr);
    private native void sendClipboardEvent(long ptr, byte[] text);
    private native void sendWindowChange(long ptr, int width, int height, int framerate, String name);
    private native void setViewport(long ptr, int x, int y, int width, int height, int expectedWidth, int expectedHeight, int hiddenBottom);
    private native void setRendererZoom(long ptr, int percent);
    private native void setZoomAnchor(long ptr, float sourceX, float sourceY, float fracX, float fracY);
    private native void clearZoomAnchor(long ptr);
    private native void setFollowCursorPan(long ptr, boolean enabled);
    private native long getCursorPosition(long ptr);
    private native boolean getCursorState(long ptr, int[] state);
    private native void sendSync(long ptr, int serial);
    private static native void connect(long ptr, int fd);
    private static native boolean connected(long ptr);
    private static native void startLogcat(long ptr, int fd);
    private native void sendMouseEvent(long ptr, float x, float y, int whichButton, boolean buttonDown, boolean relative);
    private native void sendTouchEvent(long ptr, int action, int id, int x, int y);
    private native void sendStylusEvent(long ptr, float x, float y, int pressure, int tiltX, int tiltY, int orientation, int buttons, boolean eraser, boolean mouseMode);
    private native void requestStylusEnabled(long ptr, boolean enabled);
    private native void sendLockKeysState(long ptr, int state);
    private native boolean sendKeyEvent(long ptr, int scanCode, int keyCode, boolean keyDown);
    private native void sendTextEvent(long ptr, byte[] text);
    private static native boolean requestConnection(long ptr);
    public static native long getLastInputTimestamp();
    public static native void markUserActivity();
}
