package com.jeep.agyterminal;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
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
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;
import com.termux.view.TerminalView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Wraps {@link TerminalView} to provide 120Hz VSync-synced sub-pixel smooth scrolling, instant
 * touch interruption of flings, scroll-position preservation while reading history, and a crisp
 * Material-style scrollbar.
 */
final class TerminalHost extends FrameLayout {
    static final String VIM_OSC_PREFIX = "__AGY_VIM__:";

    interface Listener {
        void onTap();
        void onScaleStep(int delta);
        void onScrollStateChanged(boolean scrolledUp, int linesFromBottom);
        void onSendInput(String text);
    }

    static final class VimState {
        int top;
        int bot;
        int rows;
        int overscan;
        int topOverscan;
        long vtop;
        int jumpId;
        boolean canUp;
        boolean canDown;
        long lineNum;
        long totalLines;
        int ack;
        int cursorRow = -1;
        int seq;
    }

    private static final String TAG = "AgyVim";
    private static final int MAX_VIM_OVERSCAN_ROWS = 24;
    private static final int MAX_ALT_STEP_LINES = 64;
    private static final int MAX_TAP_CURSOR_STEPS = 512;
    private static final long SCROLLBAR_HOLD_MS = 900L;
    private static final long SCROLLBAR_FADE_MS = 260L;
    private static final long VIM_PENDING_TIMEOUT_MS = 250L;
    private static final long VIM_INFLIGHT_THROTTLE_MS = 35L;
    private static final long VIM_FRAME_TIMEOUT_MS = 120L;
    private static final int VIM_REQ_Q_SIZE = 32;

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
    private boolean lastTapWasFlingStop;
    private int altLastFlingY;
    private boolean touching;
    private boolean lastReportedUp;
    private int lastReportedLines = -1;
    private int lastKnownRows = -1;
    private int lastKnownCols = -1;

    // Patched Vim 120Hz sub-pixel smooth scroll protocol state.
    private boolean vimSmoothActive;
    private boolean vimHasVtop;
    private int vimOverscanRows;
    private int vimTopOverscan;
    private int vimTopRow;
    private int vimBotRow;
    private int vimRows;
    private long vimVtop;
    private int vimJumpId;
    private boolean vimCanUp;
    private boolean vimCanDown;
    private long vimLineNum = 1;
    private long vimTotalLines;
    private float vimShiftY;
    private final int[] vimReqId = new int[VIM_REQ_Q_SIZE];
    private final int[] vimReqSteps = new int[VIM_REQ_Q_SIZE];
    private final long[] vimReqSentAt = new long[VIM_REQ_Q_SIZE];
    private int vimReqHead;
    private int vimReqTail;
    private int vimNextReqId = 1;
    private RenderNode vimRenderNode;
    private int vimRenderNodeW;
    private int vimRenderNodeH;
    private boolean vimSnapshotDirty = true;
    private boolean vimSuppressNextTextDirty;
    private boolean vimInFrame;
    private long vimFrameStartedAt;
    private int lastVimSelCursorRow = -1;
    private int lastVimSelCursorCol = -1;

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
            if (em == null || !em.isAlternateBufferActive()) {
                cancelAltFling();
                return;
            }
            if (scroller.computeScrollOffset()) {
                int currY = scroller.getCurrY();
                float dy = currY - altLastFlingY;
                altLastFlingY = currY;
                if (vimSmoothActive) {
                    float minRest = -(vimTopOverscan * (float) lineSpacing());
                    if (dy < 0f && !vimCanUp && vimShiftY >= -0.25f) {
                        vimShiftY = 0f;
                        cancelAltFling();
                        invalidate();
                        lastScrollAt = SystemClock.uptimeMillis();
                        postOnAnimation(fadeTick);
                        return;
                    }
                    if (dy > 0f && !vimCanDown && vimShiftY <= minRest + 0.25f) {
                        vimShiftY = minRest;
                        cancelAltFling();
                        invalidate();
                        lastScrollAt = SystemClock.uptimeMillis();
                        postOnAnimation(fadeTick);
                        return;
                    }
                    advanceVimScroll(dy);
                } else {
                    handleAlternateScroll(dy);
                }
                if (!scroller.isFinished() && altFlinging) {
                    postOnAnimation(this);
                    return;
                }
            }
            altFlinging = false;
            lastScrollAt = SystemClock.uptimeMillis();
            postOnAnimation(fadeTick);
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
                    lastTapWasFlingStop = true;
                    return true;
                }
                lastTapWasFlingStop = false;
                if (view.isSelectingText()) {
                    view.stopTextSelectionMode();
                    vimSnapshotDirty = true;
                    invalidate();
                } else {
                    view.requestFocus();
                    TerminalEmulator em = view.mEmulator;
                    if (vimSmoothActive && em != null && em.isAlternateBufferActive()) {
                        if (tryVimTap(e)) {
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
                if (vimSmoothActive && em.isAlternateBufferActive()) {
                    cancelAltFling();
                    float drawShiftY = currentVimDrawShiftY();
                    float adjustedY = mapVimTouchYToViewY(e.getY(), drawShiftY);
                    MotionEvent adjusted = MotionEvent.obtain(e);
                    adjusted.setLocation(e.getX(), Math.max(0f, Math.min(Math.max(0, view.getHeight() - 1), adjustedY)));
                    ignoreUntilUp = true;
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    view.startTextSelectionMode(adjusted);
                    adjusted.recycle();
                    hookSelectionHandles();
                    syncVimCursorToTap(e);
                    vimSnapshotDirty = true;
                    syncCurrentSelectionHandles();
                    invalidate();
                    return;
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
                syncCurrentSelectionHandles();
                invalidate();
            }

            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                TerminalEmulator em = view.mEmulator;
                if (em == null) return true;
                if (em.isAlternateBufferActive()) {
                    if (vimSmoothActive) {
                        advanceVimScroll(distanceY);
                    } else {
                        handleAlternateScroll(distanceY);
                    }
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
                if (em.isAlternateBufferActive()) {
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

    private boolean handleTouch(MotionEvent event) {
        TerminalEmulator em = view.mEmulator;
        if (em == null) return true;
        if (!view.isSelectingText() && !vimSmoothActive && em.isMouseTrackingActive()) {
            touching = false;
            ignoreUntilUp = false;
            altScrollRemainder = 0f;
            return false;
        }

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

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        if (vimOverscanRows > 0 && getMeasuredHeight() > 0) {
            int extraH = vimOverscanRows * lineSpacing();
            int childW = MeasureSpec.makeMeasureSpec(getMeasuredWidth(), MeasureSpec.EXACTLY);
            int childH = MeasureSpec.makeMeasureSpec(getMeasuredHeight() + extraH, MeasureSpec.EXACTLY);
            view.measure(childW, childH);
        }
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int w = right - left;
        int h = bottom - top + (vimOverscanRows > 0 ? vimOverscanRows * lineSpacing() : 0);
        view.layout(0, 0, w, h);
    }

    static VimState parseVimState(String msg) {
        if (msg == null || !msg.startsWith(VIM_OSC_PREFIX + "s,")) return null;
        VimState st = new VimState();
        String body = msg.substring(VIM_OSC_PREFIX.length() + 2);
        int start = 0;
        int n = body.length();
        while (start < n) {
            int comma = body.indexOf(',', start);
            if (comma < 0) comma = n;
            int eq = body.indexOf('=', start);
            if (eq > start && eq < comma) {
                String k = body.substring(start, eq);
                String v = body.substring(eq + 1, comma);
                try {
                    switch (k) {
                        case "top": st.top = Integer.parseInt(v); break;
                        case "bot": st.bot = Integer.parseInt(v); break;
                        case "rows": st.rows = Integer.parseInt(v); break;
                        case "os": st.overscan = Math.max(0, Math.min(MAX_VIM_OVERSCAN_ROWS, Integer.parseInt(v))); break;
                        case "tos": st.topOverscan = Math.max(0, Math.min(MAX_VIM_OVERSCAN_ROWS / 2, Integer.parseInt(v))); break;
                        case "vtop": st.vtop = Long.parseLong(v); break;
                        case "jmp": st.jumpId = Integer.parseInt(v); break;
                        case "up": st.canUp = Integer.parseInt(v) != 0; break;
                        case "dn": st.canDown = Integer.parseInt(v) != 0; break;
                        case "ln": st.lineNum = Long.parseLong(v); break;
                        case "tot": st.totalLines = Long.parseLong(v); break;
                        case "ack": st.ack = Integer.parseInt(v); break;
                        case "crow": st.cursorRow = Integer.parseInt(v); break;
                        case "seq": st.seq = Integer.parseInt(v); break;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            start = comma + 1;
        }
        return st;
    }

    void onVimProtocolMessage(String msg) {
        if (msg == null || !msg.startsWith(VIM_OSC_PREFIX)) return;
        String payload = msg.substring(VIM_OSC_PREFIX.length());
        if ("hi".equals(payload)) {
            Log.i(TAG, "vim hi received, awaiting editor frame");
            vimSmoothActive = true;
            vimHasVtop = false;
            vimTopOverscan = 0;
            vimShiftY = 0f;
            clearVimReqs();
            vimInFrame = false;
            vimSnapshotDirty = true;
            cancelAltFling();
            setVimOverscanRows(0);
            listener.onSendInput("\033[?7700;1u");
            invalidate();
            return;
        }
        if ("off".equals(payload)) {
            Log.i(TAG, "vim off received");
            disableVimSmooth();
            return;
        }
        if ("b".equals(payload)) {
            TerminalEmulator em = view.mEmulator;
            if (!vimInFrame && (vimRenderNode == null || vimSnapshotDirty) && em != null && view.mRenderer != null) {
                recordVimRenderNode(em);
            }
            vimInFrame = true;
            vimFrameStartedAt = SystemClock.uptimeMillis();
            return;
        }
        VimState st = parseVimState(msg);
        if (st == null) return;
        vimInFrame = false;
        boolean wasUninit = !vimHasVtop;
        vimSmoothActive = true;
        vimTopRow = Math.max(0, st.top);
        vimBotRow = Math.max(vimTopRow, st.bot);
        vimRows = Math.max(1, st.rows);
        vimTopOverscan = Math.min(st.topOverscan, st.overscan);
        vimCanUp = st.canUp;
        vimCanDown = st.canDown;
        vimLineNum = Math.max(1, st.lineNum);
        vimTotalLines = Math.max(0, st.totalLines);
        setVimOverscanRows(st.overscan);
        boolean hadPendingReq = (vimReqHead != vimReqTail);
        if (st.ack > 0) {
            ackVimReqsUpTo(st.ack);
        }
        if (wasUninit) {
            Log.i(TAG, "vim init state: top=" + vimTopRow + " bot=" + vimBotRow + " rows=" + vimRows + " os=" + st.overscan + " tos=" + vimTopOverscan + " tot=" + vimTotalLines);
        }

        int linePx = lineSpacing();
        if (!vimHasVtop || st.jumpId != vimJumpId) {
            vimVtop = st.vtop;
            vimJumpId = st.jumpId;
            vimHasVtop = true;
            vimShiftY = -vimTopOverscan * (float) linePx;
            clearVimReqs();
            cancelAltFling();
        } else {
            long dv = st.vtop - vimVtop;
            vimVtop = st.vtop;
            boolean scrollDriven = touching || altFlinging || hadPendingReq;
            if (scrollDriven) {
                if (dv != 0) {
                    vimShiftY += dv * (float) linePx;
                    if (view.isSelectingText()) {
                        shiftSelectionRowsBy(-(int) dv);
                    }
                }
                clampVimShiftY();
                if (touching || altFlinging) {
                    pumpVimScrollSteps();
                }
            } else {
                // Vim scrolled on its own (Insert mode Enter/wrap, j/k, G, /, etc.):
                // never fight Vim's scroll or send rogue 7701/7702 commands back!
                if (dv != 0) {
                    if (view.isSelectingText()) {
                        shiftSelectionRowsBy(-(int) dv);
                    }
                    vimShiftY = -vimTopOverscan * (float) linePx;
                }
                if (!view.isSelectingText()) {
                    ensureVimCursorVisible(st.cursorRow);
                }
                clampVimShiftY();
            }
        }
        TerminalEmulator em = view.mEmulator;
        if (em != null && view.mRenderer != null) {
            recordVimRenderNode(em);
            vimSuppressNextTextDirty = true;
        } else {
            vimSnapshotDirty = true;
        }
        invalidate();
    }

    private void clearVimReqs() {
        vimReqHead = 0;
        vimReqTail = 0;
    }

    private void pruneExpiredVimReqs(long now) {
        while (vimReqHead != vimReqTail && now - vimReqSentAt[vimReqHead] > VIM_PENDING_TIMEOUT_MS) {
            vimReqHead = (vimReqHead + 1) % VIM_REQ_Q_SIZE;
        }
    }

    private void ackVimReqsUpTo(int ackId) {
        while (vimReqHead != vimReqTail && vimReqId[vimReqHead] <= ackId) {
            vimReqHead = (vimReqHead + 1) % VIM_REQ_Q_SIZE;
        }
    }

    private int vimPendingStepsSum() {
        int sum = 0;
        int i = vimReqHead;
        while (i != vimReqTail) {
            sum += vimReqSteps[i];
            i = (i + 1) % VIM_REQ_Q_SIZE;
        }
        return sum;
    }

    private int enqueueVimReq(int signedSteps) {
        int id = vimNextReqId++;
        if (vimNextReqId > 1_000_000_000) vimNextReqId = 1;
        int nextTail = (vimReqTail + 1) % VIM_REQ_Q_SIZE;
        if (nextTail == vimReqHead) {
            vimReqHead = (vimReqHead + 1) % VIM_REQ_Q_SIZE;
        }
        vimReqId[vimReqTail] = id;
        vimReqSteps[vimReqTail] = signedSteps;
        vimReqSentAt[vimReqTail] = SystemClock.uptimeMillis();
        vimReqTail = nextTail;
        return id;
    }

    private void clampVimShiftY() {
        int linePx = lineSpacing();
        float minRest = -(vimTopOverscan * (float) linePx);
        if (!vimCanUp && vimShiftY > 0f) vimShiftY = 0f;
        if (!vimCanDown && vimShiftY < minRest) vimShiftY = minRest;
        float hardMin = -((vimOverscanRows + 16) * (float) linePx);
        float hardMax = vimCanUp ? (16f * linePx) : 0f;
        vimShiftY = Math.max(hardMin, Math.min(hardMax, vimShiftY));
        if (!vimCanUp && vimShiftY > 0f) vimShiftY = 0f;
    }

    private void setVimOverscanRows(int rows) {
        int clamped = Math.max(0, Math.min(MAX_VIM_OVERSCAN_ROWS, rows));
        if (vimOverscanRows == clamped) return;
        vimOverscanRows = clamped;
        vimSnapshotDirty = true;
        view.requestLayout();
        requestLayout();
    }

    private void releaseVimRenderNode() {
        if (Build.VERSION.SDK_INT >= 29 && vimRenderNode != null) {
            vimRenderNode.discardDisplayList();
            vimRenderNode = null;
        }
        vimRenderNodeW = 0;
        vimRenderNodeH = 0;
        vimSnapshotDirty = true;
        vimSuppressNextTextDirty = false;
    }

    private void recordVimRenderNode(TerminalEmulator em) {
        if (Build.VERSION.SDK_INT < 29) {
            vimSnapshotDirty = false;
            return;
        }
        int w = view.getWidth();
        int h = view.getHeight();
        if (w <= 0 || h <= 0 || view.mRenderer == null) {
            vimSnapshotDirty = true;
            return;
        }
        if (vimRenderNode == null) {
            vimRenderNode = new RenderNode("AgyVimFrame");
        }
        if (vimRenderNodeW != w || vimRenderNodeH != h) {
            vimRenderNode.setPosition(0, 0, w, h);
            vimRenderNodeW = w;
            vimRenderNodeH = h;
        }
        readSelectionSelectors(selCoords);
        RecordingCanvas rc = vimRenderNode.beginRecording(w, h);
        try {
            rc.drawColor(em.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
            view.mRenderer.render(em, rc, 0, selCoords[0], selCoords[1], selCoords[2], selCoords[3]);
        } finally {
            vimRenderNode.endRecording();
        }
        vimSnapshotDirty = false;
    }

    private void ensureVimCursorVisible(int cursorRow) {
        if (vimOverscanRows <= 0 || vimBotRow <= vimTopRow + vimOverscanRows) return;
        if (cursorRow < vimTopRow || cursorRow >= vimBotRow) return;
        int linePx = lineSpacing();
        int visRows = vimBotRow - vimTopRow - vimOverscanRows;
        float drawShift = currentVimDrawShiftY();
        float firstVis = vimTopRow - drawShift / (float) linePx;
        float lastVis = firstVis + visRows - 1f;
        if (cursorRow < firstVis - 0.1f) {
            vimShiftY = -(cursorRow - vimTopRow) * (float) linePx;
            clampVimShiftY();
        } else if (cursorRow > lastVis + 0.1f) {
            vimShiftY = -((cursorRow - vimTopRow) - (visRows - 1)) * (float) linePx;
            clampVimShiftY();
        }
    }

    private void disableVimSmooth() {
        cancelAltFling();
        vimSmoothActive = false;
        vimHasVtop = false;
        vimTopOverscan = 0;
        vimShiftY = 0f;
        clearVimReqs();
        vimInFrame = false;
        vimTopRow = 0;
        vimBotRow = 0;
        vimTotalLines = 0;
        lastVimSelCursorRow = -1;
        lastVimSelCursorCol = -1;
        releaseVimRenderNode();
        setVimOverscanRows(0);
        invalidate();
    }

    private void advanceVimScroll(float distanceY) {
        if (!vimSmoothActive || Math.abs(distanceY) < 0.001f) return;
        vimShiftY -= distanceY;
        clampVimShiftY();
        pumpVimScrollSteps();
        if (vimTotalLines > Math.max(1, vimBotRow - vimTopRow - vimOverscanRows)) {
            scrollBarAlpha = 1f;
            lastScrollAt = SystemClock.uptimeMillis();
            removeCallbacks(fadeTick);
            if (!touching && !altFlinging) postDelayed(fadeTick, SCROLLBAR_HOLD_MS);
        }
        invalidate();
    }

    private void pumpVimScrollSteps() {
        int linePx = lineSpacing();
        long now = SystemClock.uptimeMillis();
        pruneExpiredVimReqs(now);
        int pending = vimPendingStepsSum();
        float effectiveShift = vimShiftY + pending * (float) linePx;
        int half = vimOverscanRows / 2;
        float center = vimOverscanRows >= 4 ? (-half * (float) linePx) : 0f;
        int triggerLines = vimOverscanRows >= 16 ? 4 : (vimOverscanRows >= 8 ? 2 : 1);
        float triggerPx = triggerLines * (float) linePx;

        // Self-pacing: if a scroll request is already in-flight, wait for its ack before sending
        // another unless we're nearing the overscan boundary or the in-flight request is slow.
        if (vimReqHead != vimReqTail) {
            float driftLines = Math.abs(effectiveShift - center) / (float) linePx;
            long oldestAge = now - vimReqSentAt[vimReqHead];
            if (driftLines < Math.max(triggerLines, half - 2) && oldestAge < VIM_INFLIGHT_THROTTLE_MS) {
                return;
            }
        }

        if (effectiveShift <= center - triggerPx && vimCanDown) {
            int steps = Math.max(1, Math.min(MAX_ALT_STEP_LINES, (int) Math.floor((center - effectiveShift) / linePx)));
            int reqId = enqueueVimReq(steps);
            listener.onSendInput("\033[?7701;" + steps + ";" + reqId + "u");
        } else if (effectiveShift >= center + triggerPx && vimCanUp) {
            int steps = Math.max(1, Math.min(MAX_ALT_STEP_LINES, (int) Math.floor((effectiveShift - center) / linePx)));
            int reqId = enqueueVimReq(-steps);
            listener.onSendInput("\033[?7702;" + steps + ";" + reqId + "u");
        } else if (vimOverscanRows < 4 && effectiveShift > 0f && vimCanUp) {
            int steps = Math.max(1, Math.min(MAX_ALT_STEP_LINES, (int) Math.ceil(effectiveShift / linePx)));
            int reqId = enqueueVimReq(-steps);
            listener.onSendInput("\033[?7702;" + steps + ";" + reqId + "u");
        }
    }

    private float currentVimDrawShiftY() {
        if (!vimSmoothActive || vimOverscanRows <= 0) return 0f;
        int linePx = lineSpacing();
        return Math.max(-(vimOverscanRows * (float) linePx), Math.min(0f, vimShiftY));
    }

    private float mapVimTouchYToViewY(float touchY, float drawShiftY) {
        int linePx = lineSpacing();
        int topOff = cachedTopOffset;
        float topBandBottomY = vimTopRow > 0 ? (vimTopRow * (float) linePx + topOff) : 0f;
        float viewportBottomY = (vimBotRow - vimOverscanRows) * (float) linePx + topOff;
        if (vimOverscanRows > 0 && vimBotRow > vimTopRow + vimOverscanRows) {
            if (touchY < topBandBottomY) return touchY;
            if (touchY >= viewportBottomY) return touchY + vimOverscanRows * (float) linePx;
            return touchY - drawShiftY;
        }
        return touchY;
    }

    private boolean tryVimTap(MotionEvent e) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.mRenderer == null) return false;
        int linePx = lineSpacing();
        int topOff = cachedTopOffset;
        float viewY = mapVimTouchYToViewY(e.getY(), currentVimDrawShiftY());
        int row = Math.max(0, Math.min(em.mRows - 1, (int) Math.floor((viewY - topOff) / (double) linePx)));
        int[] colAndRow = view.getColumnAndRow(e, false);
        int col = (colAndRow != null && colAndRow.length >= 1) ? Math.max(0, Math.min(em.mColumns - 1, colAndRow[0])) : 0;
        sendVimCursorTo(row, col);
        return true;
    }

    private void syncVimCursorToTap(MotionEvent e) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.mRenderer == null) return;
        int linePx = lineSpacing();
        int topOff = cachedTopOffset;
        float viewY = mapVimTouchYToViewY(e.getY(), currentVimDrawShiftY());
        int row = Math.max(0, Math.min(em.mRows - 1, (int) Math.floor((viewY - topOff) / (double) linePx)));
        int[] colAndRow = view.getColumnAndRow(e, false);
        int col = (colAndRow != null && colAndRow.length >= 1) ? Math.max(0, Math.min(em.mColumns - 1, colAndRow[0])) : 0;
        lastVimSelCursorRow = row;
        lastVimSelCursorCol = col;
        sendVimCursorTo(row, col);
    }

    private void sendVimCursorTo(int row, int col) {
        listener.onSendInput("\033[?7703;" + row + ";" + col + "u\033[?7704;" + row + ";" + col + "u");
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
        lastVimSelCursorRow = -1;
        lastVimSelCursorCol = -1;
    }

    private void shiftSelectionRowsBy(int deltaRows) {
        if (deltaRows == 0 || !view.isSelectingText()) return;
        Object ctrl = getSelectionController();
        if (ctrl == null || fSelY1 == null || fSelY2 == null) return;
        try {
            int y1 = fSelY1.getInt(ctrl);
            int y2 = fSelY2.getInt(ctrl);
            fSelY1.setInt(ctrl, y1 + deltaRows);
            fSelY2.setInt(ctrl, y2 + deltaRows);
        } catch (Throwable ignored) {
        }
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
            if (vimSmoothActive && em != null && em.isAlternateBufferActive()) {
                syncVimCursorToSelectionHandle(isStart);
                vimSnapshotDirty = true;
            }
            syncCurrentSelectionHandles();
            invalidate();
            return handled;
        });
    }

    private void syncVimCursorToSelectionHandle(boolean isStart) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || !view.isSelectingText()) return;
        readSelectionSelectors(selCoords);
        int row = isStart ? selCoords[0] : selCoords[1];
        int col = isStart ? selCoords[2] : selCoords[3];
        if (row < 0 || col < 0) return;
        int clampedRow = Math.max(0, Math.min(em.mRows - 1, row));
        int clampedCol = Math.max(0, Math.min(em.mColumns - 1, col));
        if (clampedRow != lastVimSelCursorRow || clampedCol != lastVimSelCursorCol) {
            lastVimSelCursorRow = clampedRow;
            lastVimSelCursorCol = clampedCol;
            sendVimCursorTo(clampedRow, clampedCol);
        }
    }

    private void syncCurrentSelectionHandles() {
        if (!view.isSelectingText()) return;
        TerminalEmulator em = view.mEmulator;
        if (em == null) return;
        if (vimSmoothActive && em.isAlternateBufferActive() && vimOverscanRows > 0 && vimBotRow > vimTopRow + vimOverscanRows) {
            int linePx = lineSpacing();
            float topBandBottomY = vimTopRow > 0 ? (vimTopRow * (float) linePx + cachedTopOffset) : 0f;
            float viewportTopY = vimTopRow > 0 ? topBandBottomY : (float) cachedTopOffset;
            float viewportBottomY = Math.min(getHeight(), (vimBotRow - vimOverscanRows) * (float) linePx + cachedTopOffset);
            syncSelectionHandles(currentVimDrawShiftY(), viewportTopY, viewportBottomY);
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
        vimSnapshotDirty = true;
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
            // so Termux does not auto-cancel active text selection when Vim scrolls!
            em.clearScrollCounter();
            scrolledOut = 0;
        }
        view.onScreenUpdated();
        if (em.isAlternateBufferActive()) {
            // Do NOT kill altFlinging / OverScroller on Vim redraw! Only clear main-screen scroll state.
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
            if (vimSmoothActive) {
                if (!vimInFrame || SystemClock.uptimeMillis() - vimFrameStartedAt > VIM_FRAME_TIMEOUT_MS) {
                    vimInFrame = false;
                    if (!touching && !altFlinging && !view.isSelectingText()) {
                        ensureVimCursorVisible(em.getCursorRow());
                    }
                    if (vimSuppressNextTextDirty) {
                        vimSuppressNextTextDirty = false;
                    } else {
                        vimSnapshotDirty = true;
                        invalidate();
                    }
                }
            } else {
                invalidate();
            }
            return;
        }
        if (vimSmoothActive) {
            disableVimSmooth();
        }
        if (animatingToBottom) {
            // Heading back to the live bottom: keep animating cleanly toward 0 without being pushed back by new output.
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
            if (vimSmoothActive) {
                int visRows = Math.max(1, vimBotRow - vimTopRow - vimOverscanRows);
                int steps = Math.max(1, Math.round(Math.abs(screenFraction) * visRows));
                listener.onSendInput((screenFraction > 0 ? "\033[?7701;" : "\033[?7702;") + steps + "u");
            } else {
                view.handleKeyCode(screenFraction < 0 ? KeyEvent.KEYCODE_PAGE_UP : KeyEvent.KEYCODE_PAGE_DOWN, 0);
            }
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
     * wrapped logical command line on the main screen buffer (leaves alternate-screen apps like
     * Vim/Nano and mouse-tracking apps untouched).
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
        int linePx = lineSpacing();
        altScrollRemainder += distanceY;
        int steps = (int) (altScrollRemainder / linePx);
        if (steps == 0) return;
        altScrollRemainder -= steps * linePx;
        int clamped = Math.max(-MAX_ALT_STEP_LINES, Math.min(MAX_ALT_STEP_LINES, steps));
        int key = clamped < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
        int count = Math.abs(clamped);
        for (int i = 0; i < count; i++) view.handleKeyCode(key, 0);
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
        releaseVimRenderNode();
        super.onDetachedFromWindow();
    }

    @Override public void onDescendantInvalidated(View child, View target) {
        super.onDescendantInvalidated(child, target);
        if (view.getTopRow() < 0 || scrollBarAlpha > 0.01f || vimSmoothActive || view.isSelectingText()) {
            if (vimSmoothActive && !vimSuppressNextTextDirty
                    && (!vimInFrame || SystemClock.uptimeMillis() - vimFrameStartedAt > VIM_FRAME_TIMEOUT_MS)) {
                vimSnapshotDirty = true;
            }
            invalidate();
        }
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        TerminalEmulator em = view.mEmulator;
        int topRow = view.getTopRow();
        boolean vimPixelRender = vimSmoothActive
                && em != null
                && view.mRenderer != null
                && em.isAlternateBufferActive()
                && vimOverscanRows > 0
                && vimBotRow > vimTopRow + vimOverscanRows;
        if (vimPixelRender) {
            int linePx = lineSpacing();
            int topOff = cachedTopOffset;
            int hostW = getWidth();
            int hostH = getHeight();
            float topBandBottomY = vimTopRow > 0 ? (vimTopRow * (float) linePx + topOff) : 0f;
            float viewportTopY = vimTopRow > 0 ? topBandBottomY : (float) topOff;
            float viewportBottomY = Math.min(hostH, (vimBotRow - vimOverscanRows) * (float) linePx + topOff);
            float drawShiftY = currentVimDrawShiftY();

            boolean frameTimedOut = vimInFrame && (SystemClock.uptimeMillis() - vimFrameStartedAt > VIM_FRAME_TIMEOUT_MS);
            if (frameTimedOut) vimInFrame = false;
            boolean useRenderNode = Build.VERSION.SDK_INT >= 29 && canvas.isHardwareAccelerated();
            if (useRenderNode) {
                if ((vimRenderNode == null || !vimRenderNode.hasDisplayList() || vimSnapshotDirty) && !vimInFrame) {
                    recordVimRenderNode(em);
                }
            }

            if (useRenderNode && vimRenderNode != null && vimRenderNode.hasDisplayList()) {
                if (topBandBottomY > 0f) {
                    int sTop = canvas.save();
                    canvas.clipRect(0f, 0f, hostW, topBandBottomY);
                    canvas.drawRenderNode(vimRenderNode);
                    canvas.restoreToCount(sTop);
                }
                if (viewportBottomY > viewportTopY) {
                    int sMid = canvas.save();
                    canvas.clipRect(0f, viewportTopY, hostW, viewportBottomY);
                    canvas.translate(0f, drawShiftY);
                    canvas.drawRenderNode(vimRenderNode);
                    canvas.restoreToCount(sMid);
                }
                if (viewportBottomY < hostH) {
                    int sBot = canvas.save();
                    canvas.clipRect(0f, viewportBottomY, hostW, hostH);
                    canvas.translate(0f, -vimOverscanRows * (float) linePx);
                    canvas.drawRenderNode(vimRenderNode);
                    canvas.restoreToCount(sBot);
                }
            } else {
                readSelectionSelectors(selCoords);
                if (topBandBottomY > 0f) {
                    int sTop = canvas.save();
                    canvas.clipRect(0f, 0f, hostW, topBandBottomY);
                    view.mRenderer.render(em, canvas, 0, selCoords[0], selCoords[1], selCoords[2], selCoords[3]);
                    canvas.restoreToCount(sTop);
                }
                if (viewportBottomY > viewportTopY) {
                    int sMid = canvas.save();
                    canvas.clipRect(0f, viewportTopY, hostW, viewportBottomY);
                    canvas.translate(0f, drawShiftY);
                    view.mRenderer.render(em, canvas, 0, selCoords[0], selCoords[1], selCoords[2], selCoords[3]);
                    canvas.restoreToCount(sMid);
                }
                if (viewportBottomY < hostH) {
                    int sBot = canvas.save();
                    canvas.clipRect(0f, viewportBottomY, hostW, hostH);
                    canvas.translate(0f, -vimOverscanRows * (float) linePx);
                    view.mRenderer.render(em, canvas, 0, selCoords[0], selCoords[1], selCoords[2], selCoords[3]);
                    canvas.restoreToCount(sBot);
                }
            }
            if (view.isSelectingText()) {
                syncSelectionHandles(drawShiftY, viewportTopY, viewportBottomY);
            }
            drawScrollBar(canvas);
            return;
        }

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
        int h = getHeight();
        if (h <= 0) return;
        float thumbH;
        float progress;
        if (vimSmoothActive && view.mEmulator != null && view.mEmulator.isAlternateBufferActive()) {
            int visRows = Math.max(1, vimBotRow - vimTopRow - vimOverscanRows);
            if (vimTotalLines <= visRows) return;
            thumbH = Math.max(scrollBarMinHeight, h * (visRows / (float) vimTotalLines));
            float linePos = (vimLineNum - 1f) - (currentVimDrawShiftY() / (float) lineSpacing());
            progress = Math.max(0f, Math.min(1f, linePos / Math.max(1f, vimTotalLines - 1f)));
        } else {
            int maxPx = maxScrollPx();
            if (maxPx <= 0) return;
            float totalPx = h + maxPx;
            thumbH = Math.max(scrollBarMinHeight, h * (h / totalPx));
            progress = 1f + scrollY / maxPx;
        }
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
