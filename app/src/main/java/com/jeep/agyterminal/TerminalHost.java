package com.jeep.agyterminal;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.OverScroller;
import android.widget.PopupWindow;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.WcWidth;
import com.termux.view.TerminalView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Wraps {@link TerminalView} to provide 120Hz VSync-synced smooth scrolling, instant touch
 * interruption of flings, scroll-position preservation while reading history, full gesture control
 * across alternate-screen and mouse-tracking apps (Vim, tmux, less, htop), pinch-to-zoom, and a
 * crisp Material-style scrollbar.
 */
final class TerminalHost extends FrameLayout {
    interface Listener {
        void onTap();
        void onScaleStep(int delta);
        void onScrollStateChanged(boolean scrolledUp, int linesFromBottom);
    }

    private static final int MAX_ALT_STEP_LINES = 24;
    private static final int MAX_TAP_CURSOR_STEPS = 512;
    private static final int MAX_ALT_TAP_STEPS = 120;
    private static final float MOUSE_WHEEL_LINE_SCALE = 2.5f;
    private static final long SCROLLBAR_HOLD_MS = 900L;
    private static final long SCROLLBAR_FADE_MS = 260L;

    final TerminalView view;
    private final Listener listener;
    private final OverScroller scroller;
    private final GestureDetector gestureDetector;
    private final ScaleGestureDetector scaleDetector;
    private final Paint metricPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrollBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF scrollBarRect = new RectF();

    /** Sub-pixel vertical offset <= 0 (0 = pinned to bottom, negative = scrolled up into history). */
    private float scrollY;
    private float savedLinesFromBottom;
    private float flingExtraOffset;
    private float altScrollRemainder;
    private float scaleAccum = 1f;
    private boolean followBottom = true;
    private boolean animatingToBottom;
    private boolean lastDragDown;
    private boolean ignoreUntilUp;
    private boolean scaling;
    private boolean multiTouch;
    private boolean flinging;
    private boolean altFlinging;
    private boolean stoppedFlingOnDown;
    private int altLastFlingY;
    private int mouseScrollCol = 1;
    private int mouseScrollRow = 1;
    private int lastSelCursorRow = -1;
    private int lastSelCursorCol = -1;
    private boolean touching;
    private boolean lastReportedUp;
    private int lastReportedLines = -1;
    private int lastKnownRows = -1;
    private int lastKnownCols = -1;

    // Reflection bridge into Termux TextSelectionCursorController & handles for 120Hz selection scrolling.
    private boolean selReflectInit;
    private Field fSelController;
    private Method mSelGetSelectors;
    private Field fSelStartHandle;
    private Field fSelEndHandle;
    private Field fSelShowStartTime;
    private Field fSelX1;
    private Field fSelX2;
    private Field fSelY1;
    private Field fSelY2;
    private Field fHandlePopup;
    private Field fHandlePointX;
    private Field fHandlePointY;
    private Field fHandleDragging;
    private Method mHandleShow;
    private Method mHandleHide;
    private boolean selHandlesHooked;
    private final int[] selCoords = new int[]{-1, -1, -1, -1};
    private final int[] viewWinLoc = new int[2];

    private int cachedTopOffset;
    private long lastScrollAt;
    private float scrollBarAlpha;
    private int scrollBarColor;
    private final float scrollBarWidth;
    private final float scrollBarMargin;
    private final float scrollBarMinHeight;

    private final Runnable flingTick = new Runnable() {
        @Override public void run() {
            if (!flinging) return;
            if (scroller.computeScrollOffset()) {
                float nextY = animatingToBottom ? scroller.getCurrY() : scroller.getCurrY() + flingExtraOffset;
                if (animatingToBottom && nextY >= -0.5f) {
                    finishFollowBottom();
                    return;
                }
                setScrollYPx(nextY, true);
                if (!scroller.isFinished()) {
                    postOnAnimation(this);
                    return;
                }
            }
            if (animatingToBottom) {
                finishFollowBottom();
                return;
            }
            flinging = false;
            flingExtraOffset = 0f;
            if (scrollY >= -lineSpacing() * 0.35f) {
                followBottom = true;
                scrollY = 0f;
                savedLinesFromBottom = 0f;
                applyTopRow(0, false);
                notifyScrollListener();
                invalidate();
            }
            lastScrollAt = SystemClock.uptimeMillis();
            postOnAnimation(fadeTick);
        }
    };

    private final Runnable altFlingTick = new Runnable() {
        @Override public void run() {
            if (!altFlinging) return;
            TerminalEmulator em = view.mEmulator;
            if (em == null || !isAltOrMouseMode(em)) {
                cancelAltFling();
                return;
            }
            if (scroller.computeScrollOffset()) {
                int currY = scroller.getCurrY();
                float dy = currY - altLastFlingY;
                altLastFlingY = currY;
                handleAlternateScroll(dy);
                if (!scroller.isFinished() && altFlinging) {
                    postOnAnimation(this);
                    return;
                }
            }
            altFlinging = false;
        }
    };

    private final Runnable fadeTick = new Runnable() {
        @Override public void run() {
            if (touching || flinging || altFlinging) return;
            long elapsed = SystemClock.uptimeMillis() - lastScrollAt;
            if (elapsed < SCROLLBAR_HOLD_MS) {
                postDelayed(this, SCROLLBAR_HOLD_MS - elapsed);
                return;
            }
            float t = (elapsed - SCROLLBAR_HOLD_MS) / (float) SCROLLBAR_FADE_MS;
            if (t >= 1f) {
                scrollBarAlpha = 0f;
                invalidate();
                return;
            }
            scrollBarAlpha = 1f - t;
            invalidate();
            postOnAnimation(this);
        }
    };

    TerminalHost(Context context, TerminalView view, Listener listener) {
        super(context);
        this.view = view;
        this.listener = listener;
        setWillNotDraw(false);
        setClipChildren(true);
        scroller = new OverScroller(context);
        scrollBarColor = Ui.color(context, R.color.text3);
        scrollBarWidth = Ui.dp(context, 3);
        scrollBarMargin = Ui.dp(context, 2);
        scrollBarMinHeight = Ui.dp(context, 28);

        addView(view, new LayoutParams(-1, -1));
        view.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> onViewLayout());

        gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override public boolean onSingleTapUp(MotionEvent e) {
                if (stoppedFlingOnDown) {
                    stoppedFlingOnDown = false;
                    return true;
                }
                if (view.isSelectingText()) {
                    forceStopTextSelection();
                    invalidate();
                } else {
                    view.requestFocus();
                    TerminalEmulator em = view.mEmulator;
                    if (em != null && em.isMouseTrackingActive()) {
                        if (tryMouseTap(e)) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        }
                    } else if (em != null && em.isAlternateBufferActive()) {
                        if (tryMoveAltCursorToTap(e)) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        }
                    } else if (tryMoveCursorToTap(e)) {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    }
                    listener.onTap();
                }
                return true;
            }

            @Override public void onLongPress(MotionEvent e) {
                if (scaling || multiTouch) return;
                TerminalEmulator em = view.mEmulator;
                if (em == null) return;
                if (view.isSelectingText()) {
                    forceStopTextSelection();
                }
                cancelScrollAnim();
                float oldShiftY = currentShiftY();
                float adjustedY = e.getY() - oldShiftY;
                MotionEvent adjusted = MotionEvent.obtain(e);
                adjusted.setLocation(e.getX(), Math.max(0f, Math.min(Math.max(0, view.getHeight() - 1), adjustedY)));
                ignoreUntilUp = true;
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                view.startTextSelectionMode(adjusted);
                adjusted.recycle();
                hookSelectionHandles();
                if (em.isMouseTrackingActive()) {
                    syncMouseCursorToTap(e);
                }
                syncCurrentSelectionHandles();
                invalidate();
            }

            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                TerminalEmulator em = view.mEmulator;
                if (em == null) return true;
                if (isAltOrMouseMode(em)) {
                    handleAlternateScroll(distanceY);
                    return true;
                }
                animatingToBottom = false;
                lastDragDown = distanceY > 0f;
                float targetY = scrollY + distanceY;
                if (distanceY < 0f && targetY < -0.25f) {
                    followBottom = false;
                    setScrollYPx(targetY, true);
                } else if (distanceY > 0f && targetY >= -lineSpacing() * 0.25f) {
                    followBottom = true;
                    setScrollYPx(0f, true);
                } else {
                    setScrollYPx(targetY, true);
                }
                return true;
            }

            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                TerminalEmulator em = view.mEmulator;
                if (em == null) return true;
                if (isAltOrMouseMode(em)) {
                    scroller.forceFinished(true);
                    altLastFlingY = 0;
                    scroller.fling(0, 0, 0, -Math.round(velocityY), 0, 0, -2_000_000, 2_000_000);
                    altFlinging = true;
                    removeCallbacks(altFlingTick);
                    postOnAnimation(altFlingTick);
                    return true;
                }
                int maxPx = maxScrollPx();
                if (maxPx <= 0) return true;
                scroller.forceFinished(true);
                flingExtraOffset = 0f;
                int startY = Math.round(scrollY);
                scroller.fling(0, startY, 0, -Math.round(velocityY), 0, 0, -maxPx, 0);
                if (velocityY < 0f && scroller.getFinalY() >= -lineSpacing() * 0.5f) {
                    if (scroller.getFinalY() < 0) {
                        scroller.forceFinished(true);
                        scroller.startScroll(0, startY, 0, -startY, 200);
                    }
                    animatingToBottom = true;
                } else {
                    animatingToBottom = false;
                    if (velocityY > 0f || scrollY < -0.25f) followBottom = false;
                }
                flinging = true;
                removeCallbacks(flingTick);
                postOnAnimation(flingTick);
                return true;
            }
        });

        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                scaling = true;
                scaleAccum = 1f;
                return true;
            }

            @Override public boolean onScale(ScaleGestureDetector detector) {
                scaleAccum *= detector.getScaleFactor();
                if (scaleAccum < 0.9f || scaleAccum > 1.1f) {
                    listener.onScaleStep(scaleAccum > 1f ? 1 : -1);
                    scaleAccum = 1f;
                }
                return true;
            }

            @Override public void onScaleEnd(ScaleGestureDetector detector) {
                scaling = false;
            }
        });
        scaleDetector.setQuickScaleEnabled(false);

        view.setOnTouchListener((v, event) -> handleTouch(event));
    }

    private static boolean isAltOrMouseMode(TerminalEmulator em) {
        return em.isAlternateBufferActive() || em.isMouseTrackingActive();
    }

    private boolean handleTouch(MotionEvent event) {
        TerminalEmulator em = view.mEmulator;
        if (em == null) return true;

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            stoppedFlingOnDown = flinging || altFlinging;
            ignoreUntilUp = false;
            touching = true;
            flinging = false;
            altFlinging = false;
            animatingToBottom = false;
            lastDragDown = false;
            flingExtraOffset = 0f;
            scroller.forceFinished(true);
            removeCallbacks(flingTick);
            removeCallbacks(altFlingTick);
            removeCallbacks(fadeTick);
            altScrollRemainder = 0f;
            scaling = false;
            multiTouch = false;
            scaleAccum = 1f;
            if (view.mRenderer != null) {
                int[] colRow = view.getColumnAndRow(event, false);
                if (colRow != null && colRow.length >= 2) {
                    mouseScrollCol = Math.max(1, Math.min(em.mColumns, colRow[0] + 1));
                    mouseScrollRow = Math.max(1, Math.min(em.mRows, colRow[1] + 1));
                }
            }
        } else if (ignoreUntilUp) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                ignoreUntilUp = false;
                touching = false;
            }
            return true;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (!multiTouch) {
                multiTouch = true;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                gestureDetector.onTouchEvent(cancel);
                cancel.recycle();
            }
        }

        if (view.isSelectingText()) {
            view.updateFloatingToolbarVisibility(event);
        } else {
            scaleDetector.onTouchEvent(event);
        }
        if (!scaling && !multiTouch && event.getPointerCount() == 1) {
            gestureDetector.onTouchEvent(event);
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touching = false;
            multiTouch = false;
            ignoreUntilUp = false;
            altScrollRemainder = 0f;
            if (!flinging && lastDragDown && scrollY >= -lineSpacing() * 0.5f) {
                followBottom = true;
                setScrollYPx(0f, false);
            }
            lastDragDown = false;
            if (!flinging && !altFlinging && scrollBarAlpha > 0f) {
                lastScrollAt = SystemClock.uptimeMillis();
                postDelayed(fadeTick, SCROLLBAR_HOLD_MS);
            }
        }
        return true;
    }

    private void cancelScrollAnim() {
        flinging = false;
        altFlinging = false;
        animatingToBottom = false;
        flingExtraOffset = 0f;
        scroller.forceFinished(true);
        removeCallbacks(flingTick);
        removeCallbacks(altFlingTick);
    }

    private void cancelAltFling() {
        altFlinging = false;
        scroller.forceFinished(true);
        removeCallbacks(altFlingTick);
    }

    /** Sends an exact 1-based left-mouse press + release to mouse-tracking apps (e.g. Vim mouse=a). */
    private boolean tryMouseTap(MotionEvent e) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.mRenderer == null || !em.isMouseTrackingActive()) return false;
        int[] colAndRow = view.getColumnAndRow(e, false);
        if (colAndRow == null || colAndRow.length < 2) return false;
        int col = Math.max(1, Math.min(em.mColumns, colAndRow[0] + 1));
        int row = Math.max(1, Math.min(em.mRows, colAndRow[1] + 1));
        em.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, col, row, true);
        em.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, col, row, false);
        return true;
    }

    private void syncMouseCursorToTap(MotionEvent e) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.mRenderer == null || !em.isMouseTrackingActive()) return;
        int[] colAndRow = view.getColumnAndRow(e, false);
        if (colAndRow == null || colAndRow.length < 2) return;
        int col = Math.max(1, Math.min(em.mColumns, colAndRow[0] + 1));
        int row = Math.max(1, Math.min(em.mRows, colAndRow[1] + 1));
        lastSelCursorRow = row;
        lastSelCursorCol = col;
        em.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, col, row, true);
        em.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, col, row, false);
    }

    /**
     * Zero-config alternate-buffer cursor tap fallback when mouse tracking is off (e.g. Vim without
     * mouse=a): moves cursor by arrow-key delta, skipping bottom-row prompts such as less/man.
     */
    private boolean tryMoveAltCursorToTap(MotionEvent e) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.mRenderer == null || !em.isCursorEnabled()) return false;
        int curRow = em.getCursorRow();
        int curCol = em.getCursorCol();
        // Skip bottom status/prompt line so tapping less/man to open keyboard won't scroll.
        if (curRow < 0 || curRow >= em.mRows - 1) return false;
        int[] colAndRow = view.getColumnAndRow(e, false);
        if (colAndRow == null || colAndRow.length < 2) return false;
        int tapCol = Math.max(0, Math.min(em.mColumns - 1, colAndRow[0]));
        int tapRow = Math.max(0, Math.min(em.mRows - 2, colAndRow[1]));
        int dRow = tapRow - curRow;
        int dCol = tapCol - curCol;
        if (dRow == 0 && dCol == 0) return false;
        if (Math.abs(dRow) + Math.abs(dCol) > MAX_ALT_TAP_STEPS) return false;
        int vKey = dRow < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
        for (int i = 0; i < Math.abs(dRow); i++) view.handleKeyCode(vKey, 0);
        int hKey = dCol < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
        for (int i = 0; i < Math.abs(dCol); i++) view.handleKeyCode(hKey, 0);
        return true;
    }

    // ---- Termux TextSelectionCursorController reflection bridge ----

    private Object getSelectionController() {
        try {
            if (!selReflectInit) {
                selReflectInit = true;
                fSelController = TerminalView.class.getDeclaredField("mTextSelectionCursorController");
                fSelController.setAccessible(true);
            }
            if (fSelController == null) return null;
            Object ctrl = fSelController.get(view);
            if (ctrl != null && mSelGetSelectors == null) {
                Class<?> cc = ctrl.getClass();
                mSelGetSelectors = cc.getDeclaredMethod("getSelectors", int[].class);
                mSelGetSelectors.setAccessible(true);
                fSelStartHandle = cc.getDeclaredField("mStartHandle");
                fSelStartHandle.setAccessible(true);
                fSelEndHandle = cc.getDeclaredField("mEndHandle");
                fSelEndHandle.setAccessible(true);
                fSelShowStartTime = cc.getDeclaredField("mShowStartTime");
                fSelShowStartTime.setAccessible(true);
                fSelX1 = cc.getDeclaredField("mSelX1");
                fSelX1.setAccessible(true);
                fSelX2 = cc.getDeclaredField("mSelX2");
                fSelX2.setAccessible(true);
                fSelY1 = cc.getDeclaredField("mSelY1");
                fSelY1.setAccessible(true);
                fSelY2 = cc.getDeclaredField("mSelY2");
                fSelY2.setAccessible(true);
                Object startH = fSelStartHandle.get(ctrl);
                if (startH != null) {
                    Class<?> hc = startH.getClass();
                    fHandlePopup = hc.getDeclaredField("mHandle");
                    fHandlePopup.setAccessible(true);
                    fHandlePointX = hc.getDeclaredField("mPointX");
                    fHandlePointX.setAccessible(true);
                    fHandlePointY = hc.getDeclaredField("mPointY");
                    fHandlePointY.setAccessible(true);
                    fHandleDragging = hc.getDeclaredField("mIsDragging");
                    fHandleDragging.setAccessible(true);
                    mHandleShow = hc.getDeclaredMethod("show");
                    mHandleShow.setAccessible(true);
                    mHandleHide = hc.getDeclaredMethod("hide");
                    mHandleHide.setAccessible(true);
                }
            }
            return ctrl;
        } catch (Throwable t) {
            return null;
        }
    }

    private void readSelectionSelectors(int[] out) {
        out[0] = out[1] = out[2] = out[3] = -1;
        if (!view.isSelectingText()) return;
        Object ctrl = getSelectionController();
        if (ctrl == null || mSelGetSelectors == null) return;
        try {
            mSelGetSelectors.invoke(ctrl, (Object) out);
        } catch (Throwable ignored) {
        }
    }

    private void forceStopTextSelection() {
        Object ctrl = getSelectionController();
        if (ctrl != null && fSelShowStartTime != null) {
            try {
                fSelShowStartTime.setLong(ctrl, 0L);
            } catch (Throwable ignored) {
            }
        }
        view.stopTextSelectionMode();
        lastSelCursorRow = -1;
        lastSelCursorCol = -1;
    }

    private void hookSelectionHandles() {
        if (selHandlesHooked) return;
        Object ctrl = getSelectionController();
        if (ctrl == null || fSelStartHandle == null || fSelEndHandle == null) return;
        try {
            View startH = (View) fSelStartHandle.get(ctrl);
            View endH = (View) fSelEndHandle.get(ctrl);
            if (startH != null) attachHandleTouchListener(startH, true);
            if (endH != null) attachHandleTouchListener(endH, false);
            selHandlesHooked = (startH != null && endH != null);
        } catch (Throwable ignored) {
        }
    }

    private void attachHandleTouchListener(View handleView, boolean isStart) {
        handleView.setOnTouchListener((v, ev) -> {
            int prevTopRow = view.getTopRow();
            boolean handled = v.onTouchEvent(ev);
            TerminalEmulator em = view.mEmulator;
            if (em != null && !em.isAlternateBufferActive()) {
                int newTopRow = view.getTopRow();
                if (newTopRow != prevTopRow) {
                    int linePx = lineSpacing();
                    scrollY = newTopRow * (float) linePx;
                    savedLinesFromBottom = -scrollY / linePx;
                    followBottom = newTopRow == 0;
                    notifyScrollListener();
                }
            }
            if (em != null && em.isMouseTrackingActive()) {
                syncMouseCursorToSelectionHandle(isStart);
            }
            syncCurrentSelectionHandles();
            invalidate();
            return handled;
        });
    }

    private void syncMouseCursorToSelectionHandle(boolean isStart) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || !em.isMouseTrackingActive() || !view.isSelectingText()) return;
        readSelectionSelectors(selCoords);
        int row = isStart ? selCoords[0] : selCoords[1];
        int col = isStart ? selCoords[2] : selCoords[3];
        if (row < 0 || col < 0) return;
        int col1 = Math.max(1, Math.min(em.mColumns, col + 1));
        int row1 = Math.max(1, Math.min(em.mRows, row + 1));
        if (row1 != lastSelCursorRow || col1 != lastSelCursorCol) {
            lastSelCursorRow = row1;
            lastSelCursorCol = col1;
            em.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, col1, row1, true);
            em.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, col1, row1, false);
        }
    }

    private void syncCurrentSelectionHandles() {
        if (!view.isSelectingText()) return;
        TerminalEmulator em = view.mEmulator;
        if (em == null) return;
        if (!em.isAlternateBufferActive() && view.getTopRow() < 0) {
            syncSelectionHandles(currentShiftY(), cachedTopOffset, getHeight());
        }
    }

    private void syncSelectionHandles(float shiftY, float minVisY, float maxVisY) {
        if (!view.isSelectingText()) return;
        hookSelectionHandles();
        Object ctrl = getSelectionController();
        if (ctrl == null || fSelStartHandle == null || fSelEndHandle == null || fHandlePopup == null) return;
        try {
            int x1 = fSelX1.getInt(ctrl);
            int x2 = fSelX2.getInt(ctrl);
            int y1 = fSelY1.getInt(ctrl);
            int y2 = fSelY2.getInt(ctrl);
            view.getLocationInWindow(viewWinLoc);
            syncOneHandle((View) fSelStartHandle.get(ctrl), x1, y1, shiftY, minVisY, maxVisY);
            syncOneHandle((View) fSelEndHandle.get(ctrl), x2 + 1, y2, shiftY, minVisY, maxVisY);
        } catch (Throwable ignored) {
        }
    }

    private void syncOneHandle(View handle, int col, int row, float shiftY, float minVisY, float maxVisY) throws Exception {
        if (handle == null) return;
        int logicalY = view.getPointY(row + 1);
        fHandlePointY.setInt(handle, logicalY);
        int pointX = fHandlePointX.getInt(handle);
        boolean dragging = fHandleDragging.getBoolean(handle);
        float visualY = logicalY + shiftY;
        boolean visible = dragging || (visualY >= minVisY - 4f && visualY <= maxVisY + 4f);
        PopupWindow popup = (PopupWindow) fHandlePopup.get(handle);
        if (visible) {
            int wx = viewWinLoc[0] + pointX;
            int wy = viewWinLoc[1] + Math.round(visualY);
            if (popup == null || !popup.isShowing()) {
                fHandlePointY.setInt(handle, Math.round(visualY));
                mHandleShow.invoke(handle);
                fHandlePointY.setInt(handle, logicalY);
                popup = (PopupWindow) fHandlePopup.get(handle);
            }
            if (popup != null && popup.isShowing()) {
                popup.update(wx, wy, -1, -1);
            }
        } else if (popup != null && popup.isShowing()) {
            mHandleHide.invoke(handle);
        }
    }

    void refreshThemeColors() {
        scrollBarColor = Ui.color(getContext(), R.color.text3);
        view.invalidate();
        invalidate();
    }

    /** Updates font size on TerminalView and caches the exact top baseline offset used by TerminalRenderer. */
    void setTextSizePx(int textSizePx) {
        cancelScrollAnim();
        metricPaint.setTypeface(Typeface.MONOSPACE);
        metricPaint.setAntiAlias(true);
        metricPaint.setTextSize(textSizePx);
        int spacing = (int) Math.ceil(metricPaint.getFontSpacing());
        int ascent = (int) Math.ceil(metricPaint.ascent());
        cachedTopOffset = Math.max(0, spacing + ascent);
        view.setTextSize(textSizePx);
        TerminalEmulator em = view.mEmulator;
        if (em != null) {
            lastKnownRows = em.mRows;
            lastKnownCols = em.mColumns;
            if (!em.isAlternateBufferActive() && !followBottom && savedLinesFromBottom > 0.25f) {
                setScrollYPx(-savedLinesFromBottom * lineSpacing(), false);
            } else {
                followBottom = true;
                scrollY = 0f;
                savedLinesFromBottom = 0f;
                applyTopRow(0, true);
                notifyScrollListener();
            }
        } else {
            view.invalidate();
        }
        invalidate();
    }

    /** Called by TerminalActivity on session output instead of calling view.onScreenUpdated() bare. */
    void onSessionTextChanged() {
        TerminalEmulator em = view.mEmulator;
        if (em == null) {
            view.onScreenUpdated();
            return;
        }
        int scrolledOut = em.getScrollCounter();
        if (em.isAlternateBufferActive() && scrolledOut > 0) {
            // Alternate buffer has 0 transcript rows; clear scrollCounter before onScreenUpdated()
            // so Termux does not auto-cancel active text selection when Vim scrolls.
            em.clearScrollCounter();
            scrolledOut = 0;
        }
        view.onScreenUpdated();
        if (em.isAlternateBufferActive()) {
            // Keep altFlinging alive across Vim redraws; only reset main-buffer scroll state.
            if (flinging) {
                flinging = false;
                animatingToBottom = false;
                flingExtraOffset = 0f;
                scroller.forceFinished(true);
                removeCallbacks(flingTick);
            }
            followBottom = true;
            scrollY = 0f;
            savedLinesFromBottom = 0f;
            applyTopRow(0, false);
            notifyScrollListener();
            invalidate();
            return;
        }
        if (animatingToBottom) {
            setScrollYPx(scrollY, false);
            return;
        }
        if (!followBottom) {
            float deltaPx = -scrolledOut * (float) lineSpacing();
            if (flinging) flingExtraOffset += deltaPx;
            setScrollYPx(scrollY + deltaPx, false);
        } else {
            scrollY = 0f;
            savedLinesFromBottom = 0f;
            applyTopRow(0, false);
            notifyScrollListener();
        }
        invalidate();
    }

    private void finishFollowBottom() {
        flinging = false;
        animatingToBottom = false;
        flingExtraOffset = 0f;
        scroller.forceFinished(true);
        removeCallbacks(flingTick);
        followBottom = true;
        scrollY = 0f;
        savedLinesFromBottom = 0f;
        applyTopRow(0, false);
        notifyScrollListener();
        invalidate();
        lastScrollAt = SystemClock.uptimeMillis();
        postOnAnimation(fadeTick);
    }

    void resetToBottom() {
        flinging = false;
        animatingToBottom = false;
        flingExtraOffset = 0f;
        scroller.forceFinished(true);
        removeCallbacks(flingTick);
        followBottom = true;
        scrollY = 0f;
        savedLinesFromBottom = 0f;
        applyTopRow(0, true);
        notifyScrollListener();
        invalidate();
    }

    void scrollToBottom(boolean animate) {
        if (!animate || Math.abs(scrollY) < 1f) {
            resetToBottom();
            return;
        }
        scroller.forceFinished(true);
        flingExtraOffset = 0f;
        int start = Math.round(scrollY);
        scroller.startScroll(0, start, 0, -start, 220);
        animatingToBottom = true;
        flinging = true;
        removeCallbacks(flingTick);
        postOnAnimation(flingTick);
    }

    void pageBy(float screenFraction) {
        TerminalEmulator em = view.mEmulator;
        if (em == null) return;
        if (em.isAlternateBufferActive()) {
            view.handleKeyCode(screenFraction < 0 ? KeyEvent.KEYCODE_PAGE_UP : KeyEvent.KEYCODE_PAGE_DOWN, 0);
            return;
        }
        int maxPx = maxScrollPx();
        if (maxPx <= 0) return;
        float deltaPx = screenFraction * Math.max(lineSpacing(), getHeight());
        float base = flinging && !scroller.isFinished() ? scroller.getFinalY() + flingExtraOffset : scrollY;
        float target = Math.max(-maxPx, Math.min(0f, base + deltaPx));
        if (screenFraction > 0f && target >= -lineSpacing() * 0.5f) target = 0f;
        int start = Math.round(scrollY);
        int dy = Math.round(target - start);
        if (dy == 0) {
            if (target == 0f) resetToBottom();
            return;
        }
        scroller.forceFinished(true);
        flingExtraOffset = 0f;
        animatingToBottom = target == 0f;
        if (!animatingToBottom) followBottom = false;
        scroller.startScroll(0, start, 0, dy, 220);
        flinging = true;
        removeCallbacks(flingTick);
        postOnAnimation(flingTick);
    }

    boolean isScrolledUp() {
        return !followBottom;
    }

    /**
     * Moves the shell cursor horizontally to the tapped character when tapping within the current
     * wrapped logical command line on the main screen buffer.
     */
    private boolean tryMoveCursorToTap(MotionEvent e) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.mRenderer == null) return false;
        if (!followBottom || view.getTopRow() != 0 || Math.abs(scrollY) >= 1f) return false;
        if (em.isAlternateBufferActive() || em.isMouseTrackingActive() || !em.isCursorEnabled()) return false;

        int[] colAndRow = view.getColumnAndRow(e, false);
        if (colAndRow == null || colAndRow.length < 2) return false;
        int tapCol = Math.max(0, colAndRow[0]);
        int tapRow = colAndRow[1];
        if (tapRow < 0 || tapRow >= em.mRows) return false;

        int delta = computeTapCursorDelta(
                em.getScreen(), em.mRows, em.mColumns,
                em.getCursorRow(), em.getCursorCol(),
                tapRow, tapCol);
        if (delta == 0) return false;

        int keyCode = delta < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
        int steps = Math.min(MAX_TAP_CURSOR_STEPS, Math.abs(delta));
        for (int i = 0; i < steps; i++) {
            view.handleKeyCode(keyCode, 0);
        }
        return true;
    }

    /**
     * Computes signed horizontal cursor steps (negative = LEFT, positive = RIGHT) from
     * {@code (cursorRow, cursorCol)} to {@code (tapRow, tapCol)} across a wrapped logical line,
     * accounting for wide CJK glyphs and wide-char wrap padding cells.
     */
    static int computeTapCursorDelta(TerminalBuffer screen, int rows, int cols,
                                     int cursorRow, int cursorCol,
                                     int tapRow, int tapCol) {
        if (screen == null || rows <= 0 || cols <= 0) return 0;
        if (cursorRow < 0 || cursorRow >= rows || tapRow < 0 || tapRow >= rows) return 0;
        int clampedTapCol = Math.max(0, tapCol);
        int clampedCursorCol = Math.max(0, Math.min(cols, cursorCol));

        int startRow = cursorRow;
        while (startRow > 0 && isLineWrapped(screen, startRow - 1)) {
            startRow--;
        }
        int endRow = cursorRow;
        while (endRow < rows - 1 && isLineWrapped(screen, endRow)) {
            endRow++;
        }
        if (tapRow < startRow || tapRow > endRow) return 0;

        TerminalRow lastLine = rowAt(screen, endRow);
        int endRowLimitCol = Math.max(
                lastNonSpaceEndCol(lastLine, cols),
                cursorRow == endRow ? clampedCursorCol : 0);

        int idx = 0;
        int cursorIdx = -1;
        int targetIdx = -1;

        for (int r = startRow; r <= endRow; r++) {
            boolean wrapped = r < endRow;
            TerminalRow line = (r == endRow) ? lastLine : rowAt(screen, r);
            int rowColLimit = wrapped ? cols : endRowLimitCol;
            boolean dropLastPaddingSpace = wrapped && firstCellWidth(rowAt(screen, r + 1)) == 2;

            char[] text = line.mText;
            int used = line.getSpaceUsed();
            int col = 0;
            int i = 0;
            while (i < used && col < rowColLimit) {
                int cp = Character.codePointAt(text, i, used);
                i += Character.charCount(cp);
                int w = WcWidth.width(cp);
                if (w <= 0) continue;

                if (dropLastPaddingSpace && col == cols - 1 && w == 1 && cp == ' ') {
                    if (r == cursorRow && cursorIdx < 0 && clampedCursorCol >= col) cursorIdx = idx;
                    if (r == tapRow && targetIdx < 0 && clampedTapCol >= col) targetIdx = idx;
                    break;
                }

                if (r == cursorRow && cursorIdx < 0 && clampedCursorCol >= col && clampedCursorCol < col + w) {
                    cursorIdx = idx;
                }
                if (r == tapRow && targetIdx < 0 && clampedTapCol >= col && clampedTapCol < col + w) {
                    targetIdx = idx;
                }
                idx++;
                col += w;
            }

            if (r == cursorRow && cursorIdx < 0) cursorIdx = idx;
            if (r == tapRow && targetIdx < 0) targetIdx = idx;
        }

        if (cursorIdx < 0 || targetIdx < 0) return 0;
        return targetIdx - cursorIdx;
    }

    private static TerminalRow rowAt(TerminalBuffer screen, int externalRow) {
        return screen.allocateFullLineIfNecessary(screen.externalToInternalRow(externalRow));
    }

    private static boolean isLineWrapped(TerminalBuffer screen, int externalRow) {
        rowAt(screen, externalRow);
        return screen.getLineWrap(externalRow);
    }

    private static int firstCellWidth(TerminalRow row) {
        char[] text = row.mText;
        int used = row.getSpaceUsed();
        int i = 0;
        while (i < used) {
            int cp = Character.codePointAt(text, i, used);
            i += Character.charCount(cp);
            int w = WcWidth.width(cp);
            if (w > 0) return w;
        }
        return 0;
    }

    private static int lastNonSpaceEndCol(TerminalRow row, int cols) {
        char[] text = row.mText;
        int used = row.getSpaceUsed();
        int col = 0;
        int endCol = 0;
        int i = 0;
        while (i < used && col < cols) {
            int cp = Character.codePointAt(text, i, used);
            i += Character.charCount(cp);
            int w = WcWidth.width(cp);
            if (w <= 0) continue;
            if (cp != ' ') endCol = Math.min(cols, col + w);
            col += w;
        }
        return endCol;
    }

    private void onViewLayout() {
        TerminalEmulator em = view.mEmulator;
        if (em == null) return;
        if (em.mRows == lastKnownRows && em.mColumns == lastKnownCols) return;
        boolean colsChanged = em.mColumns != lastKnownCols;
        if (!em.isAlternateBufferActive() || colsChanged) {
            cancelScrollAnim();
        }
        lastKnownRows = em.mRows;
        lastKnownCols = em.mColumns;
        if (em.isAlternateBufferActive() || followBottom || savedLinesFromBottom <= 0.25f) {
            followBottom = true;
            scrollY = 0f;
            savedLinesFromBottom = 0f;
            applyTopRow(0, true);
        } else {
            setScrollYPx(-savedLinesFromBottom * lineSpacing(), false);
        }
        notifyScrollListener();
        invalidate();
    }

    private void handleAlternateScroll(float distanceY) {
        TerminalEmulator em = view.mEmulator;
        if (em == null) return;
        boolean mouseMode = em.isMouseTrackingActive();
        float stepPx = mouseMode ? (lineSpacing() * MOUSE_WHEEL_LINE_SCALE) : (float) lineSpacing();
        altScrollRemainder += distanceY;
        int steps = (int) (altScrollRemainder / stepPx);
        if (steps == 0) return;
        altScrollRemainder -= steps * stepPx;
        int clamped = Math.max(-MAX_ALT_STEP_LINES, Math.min(MAX_ALT_STEP_LINES, steps));
        int count = Math.abs(clamped);
        if (mouseMode) {
            int col = Math.max(1, Math.min(em.mColumns, mouseScrollCol));
            int row = Math.max(1, Math.min(em.mRows, mouseScrollRow));
            int button = clamped < 0
                    ? TerminalEmulator.MOUSE_WHEELUP_BUTTON
                    : TerminalEmulator.MOUSE_WHEELDOWN_BUTTON;
            for (int i = 0; i < count; i++) {
                em.sendMouseEvent(button, col, row, true);
            }
        } else {
            int key = clamped < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
            for (int i = 0; i < count; i++) {
                view.handleKeyCode(key, 0);
            }
        }
    }

    private void applyTopRow(int topRow, boolean forceInvalidate) {
        int prev = view.getTopRow();
        view.setTopRow(topRow);
        if (forceInvalidate || prev != topRow) {
            view.invalidate();
        }
    }

    private void setScrollYPx(float targetY, boolean showBar) {
        int linePx = lineSpacing();
        int maxPx = maxScrollPx();
        if (maxPx <= 0) {
            followBottom = true;
        }
        float clamped = Math.max(-maxPx, Math.min(0f, targetY));
        if (clamped > -0.25f) clamped = 0f;
        scrollY = clamped;
        savedLinesFromBottom = -scrollY / linePx;

        int maxRows = activeTranscriptRows();
        int rawRow = (int) Math.floor(clamped / (double) linePx);
        int topRow = clamped == 0f ? 0 : Math.max(-maxRows, Math.min(0, rawRow));
        applyTopRow(topRow, false);
        if (showBar && maxPx > 0) {
            scrollBarAlpha = 1f;
            lastScrollAt = SystemClock.uptimeMillis();
            removeCallbacks(fadeTick);
            if (!touching && !flinging) postDelayed(fadeTick, SCROLLBAR_HOLD_MS);
        }
        notifyScrollListener();
        invalidate();
    }

    private void notifyScrollListener() {
        int linePx = lineSpacing();
        boolean up = !followBottom && !animatingToBottom && scrollY < -linePx * 0.35f;
        int lines = Math.max(0, Math.round(-scrollY / linePx));
        if (up != lastReportedUp || (up && lines != lastReportedLines)) {
            lastReportedUp = up;
            lastReportedLines = lines;
            listener.onScrollStateChanged(up, lines);
        }
    }

    private int lineSpacing() {
        return view.mRenderer != null ? Math.max(1, view.mRenderer.getFontLineSpacing()) : 1;
    }

    private int activeTranscriptRows() {
        TerminalEmulator em = view.mEmulator;
        return em == null ? 0 : em.getScreen().getActiveTranscriptRows();
    }

    private int maxScrollPx() {
        return activeTranscriptRows() * lineSpacing();
    }

    private float currentShiftY() {
        TerminalEmulator em = view.mEmulator;
        if (em == null || em.isAlternateBufferActive()) return 0f;
        int topRow = view.getTopRow();
        if (topRow >= 0) return 0f;
        int linePx = lineSpacing();
        float shift = topRow * (float) linePx - scrollY;
        return shift > -0.01f ? 0f : Math.max(-(linePx - 0.01f), shift);
    }

    @Override protected void onDetachedFromWindow() {
        cancelScrollAnim();
        touching = false;
        removeCallbacks(fadeTick);
        super.onDetachedFromWindow();
    }

    @Override public void onDescendantInvalidated(View child, View target) {
        super.onDescendantInvalidated(child, target);
        if (view.getTopRow() < 0 || scrollBarAlpha > 0.01f || view.isSelectingText()) {
            invalidate();
        }
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        TerminalEmulator em = view.mEmulator;
        int topRow = view.getTopRow();
        boolean customScrollRender = em != null
                && view.mRenderer != null
                && !em.isAlternateBufferActive()
                && topRow < 0;
        if (!customScrollRender) {
            super.dispatchDraw(canvas);
        } else {
            float shiftY = currentShiftY();
            int linePx = lineSpacing();
            float seamY = em.mRows * (float) linePx + cachedTopOffset + shiftY;
            readSelectionSelectors(selCoords);
            int save = canvas.save();
            // Clip top at cachedTopOffset to match TerminalRenderer's resting top margin without popping at scrollY == 0.
            canvas.clipRect(0f, cachedTopOffset, getWidth(), Math.min(getHeight(), seamY));
            canvas.translate(0f, shiftY);
            view.mRenderer.render(em, canvas, topRow, selCoords[0], selCoords[1], selCoords[2], selCoords[3]);
            canvas.restoreToCount(save);

            if (seamY < getHeight()) {
                int needed = Math.max(1, (int) Math.ceil((getHeight() - seamY) / (double) linePx));
                int rowsBelow = Math.min(Math.min(needed, -topRow), em.mRows);
                if (rowsBelow > 0) {
                    int save2 = canvas.save();
                    canvas.clipRect(0f, Math.max(cachedTopOffset, seamY), getWidth(), getHeight());
                    canvas.translate(0f, shiftY + rowsBelow * (float) linePx);
                    view.mRenderer.render(em, canvas, topRow + rowsBelow, selCoords[0], selCoords[1], selCoords[2], selCoords[3]);
                    canvas.restoreToCount(save2);
                }
            }
            if (view.isSelectingText()) {
                syncSelectionHandles(shiftY, cachedTopOffset, getHeight());
            }
        }
        drawScrollBar(canvas);
    }

    private void drawScrollBar(Canvas canvas) {
        if (scrollBarAlpha <= 0.01f) return;
        int maxPx = maxScrollPx();
        int h = getHeight();
        if (maxPx <= 0 || h <= 0) return;
        float totalPx = h + maxPx;
        float thumbH = Math.max(scrollBarMinHeight, h * (h / totalPx));
        float progress = 1f + scrollY / maxPx;
        float top = Math.max(scrollBarMargin, Math.min(h - thumbH - scrollBarMargin, progress * (h - thumbH - scrollBarMargin * 2) + scrollBarMargin));
        float right = getWidth() - scrollBarMargin;
        float left = right - scrollBarWidth;
        int alpha = Math.round(145 * scrollBarAlpha);
        scrollBarPaint.setColor((scrollBarColor & 0x00FFFFFF) | (alpha << 24));
        scrollBarRect.set(left, top, right, top + thumbH);
        float r = scrollBarWidth * 0.5f;
        canvas.drawRoundRect(scrollBarRect, r, r, scrollBarPaint);
    }
}
