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
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.OverScroller;
import android.widget.PopupWindow;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;
import com.termux.view.TerminalView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Wraps {@link TerminalView} to provide true 120Hz VSync-synced sub-pixel smooth scrolling on BOTH
 * the main scrollback buffer and alternate-screen / mouse-tracking apps (stock Vim in Normal,
 * Insert, and Visual modes, less, man, htop, tmux) with zero custom Vim binary patches, instant
 * touch interruption of flings, accurate tap-to-cursor, pinch-to-zoom, and a Material scrollbar.
 */
final class TerminalHost extends FrameLayout {
    interface Listener {
        void onTap();
        void onScaleStep(int delta);
        void onScrollStateChanged(boolean scrolledUp, int linesFromBottom);
    }

    /** Result of comparing consecutive alternate-screen snapshots to detect scroll shift & viewport bounds. */
    static final class AltScrollMatch {
        final int shift;
        final int regionTop;
        final int regionBot;

        AltScrollMatch(int shift, int regionTop, int regionBot) {
            this.shift = shift;
            this.regionTop = regionTop;
            this.regionBot = regionBot;
        }
    }

    private static final int MAX_ALT_STEP_LINES = 16;
    private static final int MAX_ALT_DETECT_SHIFT = 16;
    private static final int MAX_ALT_OVERFLOW_ROWS = 16;
    private static final int MAX_TAP_CURSOR_STEPS = 512;
    private static final int MAX_ALT_TAP_STEPS = 120;
    static final long DEFAULT_STYLE =
            (((long) (TextStyle.COLOR_INDEX_FOREGROUND & 0x1FF)) << 40)
            | (((long) (TextStyle.COLOR_INDEX_BACKGROUND & 0x1FF)) << 16);
    private static final long ALT_INFLIGHT_TIMEOUT_MS = 120L;
    private static final long ALT_SETTLE_DURATION_MS = 110L;
    private static final long SCROLLBAR_HOLD_MS = 900L;
    private static final long SCROLLBAR_FADE_MS = 260L;

    final TerminalView view;
    private final Listener listener;
    private final OverScroller scroller;
    private final GestureDetector gestureDetector;
    private final ScaleGestureDetector scaleDetector;
    private final DecelerateInterpolator settleInterpolator = new DecelerateInterpolator(2.0f);
    private final Paint metricPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrollBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF scrollBarRect = new RectF();

    /** Sub-pixel vertical offset <= 0 (0 = pinned to bottom, negative = scrolled up into history). */
    private float scrollY;
    private float savedLinesFromBottom;
    private float flingExtraOffset;
    private float scaleAccum = 1f;
    private boolean followBottom = true;
    private boolean animatingToBottom;
    private boolean lastDragDown;
    private boolean ignoreUntilUp;
    private boolean scaling;
    private boolean multiTouch;
    private boolean flinging;
    private boolean altFlinging;
    private boolean altSettling;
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

    // 120Hz sub-pixel smooth scroll state for alternate-buffer / mouse-tracking apps (pure RAM, zero Vim patches).
    private float altShiftY;
    private float altSettleStartY;
    private float altSettleTargetY;
    private int altSettleFinishSteps;
    private long altSettleStartMs;
    private int altInFlightSteps;
    private int altLastSentSteps;
    private int altRowsPerClick = 1;
    private long altInFlightSentAt;
    private int altLastDir; // +1 = scrolling down into file, -1 = scrolling up
    private boolean altHitTop;
    private boolean altHitBottom;
    private int altRegionTop;
    private int altRegionBot;
    private boolean altRegionValid;
    private TerminalRow[] altPrevRows;
    private int altPrevRowCount;
    private int altPrevCols;
    private final TerminalRow[] altTopBuf = new TerminalRow[MAX_ALT_OVERFLOW_ROWS];
    private int altTopCount;
    private final TerminalRow[] altBotBuf = new TerminalRow[MAX_ALT_OVERFLOW_ROWS];
    private int altBotCount;
    private TerminalBuffer altCompositeBuf;
    private TerminalBuffer altPinnedBuf;
    private TerminalRow altEmptyRow;
    private int altCompositeRows;
    private int altCompositeCols;

    // Reflection bridge into TerminalEmulator & TerminalBuffer for zero-copy single-pass hardware rendering.
    private boolean emReflectInit;
    private Field fEmScreen;
    private Field fEmCursorRow;
    private Field fBufLines;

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
                if (dy > 0f && altHitBottom && altShiftY <= 0.25f) {
                    altShiftY = 0f;
                    cancelAltFling();
                    clearAltOverflow();
                    invalidate();
                    return;
                }
                if (dy < 0f && altHitTop && altShiftY >= -0.25f) {
                    altShiftY = 0f;
                    cancelAltFling();
                    clearAltOverflow();
                    invalidate();
                    return;
                }
                advanceAltSmoothScroll(dy);
                if (!scroller.isFinished() && altFlinging) {
                    postOnAnimation(this);
                    return;
                }
            }
            altFlinging = false;
            startAltSettle();
        }
    };

    private final Runnable altSettleTick = new Runnable() {
        @Override public void run() {
            if (!altSettling) return;
            TerminalEmulator em = view.mEmulator;
            if (em == null || !isAltOrMouseMode(em)) {
                cancelAltSettle();
                clearAltOverflow();
                return;
            }
            long elapsed = SystemClock.uptimeMillis() - altSettleStartMs;
            float t = Math.min(1f, elapsed / (float) ALT_SETTLE_DURATION_MS);
            float eased = settleInterpolator.getInterpolation(t);
            altShiftY = altSettleStartY + (altSettleTargetY - altSettleStartY) * eased;
            if (t >= 1f || Math.abs(altSettleTargetY - altShiftY) < 0.35f) {
                altSettling = false;
                int finishSteps = altSettleFinishSteps;
                altSettleFinishSteps = 0;
                if (finishSteps != 0) {
                    // Screen is now aligned 1:1 on the target integer row via overflow buffer;
                    // send the exact step so live Vim catches up with zero visible jump.
                    altShiftY = altSettleTargetY;
                    sendAltScrollSteps(finishSteps);
                    altInFlightSteps += finishSteps;
                    altLastSentSteps = finishSteps;
                    altInFlightSentAt = SystemClock.uptimeMillis();
                    invalidate();
                    return;
                }
                altShiftY = 0f;
                clearAltOverflow();
                invalidate();
                return;
            }
            invalidate();
            postOnAnimation(this);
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
                    if (isAltOrMouseModeSafe() && Math.abs(altShiftY) >= 0.5f) {
                        startAltSettle();
                    }
                    return true;
                }
                if (view.isSelectingText()) {
                    forceStopTextSelection();
                    invalidate();
                } else {
                    view.requestFocus();
                    TerminalEmulator em = view.mEmulator;
                    if (em != null && em.isMouseTrackingActive()) {
                        snapAltToRestBeforeTap();
                        if (tryMouseTap(e)) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        }
                    } else if (em != null && em.isAlternateBufferActive()) {
                        snapAltToRestBeforeTap();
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
                if (isAltOrMouseMode(em)) {
                    snapAltToRestBeforeTap();
                }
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
                    advanceAltSmoothScroll(distanceY);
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
                    cancelAltSettle();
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

    private boolean isAltOrMouseModeSafe() {
        TerminalEmulator em = view.mEmulator;
        return em != null && isAltOrMouseMode(em);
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
            cancelAltSettle();
            animatingToBottom = false;
            lastDragDown = false;
            flingExtraOffset = 0f;
            altHitTop = false;
            altHitBottom = false;
            scroller.forceFinished(true);
            removeCallbacks(flingTick);
            removeCallbacks(altFlingTick);
            removeCallbacks(fadeTick);
            scaling = false;
            multiTouch = false;
            scaleAccum = 1f;
            if (isAltOrMouseMode(em)) {
                ensureAltPrevSnapshot(em);
            }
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
            if (isAltOrMouseMode(em) && !altFlinging && !altSettling && Math.abs(altShiftY) >= 0.5f) {
                startAltSettle();
            }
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
        cancelAltSettle();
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

    private void cancelAltSettle() {
        altSettling = false;
        altSettleFinishSteps = 0;
        removeCallbacks(altSettleTick);
    }

    private void clearAltOverflow() {
        altTopCount = 0;
        altBotCount = 0;
        altInFlightSteps = 0;
        altLastSentSteps = 0;
    }

    private void resetAltSmoothState() {
        cancelAltFling();
        cancelAltSettle();
        altShiftY = 0f;
        altLastDir = 0;
        altRowsPerClick = 1;
        altHitTop = false;
        altHitBottom = false;
        altRegionValid = false;
        altPrevRowCount = 0;
        altPrevCols = 0;
        clearAltOverflow();
    }

    private void snapAltToRestBeforeTap() {
        cancelAltSettle();
        if (Math.abs(altShiftY) < 0.5f) {
            altShiftY = 0f;
            clearAltOverflow();
            return;
        }
        int linePx = lineSpacing();
        float drawShift = currentAltDrawShiftY();
        if (altRowsPerClick == 1) {
            int rewindRows = Math.round(drawShift / (float) linePx);
            if (rewindRows != 0) {
                sendAltScrollSteps(-rewindRows);
            }
        }
        altShiftY = 0f;
        clearAltOverflow();
        invalidate();
    }

    /**
     * Smoothly and monotonically settles any sub-row offset onto the nearest integer row when the
     * user releases or a fling finishes. Never rewinds mid-animation (zero bounce); if snapping to
     * an adjacent overflow row, sends the finishing step only after the ease reaches that row.
     */
    private void startAltSettle() {
        float drawShift = currentAltDrawShiftY();
        if (Math.abs(drawShift) < 0.5f) {
            altShiftY = 0f;
            clearAltOverflow();
            invalidate();
            return;
        }
        int linePx = lineSpacing();
        int targetRows = 0;
        if (altRowsPerClick == 1) {
            int nearest = Math.round(drawShift / (float) linePx);
            // Only snap to an adjacent overflow row if we actually have that row buffered.
            if (nearest > 0 && nearest <= altTopCount) {
                targetRows = nearest;
            } else if (nearest < 0 && -nearest <= altBotCount) {
                targetRows = nearest;
            }
        }
        altShiftY = drawShift;
        altSettleStartY = drawShift;
        altSettleTargetY = targetRows * (float) linePx;
        altSettleFinishSteps = -targetRows;
        altSettleStartMs = SystemClock.uptimeMillis();
        altSettling = true;
        removeCallbacks(altSettleTick);
        postOnAnimation(altSettleTick);
    }

    private void advanceAltSmoothScroll(float distanceY) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || Math.abs(distanceY) < 0.001f) return;
        cancelAltSettle();
        ensureAltPrevSnapshot(em);
        if (distanceY > 0f) {
            altLastDir = 1;
            altHitTop = false;
        } else {
            altLastDir = -1;
            altHitBottom = false;
        }
        altShiftY -= distanceY;
        clampAltShiftY();
        pumpAltSmoothSteps();
        invalidate();
    }

    private void clampAltShiftY() {
        int linePx = lineSpacing();
        float maxUp = (MAX_ALT_OVERFLOW_ROWS + 4) * (float) linePx;
        if (altHitTop && altShiftY > altTopCount * (float) linePx) {
            altShiftY = altTopCount * (float) linePx;
        }
        if (altHitBottom && altShiftY < -altBotCount * (float) linePx) {
            altShiftY = -altBotCount * (float) linePx;
        }
        altShiftY = Math.max(-maxUp, Math.min(maxUp, altShiftY));
    }

    private void pumpAltSmoothSteps() {
        int linePx = lineSpacing();
        long now = SystemClock.uptimeMillis();
        if (altInFlightSteps != 0 && now - altInFlightSentAt > ALT_INFLIGHT_TIMEOUT_MS) {
            // Timed out with no screen shift: likely at BOF or EOF.
            if (altInFlightSteps > 0) altHitBottom = true;
            else altHitTop = true;
            altInFlightSteps = 0;
            altLastSentSteps = 0;
            clampAltShiftY();
        }
        int rpc = Math.max(1, altRowsPerClick);
        float predicted = altShiftY + altInFlightSteps * rpc * (float) linePx;
        // Zero-overshoot just-in-time pre-advance: send the exact minimum clicks needed whenever
        // predicted shift crosses 0 so live Vim is at most 1 click ahead of the finger.
        if (predicted < -0.5f && !altHitBottom) {
            int needRows = (int) Math.ceil(-predicted / (double) linePx);
            int clicks = Math.max(1, Math.min(MAX_ALT_STEP_LINES, (needRows + rpc - 1) / rpc));
            sendAltScrollSteps(clicks);
            altInFlightSteps += clicks;
            altLastSentSteps = clicks;
            altInFlightSentAt = now;
        } else if (predicted > 0.5f && !altHitTop) {
            int needRows = (int) Math.ceil(predicted / (double) linePx);
            int clicks = Math.max(1, Math.min(MAX_ALT_STEP_LINES, (needRows + rpc - 1) / rpc));
            sendAltScrollSteps(-clicks);
            altInFlightSteps -= clicks;
            altLastSentSteps = -clicks;
            altInFlightSentAt = now;
        }
    }

    /** Sends signed scroll steps (+ = scroll down into file, - = scroll up toward earlier lines). */
    private void sendAltScrollSteps(int signedSteps) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || signedSteps == 0) return;
        int count = Math.min(MAX_ALT_STEP_LINES, Math.abs(signedSteps));
        if (em.isMouseTrackingActive()) {
            int col = Math.max(1, Math.min(em.mColumns, mouseScrollCol));
            int row = Math.max(1, Math.min(em.mRows, mouseScrollRow));
            int button = signedSteps < 0
                    ? TerminalEmulator.MOUSE_WHEELUP_BUTTON
                    : TerminalEmulator.MOUSE_WHEELDOWN_BUTTON;
            for (int i = 0; i < count; i++) {
                em.sendMouseEvent(button, col, row, true);
            }
        } else {
            int key = signedSteps < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
            for (int i = 0; i < count; i++) {
                view.handleKeyCode(key, 0);
            }
        }
    }

    private float currentAltDrawShiftY() {
        int linePx = lineSpacing();
        float minShift = -(altBotCount * (float) linePx);
        float maxShift = altTopCount * (float) linePx;
        return Math.max(minShift, Math.min(maxShift, altShiftY));
    }

    // ---- Alternate-screen snapshot & row-shift detection ----

    private void ensureAltPrevSnapshot(TerminalEmulator em) {
        int rows = em.mRows;
        int cols = em.mColumns;
        if (rows <= 0 || cols <= 0) return;
        if (altPrevRows != null && altPrevRowCount == rows && altPrevCols == cols) return;
        captureAltPrevSnapshot(em);
    }

    private void captureAltPrevSnapshot(TerminalEmulator em) {
        int rows = em.mRows;
        int cols = em.mColumns;
        if (rows <= 0 || cols <= 0) return;
        TerminalBuffer screen = em.getScreen();
        if (altPrevRows == null || altPrevRows.length < rows || altPrevCols != cols) {
            altPrevRows = new TerminalRow[rows];
            for (int r = 0; r < rows; r++) {
                altPrevRows[r] = new TerminalRow(cols, DEFAULT_STYLE);
            }
        }
        for (int r = 0; r < rows; r++) {
            TerminalRow src = rowAt(screen, r);
            copyRow(altPrevRows[r], src, cols);
        }
        altPrevRowCount = rows;
        altPrevCols = cols;
    }

    private static void copyRow(TerminalRow dst, TerminalRow src, int cols) {
        dst.clear(DEFAULT_STYLE);
        dst.copyInterval(src, 0, cols, 0);
    }

    private TerminalRow cloneRow(TerminalRow src, int cols) {
        TerminalRow copy = new TerminalRow(cols, DEFAULT_STYLE);
        copyRow(copy, src, cols);
        return copy;
    }

    private void pushTopOverflow(TerminalRow row) {
        int moveCount = Math.min(altTopCount, MAX_ALT_OVERFLOW_ROWS - 1);
        if (moveCount > 0) {
            System.arraycopy(altTopBuf, 0, altTopBuf, 1, moveCount);
        }
        altTopBuf[0] = row;
        altTopCount = Math.min(MAX_ALT_OVERFLOW_ROWS, altTopCount + 1);
    }

    private void popTopOverflow(int n) {
        if (n <= 0 || altTopCount <= 0) return;
        if (n >= altTopCount) {
            altTopCount = 0;
            return;
        }
        int rem = altTopCount - n;
        System.arraycopy(altTopBuf, n, altTopBuf, 0, rem);
        altTopCount = rem;
    }

    private void pushBotOverflow(TerminalRow row) {
        int moveCount = Math.min(altBotCount, MAX_ALT_OVERFLOW_ROWS - 1);
        if (moveCount > 0) {
            System.arraycopy(altBotBuf, 0, altBotBuf, 1, moveCount);
        }
        altBotBuf[0] = row;
        altBotCount = Math.min(MAX_ALT_OVERFLOW_ROWS, altBotCount + 1);
    }

    private void popBotOverflow(int n) {
        if (n <= 0 || altBotCount <= 0) return;
        if (n >= altBotCount) {
            altBotCount = 0;
            return;
        }
        int rem = altBotCount - n;
        System.arraycopy(altBotBuf, n, altBotBuf, 0, rem);
        altBotCount = rem;
    }

    /**
     * Compares previous screen rows against the current {@link TerminalBuffer} to detect an exact
     * integer vertical scroll shift {@code k} and the scrolling viewport bounds {@code [regionTop, regionBot)}.
     * Positive {@code k} means content moved UP (scrolled down into the file: {@code cur[r] == prev[r + k]}).
     * Negative {@code k} means content moved DOWN (scrolled up toward earlier lines).
     * Returns {@code null} when no scroll shift occurred (at BOF/EOF, typing, jump, or prompt).
     */
    static AltScrollMatch detectScrollShift(TerminalRow[] prev, TerminalBuffer cur,
                                            int rows, int cols, int expectedDir) {
        if (prev == null || cur == null || rows < 6 || cols <= 0 || prev.length < rows) return null;
        TerminalRow[] curRows = new TerminalRow[rows];
        boolean[] curDistinct = new boolean[rows];
        int sameZeroDistinct = 0;
        for (int r = 0; r < rows; r++) {
            curRows[r] = rowAt(cur, r);
            curDistinct[r] = isDistinctContentRow(curRows[r]);
            if (curDistinct[r] && rowsEqual(curRows[r], prev[r], cols)) {
                sameZeroDistinct++;
            }
        }

        int maxK = Math.min(MAX_ALT_DETECT_SHIFT, rows - 4);
        int bestK = 0;
        int bestDistinct = 0;
        int bestTotal = 0;
        int bestTop = 0;
        int bestBot = 0;

        for (int mag = 1; mag <= maxK; mag++) {
            for (int pass = 0; pass < 2; pass++) {
                int k = (expectedDir < 0)
                        ? (pass == 0 ? -mag : mag)
                        : (pass == 0 ? mag : -mag);
                int rStart = Math.max(0, -k);
                int rEnd = Math.min(rows - 1, rows - 1 - k);
                int overlap = rEnd - rStart + 1;
                if (overlap < 4) continue;

                // Scan for the longest matched band allowing up to 1 isolated mismatch (e.g. cursorline).
                int runStart = -1;
                int runDistinct = 0;
                int runTotal = 0;
                int runMismatches = 0;
                int lastMatchR = -1;

                int candTop = -1;
                int candBot = -1;
                int candDistinct = 0;
                int candTotal = 0;

                for (int r = rStart; r <= rEnd; r++) {
                    boolean eq = rowsEqual(curRows[r], prev[r + k], cols);
                    if (eq) {
                        if (runStart < 0) {
                            runStart = r;
                            runDistinct = 0;
                            runTotal = 0;
                            runMismatches = 0;
                        }
                        runTotal++;
                        if (curDistinct[r]) runDistinct++;
                        lastMatchR = r;
                        runMismatches = 0;
                    } else if (runStart >= 0) {
                        runMismatches++;
                        if (runMismatches > 1) {
                            if (runDistinct > candDistinct || (runDistinct == candDistinct && runTotal > candTotal)) {
                                candTop = runStart;
                                candBot = lastMatchR;
                                candDistinct = runDistinct;
                                candTotal = runTotal;
                            }
                            runStart = -1;
                        }
                    }
                }
                if (runStart >= 0) {
                    if (runDistinct > candDistinct || (runDistinct == candDistinct && runTotal > candTotal)) {
                        candTop = runStart;
                        candBot = lastMatchR;
                        candDistinct = runDistinct;
                        candTotal = runTotal;
                    }
                }

                if (candTop < 0) continue;
                int bandLen = candBot - candTop + 1;
                int minBand = Math.max(4, Math.min(overlap - 1, rows / 3));
                if (bandLen < minBand) continue;
                if (candTotal * 10 < bandLen * 7) continue;

                // Require distinct (non-blank, non-tilde) content matches to beat unshifted k=0.
                boolean enoughDistinct = candDistinct >= 3 && candDistinct > sameZeroDistinct;
                boolean allBlankValid = candDistinct == 0 && sameZeroDistinct == 0 && candTotal >= rows / 2;
                if (!enoughDistinct && !allBlankValid) continue;

                boolean better = false;
                if (candDistinct > bestDistinct) {
                    better = true;
                } else if (candDistinct == bestDistinct && candDistinct > 0) {
                    boolean kMatchesDir = (expectedDir > 0 && k > 0) || (expectedDir < 0 && k < 0);
                    boolean bestMatchesDir = (expectedDir > 0 && bestK > 0) || (expectedDir < 0 && bestK < 0);
                    if (kMatchesDir && !bestMatchesDir) {
                        better = true;
                    } else if (kMatchesDir == bestMatchesDir && candTotal > bestTotal) {
                        better = true;
                    }
                }
                if (better) {
                    bestK = k;
                    bestDistinct = candDistinct;
                    bestTotal = candTotal;
                    bestTop = candTop;
                    bestBot = candBot;
                }
            }
        }

        if (bestK == 0) return null;

        int regionTop;
        int regionBot;
        if (bestK > 0) {
            regionTop = bestTop;
            if (regionTop == 1 && !rowsEqual(curRows[0], prev[0], cols)) {
                regionTop = 0;
            }
            regionBot = Math.min(rows, bestBot + bestK + 1);
            // Never shrink regionBot across changed editor rows (e.g. Vim's bottom '@@@' line
            // expanding into wrapped text when scrolled up); only keep true bottom status/cmdline pinned.
            while (regionBot < rows - 1 && !rowsEqual(curRows[regionBot], prev[regionBot], cols)) {
                regionBot++;
            }
        } else {
            int s = -bestK;
            regionTop = Math.max(0, bestTop - s);
            while (regionTop > 0 && !rowsEqual(curRows[regionTop - 1], prev[regionTop - 1], cols)) {
                regionTop--;
            }
            regionBot = Math.min(rows, bestBot + 1);
            while (regionBot < rows - 1 && !rowsEqual(curRows[regionBot], prev[regionBot], cols)) {
                regionBot++;
            }
        }
        if (regionBot - regionTop < 4) return null;
        return new AltScrollMatch(bestK, regionTop, regionBot);
    }

    private static boolean isDistinctContentRow(TerminalRow row) {
        char[] text = row.mText;
        int used = row.getSpaceUsed();
        int nonSpace = 0;
        char first = 0;
        for (int i = 0; i < used; i++) {
            char c = text[i];
            if (c != ' ' && c != '\0') {
                if (nonSpace == 0) first = c;
                nonSpace++;
                if (nonSpace > 1) return true;
            }
        }
        // Single '~' (Vim empty-line filler) or all-blank lines are not distinct anchors.
        return nonSpace == 1 && first != '~';
    }

    private static boolean rowsEqual(TerminalRow a, TerminalRow b, int cols) {
        int ua = a.getSpaceUsed();
        int ub = b.getSpaceUsed();
        if (ua != ub) return false;
        char[] ta = a.mText;
        char[] tb = b.mText;
        for (int i = 0; i < ua; i++) {
            if (ta[i] != tb[i]) return false;
        }
        return true;
    }

    private boolean ensureEmulatorReflection() {
        if (emReflectInit) return fEmScreen != null && fEmCursorRow != null && fBufLines != null;
        emReflectInit = true;
        try {
            fEmScreen = TerminalEmulator.class.getDeclaredField("mScreen");
            fEmScreen.setAccessible(true);
            fEmCursorRow = TerminalEmulator.class.getDeclaredField("mCursorRow");
            fEmCursorRow.setAccessible(true);
            fBufLines = TerminalBuffer.class.getDeclaredField("mLines");
            fBufLines.setAccessible(true);
            return true;
        } catch (Throwable t) {
            fEmScreen = null;
            fEmCursorRow = null;
            fBufLines = null;
            return false;
        }
    }

    private boolean ensureCompositeBuffers(int rows, int cols) {
        if (!ensureEmulatorReflection()) return false;
        int needRows = rows + 2;
        if (altCompositeBuf == null || altCompositeRows != needRows || altCompositeCols != cols) {
            altCompositeBuf = new TerminalBuffer(cols, needRows, needRows);
            altPinnedBuf = new TerminalBuffer(cols, rows, rows);
            altEmptyRow = new TerminalRow(cols, DEFAULT_STYLE);
            altCompositeRows = needRows;
            altCompositeCols = cols;
        }
        return true;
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

    private void shiftSelectionRowsBy(int deltaRows) {
        if (deltaRows == 0 || !view.isSelectingText()) return;
        Object ctrl = getSelectionController();
        if (ctrl == null || fSelY1 == null || fSelY2 == null) return;
        try {
            fSelY1.setInt(ctrl, fSelY1.getInt(ctrl) + deltaRows);
            fSelY2.setInt(ctrl, fSelY2.getInt(ctrl) + deltaRows);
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
        if (isAltOrMouseMode(em) && altRegionValid) {
            int linePx = lineSpacing();
            float topY = cachedTopOffset + altRegionTop * (float) linePx;
            float botY = Math.min(getHeight(), cachedTopOffset + altRegionBot * (float) linePx);
            syncSelectionHandles(currentAltDrawShiftY(), topY, botY);
        } else if (!em.isAlternateBufferActive() && view.getTopRow() < 0) {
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
        resetAltSmoothState();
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
        if (isAltOrMouseMode(em)) {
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

            handleAltScreenUpdated(em);
            invalidate();
            return;
        }
        if (altRegionValid || altTopCount > 0 || altBotCount > 0 || Math.abs(altShiftY) > 0.01f) {
            resetAltSmoothState();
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

    private void handleAltScreenUpdated(TerminalEmulator em) {
        int rows = em.mRows;
        int cols = em.mColumns;
        boolean scrollActive = touching || altFlinging || altSettling || altInFlightSteps != 0;
        if (!scrollActive || altPrevRows == null || altPrevRowCount != rows || altPrevCols != cols) {
            // Unrelated screen update (typing in Insert mode, G jump, : cmdline, resize, etc.):
            // stay 100% live 1:1 with zero residual shift or overflow artifacts.
            if (!touching && !altFlinging && !altSettling) {
                altShiftY = 0f;
                clearAltOverflow();
            }
            captureAltPrevSnapshot(em);
            return;
        }

        int expectedDir = altInFlightSteps != 0 ? Integer.signum(altInFlightSteps) : altLastDir;
        AltScrollMatch match = detectScrollShift(altPrevRows, em.getScreen(), rows, cols, expectedDir);
        if (match != null && match.shift != 0) {
            int k = match.shift;
            int linePx = lineSpacing();
            if (!altRegionValid) {
                altRegionTop = match.regionTop;
                altRegionBot = match.regionBot;
                altRegionValid = true;
            } else {
                // Stabilize viewport bounds across wrapped-line / '@@@' fluctuations: never wipe
                // overflow caches mid-scroll when a single edge row changes appearance.
                if (match.regionTop < altRegionTop) altRegionTop = match.regionTop;
                if (match.regionBot > altRegionBot) altRegionBot = match.regionBot;
            }
            if (k > 0) {
                altHitBottom = false;
                for (int i = 0; i < k && altRegionTop + i < altPrevRowCount; i++) {
                    pushTopOverflow(cloneRow(altPrevRows[altRegionTop + i], cols));
                }
                popBotOverflow(k);
            } else {
                altHitTop = false;
                int s = -k;
                for (int i = 0; i < s && altRegionBot - 1 - i >= 0; i++) {
                    pushBotOverflow(cloneRow(altPrevRows[altRegionBot - 1 - i], cols));
                }
                popTopOverflow(s);
            }
            altShiftY += k * (float) linePx;
            if (view.isSelectingText()) {
                shiftSelectionRowsBy(-k);
            }
            if (Math.abs(altLastSentSteps) == 1 && Integer.signum(altLastSentSteps) == Integer.signum(k)) {
                altRowsPerClick = Math.max(1, Math.min(8, Math.abs(k)));
            }
            int rpc = Math.max(1, altRowsPerClick);
            int consumedClicks = (Math.abs(k) + rpc - 1) / rpc;
            if (altInFlightSteps > 0 && k > 0) {
                altInFlightSteps = Math.max(0, altInFlightSteps - consumedClicks);
            } else if (altInFlightSteps < 0 && k < 0) {
                altInFlightSteps = Math.min(0, altInFlightSteps + consumedClicks);
            }
            if (altInFlightSteps == 0) {
                altLastSentSteps = 0;
            }
            clampAltShiftY();
            captureAltPrevSnapshot(em);
            // If a post-settle finishing step just landed at 0, clear overflow cleanly!
            if (!touching && !altFlinging && !altSettling && altInFlightSteps == 0 && Math.abs(altShiftY) < 1.5f) {
                altShiftY = 0f;
                clearAltOverflow();
            } else if (touching || altFlinging) {
                pumpAltSmoothSteps();
            }
        } else {
            if (altInFlightSteps != 0 && SystemClock.uptimeMillis() - altInFlightSentAt > 40L) {
                if (altInFlightSteps > 0) altHitBottom = true;
                else altHitTop = true;
                altInFlightSteps = 0;
                altLastSentSteps = 0;
                clampAltShiftY();
            }
            captureAltPrevSnapshot(em);
        }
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
            resetAltSmoothState();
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
        resetAltSmoothState();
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
        resetAltSmoothState();
        touching = false;
        removeCallbacks(fadeTick);
        super.onDetachedFromWindow();
    }

    @Override public void onDescendantInvalidated(View child, View target) {
        super.onDescendantInvalidated(child, target);
        if (view.getTopRow() < 0 || scrollBarAlpha > 0.01f || view.isSelectingText()
                || (isAltOrMouseModeSafe() && Math.abs(altShiftY) >= 0.25f)) {
            invalidate();
        }
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        TerminalEmulator em = view.mEmulator;
        if (em != null && view.mRenderer != null && isAltOrMouseMode(em) && altRegionValid) {
            float drawShiftY = currentAltDrawShiftY();
            if (Math.abs(drawShiftY) >= 0.25f && renderAltSubPixel(canvas, em, drawShiftY)) {
                return;
            }
        }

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

    /**
     * Zero-copy single-pass hardware-Canvas sub-pixel render for alternate-buffer apps.
     * Composes cloned overflow rows + live buffer rows by pointer reference (0 bitmap allocs, 0 GPU upload).
     */
    private boolean renderAltSubPixel(Canvas canvas, TerminalEmulator em, float drawShiftY) {
        int origRows = em.mRows;
        int cols = em.mColumns;
        if (origRows <= 0 || cols <= 0) return false;
        int regTop = Math.max(0, Math.min(origRows - 1, altRegionTop));
        int regBot = Math.max(regTop + 1, Math.min(origRows, altRegionBot));
        int visRows = regBot - regTop;
        if (!ensureCompositeBuffers(origRows, cols)) return false;

        int linePx = lineSpacing();
        int topOff = cachedTopOffset;
        int hostW = getWidth();
        int hostH = getHeight();
        int firstV = (int) Math.floor(-drawShiftY / (double) linePx);
        float fracShiftY = drawShiftY + firstV * (float) linePx; // in (-linePx, 0]
        int drawCount = Math.min(altCompositeRows, visRows + 1);

        TerminalBuffer liveScreen = em.getScreen();
        int origCursorRow = em.getCursorRow();
        readSelectionSelectors(selCoords);

        try {
            TerminalRow[] compLines = (TerminalRow[]) fBufLines.get(altCompositeBuf);
            TerminalRow[] pinLines = (TerminalRow[]) fBufLines.get(altPinnedBuf);
            if (compLines == null || pinLines == null) return false;

            for (int i = 0; i < drawCount; i++) {
                int v = firstV + i;
                TerminalRow src;
                if (v < 0) {
                    int idx = -v - 1;
                    src = idx < altTopCount ? altTopBuf[idx] : altEmptyRow;
                } else if (v < visRows) {
                    src = rowAt(liveScreen, regTop + v);
                } else {
                    int idx = v - visRows;
                    src = idx < altBotCount ? altBotBuf[idx] : altEmptyRow;
                }
                compLines[i] = src;
            }

            float viewportTopY = topOff + regTop * (float) linePx;
            float viewportBotY = Math.min(hostH, topOff + regBot * (float) linePx);

            // 1. Pinned top band (e.g. tabline), if any.
            if (regTop > 0) {
                for (int r = 0; r < regTop; r++) {
                    pinLines[r] = rowAt(liveScreen, r);
                }
                fEmScreen.set(em, altPinnedBuf);
                em.mRows = regTop;
                fEmCursorRow.setInt(em, (origCursorRow >= 0 && origCursorRow < regTop) ? origCursorRow : -1);
                int sTop = canvas.save();
                canvas.clipRect(0f, 0f, hostW, viewportTopY);
                view.mRenderer.render(em, canvas, 0, -1, -1, -1, -1);
                canvas.restoreToCount(sTop);
            }

            // 2. Smoothly translated main viewport (single-pass hardware GPU draw).
            int compCursorRow = (origCursorRow >= regTop && origCursorRow < regBot)
                    ? ((origCursorRow - regTop) - firstV) : -1;
            int selY1 = selCoords[0] >= 0 ? ((selCoords[0] - regTop) - firstV) : -1;
            int selY2 = selCoords[1] >= 0 ? ((selCoords[1] - regTop) - firstV) : -1;
            fEmScreen.set(em, altCompositeBuf);
            em.mRows = drawCount;
            fEmCursorRow.setInt(em, compCursorRow);
            int sMid = canvas.save();
            canvas.clipRect(0f, viewportTopY, hostW, viewportBotY);
            canvas.translate(0f, regTop * (float) linePx + fracShiftY);
            view.mRenderer.render(em, canvas, 0, selY1, selY2, selCoords[2], selCoords[3]);
            canvas.restoreToCount(sMid);

            // 3. Pinned bottom band (e.g. Vim statusline / -- INSERT -- / ruler), if any.
            if (regBot < origRows) {
                int botCount = origRows - regBot;
                for (int i = 0; i < botCount; i++) {
                    pinLines[i] = rowAt(liveScreen, regBot + i);
                }
                fEmScreen.set(em, altPinnedBuf);
                em.mRows = botCount;
                fEmCursorRow.setInt(em, (origCursorRow >= regBot && origCursorRow < origRows)
                        ? (origCursorRow - regBot) : -1);
                int sBot = canvas.save();
                canvas.clipRect(0f, viewportBotY, hostW, hostH);
                canvas.translate(0f, regBot * (float) linePx);
                view.mRenderer.render(em, canvas, 0, -1, -1, -1, -1);
                canvas.restoreToCount(sBot);
            }

            if (view.isSelectingText()) {
                syncSelectionHandles(drawShiftY, viewportTopY, viewportBotY);
            }
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                fEmScreen.set(em, liveScreen);
                em.mRows = origRows;
                fEmCursorRow.setInt(em, origCursorRow);
            } catch (Throwable ignored) {
            }
        }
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
