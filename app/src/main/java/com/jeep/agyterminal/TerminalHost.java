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
        void onScrollActivityChanged(boolean active, boolean userScrolled);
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

    /** Pure-Java 120Hz sub-pixel alternate-screen scroll state machine (zero Android deps, unit-testable with live Vim PTY). */
    static final class AltSmoothEngine {
        static final int MAX_STEP_LINES = 16;
        static final int MAX_DETECT_SHIFT = 16;
        static final int MAX_OVERFLOW_ROWS = 32;
        static final int MAX_PUMP_CLICKS = 4;
        static final int MAX_INFLIGHT_CLICKS = 6;
        static final float MAX_CACHED_LAG_ROWS = 5.0f;
        static final long INFLIGHT_TIMEOUT_MS = 160L;
        static final long MID_REDRAW_TIMEOUT_MS = 50L;
        static final long SETTLE_DURATION_MS = 95L;

        static final class ScreenUpdateOutcome {
            static final ScreenUpdateOutcome DEFERRED = new ScreenUpdateOutcome(true, 0, 0, false);
            final boolean deferred;
            final int clicksToSend;
            final int selectionRowDelta;
            final boolean shouldInvalidate;

            ScreenUpdateOutcome(boolean deferred, int clicksToSend, int selectionRowDelta, boolean shouldInvalidate) {
                this.deferred = deferred;
                this.clicksToSend = clicksToSend;
                this.selectionRowDelta = selectionRowDelta;
                this.shouldInvalidate = shouldInvalidate;
            }
        }

        float shiftY;
        float lastStepDy;
        float settleStartY;
        float settleTargetY;
        int settleFinishSteps;
        long settleStartMs;
        boolean settling;
        boolean settlingFinish;
        long settleFinishSentAt;
        int pendingClicks;
        int pendingShiftRows;
        int rowsPerClick = 1;
        long inFlightSentAt;
        int lastDir; // +1 = scrolling down into file, -1 = scrolling up
        boolean hitTop;
        boolean hitBottom;
        boolean expectsCursor;
        boolean midRedraw;
        long midRedrawSinceMs;
        int regionTop;
        int regionBot;
        boolean regionValid;
        TerminalRow[] prevRows;
        int prevRowCount;
        int prevCols;
        int prevCursorRow = -1;
        final TerminalRow[] topBuf = new TerminalRow[MAX_OVERFLOW_ROWS];
        int topCount;
        final TerminalRow[] botBuf = new TerminalRow[MAX_OVERFLOW_ROWS];
        int botCount;
        TerminalRow cleanLiveTop;
        TerminalRow cleanLiveBot;

        void cancelSettle() {
            settling = false;
            settlingFinish = false;
            settleFinishSteps = 0;
        }

        void clearOverflow() {
            topCount = 0;
            botCount = 0;
            pendingClicks = 0;
            pendingShiftRows = 0;
            cleanLiveTop = null;
            cleanLiveBot = null;
            settlingFinish = false;
        }

        void reset() {
            cancelSettle();
            shiftY = 0f;
            lastStepDy = 0f;
            lastDir = 0;
            rowsPerClick = 1;
            hitTop = false;
            hitBottom = false;
            expectsCursor = false;
            midRedraw = false;
            regionValid = false;
            prevRowCount = 0;
            prevCols = 0;
            prevCursorRow = -1;
            clearOverflow();
        }

        void onTouchDown(TerminalEmulator em) {
            cancelSettle();
            hitTop = false;
            hitBottom = false;
            lastStepDy = 0f;
            if (!midRedraw) {
                expectsCursor = em.isCursorEnabled();
                ensurePrevSnapshot(em);
            }
        }

        float currentDrawShiftY(int linePx) {
            float minShift = -(botCount * (float) linePx);
            float maxShift = topCount * (float) linePx;
            return Math.max(minShift, Math.min(maxShift, shiftY));
        }

        boolean isVisualOverlayActive(int linePx, boolean touching, boolean flinging) {
            if (!regionValid) return false;
            return Math.abs(currentDrawShiftY(linePx)) >= 0.25f
                    || midRedraw
                    || touching
                    || flinging
                    || settling
                    || settlingFinish;
        }

        void clampShiftY(int linePx) {
            float maxUp = (MAX_OVERFLOW_ROWS + 4) * (float) linePx;
            if (hitTop) {
                shiftY = Math.min(topCount * (float) linePx, shiftY);
            }
            if (hitBottom) {
                shiftY = Math.max(-(botCount * (float) linePx), shiftY);
            }
            // Prevent runaway phantom overscroll at BOF/EOF before timeout fires so reversals stay instant.
            float softTop = (topCount + 1.5f) * (float) linePx;
            float softBot = -(botCount + 1.5f) * (float) linePx;
            shiftY = Math.max(Math.max(-maxUp, softBot), Math.min(Math.min(maxUp, softTop), shiftY));
        }

        boolean shouldStopFlingAtBoundary(float dy, int linePx) {
            if (dy > 0f && hitBottom && shiftY <= -(botCount * (float) linePx) + 0.25f) {
                return true;
            }
            if (dy < 0f && hitTop && shiftY >= topCount * (float) linePx - 0.25f) {
                return true;
            }
            return false;
        }

        int advanceScroll(TerminalEmulator em, float distanceY, int linePx, boolean flinging, long nowMs) {
            if (em == null || Math.abs(distanceY) < 0.001f) return 0;
            cancelSettle();
            if (!midRedraw) {
                ensurePrevSnapshot(em);
            }
            lastStepDy = distanceY;
            if (distanceY > 0f) {
                lastDir = 1;
                hitTop = false;
            } else {
                lastDir = -1;
                hitBottom = false;
            }
            shiftY -= distanceY;
            clampShiftY(linePx);
            return computePumpClicks(linePx, flinging, nowMs);
        }

        /**
         * Direction-gated adaptive prefetch pump: keeps 1.6-6 rows of runway AHEAD in RAM in the
         * active scroll direction and NEVER sends opposite-direction clicks (zero ping-pong oscillation).
         */
        int computePumpClicks(int linePx, boolean flinging, long nowMs) {
            if (pendingShiftRows != 0 && nowMs - inFlightSentAt > INFLIGHT_TIMEOUT_MS) {
                if (pendingShiftRows > 0) hitBottom = true;
                else hitTop = true;
                pendingShiftRows = 0;
                pendingClicks = 0;
                clampShiftY(linePx);
            }

            float targetRunway;
            if (flinging) {
                float velRowsPerFrame = Math.abs(lastStepDy) / (float) linePx;
                targetRunway = Math.min(6.0f, Math.max(2.0f, 2.0f + velRowsPerFrame * 4.0f));
            } else {
                targetRunway = 1.6f;
            }

            int rpc = Math.max(1, rowsPerClick);
            float predicted = shiftY + pendingShiftRows * (float) linePx;
            float predictedRows = predicted / (float) linePx;

            if (lastDir > 0 && !hitBottom) {
                float spareBelow = botCount + predictedRows;
                int needRows = 0;
                if (spareBelow < targetRunway) {
                    needRows = (int) Math.ceil(targetRunway - spareBelow);
                } else if (predictedRows < -MAX_CACHED_LAG_ROWS) {
                    // After reversing from an UP scroll, gently catch Vim up so live viewport stays close.
                    needRows = (int) Math.ceil(-predictedRows - (MAX_CACHED_LAG_ROWS - 1.5f));
                }
                if (needRows > 0) {
                    int clicks = Math.max(1, Math.min(MAX_PUMP_CLICKS, (needRows + rpc - 1) / rpc));
                    int inFlightDown = Math.max(0, pendingClicks);
                    int cap = Math.max(0, MAX_INFLIGHT_CLICKS - inFlightDown);
                    clicks = Math.min(clicks, cap);
                    if (clicks > 0) {
                        pendingClicks += clicks;
                        pendingShiftRows += clicks * rpc;
                        inFlightSentAt = nowMs;
                        return clicks;
                    }
                }
            } else if (lastDir < 0 && !hitTop) {
                float spareAbove = topCount - predictedRows;
                int needRows = 0;
                if (spareAbove < targetRunway) {
                    needRows = (int) Math.ceil(targetRunway - spareAbove);
                } else if (predictedRows > MAX_CACHED_LAG_ROWS) {
                    needRows = (int) Math.ceil(predictedRows - (MAX_CACHED_LAG_ROWS - 1.5f));
                }
                if (needRows > 0) {
                    int clicks = Math.max(1, Math.min(MAX_PUMP_CLICKS, (needRows + rpc - 1) / rpc));
                    int inFlightUp = Math.max(0, -pendingClicks);
                    int cap = Math.max(0, MAX_INFLIGHT_CLICKS - inFlightUp);
                    clicks = Math.min(clicks, cap);
                    if (clicks > 0) {
                        pendingClicks -= clicks;
                        pendingShiftRows -= clicks * rpc;
                        inFlightSentAt = nowMs;
                        return -clicks;
                    }
                }
            }
            return 0;
        }

        /**
         * Prepares a monotonic, zero-bounce ease onto an integer row.
         * Returns true if animation started; returns false if already resting at 0.
         */
        boolean beginSettle(int linePx, boolean fromFling, long nowMs) {
            float drawShift = currentDrawShiftY(linePx);
            if (Math.abs(drawShift) < 0.5f) {
                shiftY = 0f;
                clearOverflow();
                regionValid = false;
                return false;
            }
            int rpc = Math.max(1, rowsPerClick);
            float rowsF = drawShift / (float) linePx;
            int targetRows = 0;
            if (rpc == 1) {
                int cand;
                if (fromFling && lastDir > 0) {
                    // Fling was moving down (shiftY decreasing): continue monotonically to floor unless barely past an integer.
                    float frac = rowsF - (float) Math.floor(rowsF);
                    cand = frac > 0.85f ? (int) Math.ceil(rowsF) : (int) Math.floor(rowsF);
                } else if (fromFling && lastDir < 0) {
                    // Fling was moving up (shiftY increasing): continue monotonically to ceil unless barely past an integer.
                    float frac = (float) Math.ceil(rowsF) - rowsF;
                    cand = frac > 0.85f ? (int) Math.floor(rowsF) : (int) Math.ceil(rowsF);
                } else {
                    cand = Math.round(rowsF);
                }
                cand = Math.max(-botCount, Math.min(topCount, cand));
                if (Math.abs(cand) <= MAX_STEP_LINES) {
                    targetRows = cand;
                }
            } else {
                // Multi-row wheel (e.g. old unconfigured Vim): snap to nearest valid multiple of rpc in cache.
                int mult = Math.round(rowsF / (float) rpc) * rpc;
                if (mult >= -botCount && mult <= topCount && Math.abs(mult / rpc) <= MAX_STEP_LINES) {
                    targetRows = mult;
                }
            }

            shiftY = drawShift;
            settleStartY = drawShift;
            settleTargetY = targetRows * (float) linePx;
            settleFinishSteps = -targetRows / rpc;
            settleStartMs = nowMs;
            settling = true;
            settlingFinish = false;
            return true;
        }

        /**
         * Advances settle animation for timestamp {@code nowMs}.
         * Returns: 0 if still animating; Integer.MIN_VALUE if finished at rest (0px);
         * otherwise non-zero signed clicks to send as finishing sync step.
         */
        int stepSettle(long nowMs, float easedT, int linePx) {
            if (!settling) return Integer.MIN_VALUE;
            long elapsed = nowMs - settleStartMs;
            shiftY = settleStartY + (settleTargetY - settleStartY) * easedT;
            if (elapsed >= SETTLE_DURATION_MS || Math.abs(settleTargetY - shiftY) < 0.35f) {
                settling = false;
                shiftY = settleTargetY;
                int finishSteps = settleFinishSteps;
                settleFinishSteps = 0;
                if (finishSteps != 0) {
                    int clamped = Math.max(-MAX_STEP_LINES, Math.min(MAX_STEP_LINES, finishSteps));
                    int rpc = Math.max(1, rowsPerClick);
                    pendingClicks += clamped;
                    pendingShiftRows += clamped * rpc;
                    inFlightSentAt = nowMs;
                    settlingFinish = true;
                    settleFinishSentAt = nowMs;
                    return clamped;
                }
                if (Math.abs(shiftY) < 1.5f && pendingShiftRows == 0) {
                    shiftY = 0f;
                    clearOverflow();
                    regionValid = false;
                    return Integer.MIN_VALUE;
                }
                settlingFinish = true;
                settleFinishSentAt = nowMs;
                return 0;
            }
            return 0;
        }

        /** Returns signed clicks needed to align live screen before a tap, then resets to rest. */
        int snapToRestBeforeTap(int linePx) {
            cancelSettle();
            if (Math.abs(shiftY) < 0.5f) {
                shiftY = 0f;
                clearOverflow();
                regionValid = false;
                return 0;
            }
            int rpc = Math.max(1, rowsPerClick);
            float drawShift = currentDrawShiftY(linePx);
            int send = 0;
            if (rpc == 1) {
                int rewindRows = Math.round(drawShift / (float) linePx);
                if (rewindRows != 0) {
                    send = Math.max(-MAX_STEP_LINES, Math.min(MAX_STEP_LINES, -rewindRows));
                }
            }
            shiftY = 0f;
            clearOverflow();
            regionValid = false;
            return send;
        }

        void finishSettleTimeout() {
            if (!settlingFinish) return;
            shiftY = 0f;
            clearOverflow();
            regionValid = false;
        }

        ScreenUpdateOutcome onScreenUpdated(TerminalEmulator em, int linePx,
                                            boolean touching, boolean flinging, long nowMs) {
            int rows = em.mRows;
            int cols = em.mColumns;
            boolean scrollActive = touching || flinging || settling || settlingFinish || pendingShiftRows != 0;
            if (!scrollActive || prevRows == null || prevRowCount != rows || prevCols != cols) {
                if (!touching && !flinging && !settling && !settlingFinish) {
                    shiftY = 0f;
                    clearOverflow();
                    regionValid = false;
                }
                midRedraw = false;
                capturePrevSnapshot(em);
                return new ScreenUpdateOutcome(false, 0, 0, true);
            }

            // Torn half-frame guard: Vim wraps every redraw in CSI ?25l ... CSI ?25h.
            // If a 6-byte hide-cursor chunk or >4KB partial read arrives mid-redraw, defer until complete.
            if (expectsCursor && !em.isCursorEnabled()) {
                if (!midRedraw) {
                    midRedraw = true;
                    midRedrawSinceMs = nowMs;
                }
                if (nowMs - midRedrawSinceMs < MID_REDRAW_TIMEOUT_MS) {
                    return ScreenUpdateOutcome.DEFERRED;
                }
                expectsCursor = false;
            }
            midRedraw = false;

            int expectedDir = pendingShiftRows != 0 ? Integer.signum(pendingShiftRows) : lastDir;
            TerminalBuffer screen = em.getScreen();
            AltScrollMatch match = detectScrollShift(prevRows, screen, rows, cols, expectedDir);
            if (match != null && match.shift != 0) {
                int k = match.shift;
                if (!regionValid) {
                    regionTop = match.regionTop;
                    regionBot = match.regionBot;
                    regionValid = true;
                } else {
                    if (match.regionTop < regionTop) {
                        regionTop = match.regionTop;
                        topCount = 0;
                        cleanLiveTop = null;
                    }
                    if (match.regionBot > regionBot) {
                        regionBot = match.regionBot;
                        botCount = 0;
                        cleanLiveBot = null;
                    }
                }

                if (k > 0) {
                    hitBottom = false;
                    for (int i = 0; i < k && regionTop + i < prevRowCount; i++) {
                        TerminalRow src = (i == 0 && cleanLiveTop != null) ? cleanLiveTop : prevRows[regionTop + i];
                        pushTopOverflow(cloneRow(src, cols));
                    }
                    TerminalRow cachedBotMatch = (k - 1 < botCount) ? botBuf[k - 1] : null;
                    popBotOverflow(k);
                    TerminalRow newTop = rowAt(screen, regionTop);
                    if (regionTop + k < regionBot
                            && findSmoothScrollPrefixEnd(newTop) >= 0
                            && findSmoothScrollPrefixEnd(prevRows[regionTop + k]) < 0) {
                        cleanLiveTop = cloneRow(prevRows[regionTop + k], cols);
                    } else {
                        cleanLiveTop = null;
                    }
                    TerminalRow newBot = rowAt(screen, regionBot - 1);
                    if (cachedBotMatch != null
                            && findLastlineSuffixStart(newBot) >= 0
                            && findLastlineSuffixStart(cachedBotMatch) < 0) {
                        cleanLiveBot = cachedBotMatch;
                    } else {
                        cleanLiveBot = null;
                    }
                } else {
                    hitTop = false;
                    int s = -k;
                    for (int i = 0; i < s && regionBot - 1 - i >= 0; i++) {
                        TerminalRow src = (i == 0 && cleanLiveBot != null) ? cleanLiveBot : prevRows[regionBot - 1 - i];
                        pushBotOverflow(cloneRow(src, cols));
                    }
                    TerminalRow cachedTopMatch = (s - 1 < topCount) ? topBuf[s - 1] : null;
                    popTopOverflow(s);
                    TerminalRow newBot = rowAt(screen, regionBot - 1);
                    if (regionBot - 1 - s >= regionTop
                            && findLastlineSuffixStart(newBot) >= 0
                            && findLastlineSuffixStart(prevRows[regionBot - 1 - s]) < 0) {
                        cleanLiveBot = cloneRow(prevRows[regionBot - 1 - s], cols);
                    } else {
                        cleanLiveBot = null;
                    }
                    TerminalRow newTop = rowAt(screen, regionTop);
                    if (cachedTopMatch != null
                            && findSmoothScrollPrefixEnd(newTop) >= 0
                            && findSmoothScrollPrefixEnd(cachedTopMatch) < 0) {
                        cleanLiveTop = cachedTopMatch;
                    } else {
                        cleanLiveTop = null;
                    }
                }

                float shiftDeltaPx = k * (float) linePx;
                shiftY += shiftDeltaPx;
                if (settling) {
                    settleStartY += shiftDeltaPx;
                    settleTargetY += shiftDeltaPx;
                    settleFinishSteps -= k;
                }

                // Learn rowsPerClick strictly when exactly 1 single click was in flight (never on coalesced bursts).
                if (Math.abs(pendingClicks) == 1 && Integer.signum(pendingClicks) == Integer.signum(k)) {
                    rowsPerClick = Math.max(1, Math.min(8, Math.abs(k)));
                } else if (rowsPerClick > 1 && Math.abs(k) == 1) {
                    rowsPerClick = 1;
                }

                int rpc = Math.max(1, rowsPerClick);
                int prevPending = pendingShiftRows;
                pendingShiftRows -= k;
                if ((prevPending > 0 && pendingShiftRows < 0) || (prevPending < 0 && pendingShiftRows > 0)) {
                    pendingShiftRows = 0;
                }
                if (pendingShiftRows == 0) {
                    pendingClicks = 0;
                } else {
                    pendingClicks = pendingShiftRows > 0
                            ? (pendingShiftRows + rpc - 1) / rpc
                            : -((-pendingShiftRows + rpc - 1) / rpc);
                }

                clampShiftY(linePx);
                capturePrevSnapshot(em);

                int nextClicks = 0;
                if (!touching && !flinging && !settling) {
                    if (pendingShiftRows == 0 && Math.abs(shiftY) < 1.5f) {
                        shiftY = 0f;
                        settlingFinish = false;
                        clearOverflow();
                        regionValid = false;
                    } else if (settlingFinish && pendingShiftRows == 0 && rowsPerClick == 1) {
                        int remRows = Math.round(currentDrawShiftY(linePx) / (float) linePx);
                        if (remRows != 0 && Math.abs(remRows) <= MAX_STEP_LINES) {
                            nextClicks = -remRows;
                            pendingClicks += nextClicks;
                            pendingShiftRows += nextClicks;
                            inFlightSentAt = nowMs;
                            settleFinishSentAt = nowMs;
                        } else {
                            shiftY = 0f;
                            settlingFinish = false;
                            clearOverflow();
                            regionValid = false;
                        }
                    }
                } else if (touching || flinging) {
                    nextClicks = computePumpClicks(linePx, flinging, nowMs);
                }
                return new ScreenUpdateOutcome(false, nextClicks, -k, true);
            } else {
                if (pendingShiftRows != 0 && nowMs - inFlightSentAt > INFLIGHT_TIMEOUT_MS) {
                    if (pendingShiftRows > 0) hitBottom = true;
                    else hitTop = true;
                    pendingShiftRows = 0;
                    pendingClicks = 0;
                    clampShiftY(linePx);
                    if (settlingFinish) {
                        shiftY = 0f;
                        settlingFinish = false;
                        clearOverflow();
                        regionValid = false;
                    }
                }
                capturePrevSnapshot(em);
                return new ScreenUpdateOutcome(false, 0, 0, true);
            }
        }

        void ensurePrevSnapshot(TerminalEmulator em) {
            int rows = em.mRows;
            int cols = em.mColumns;
            if (rows <= 0 || cols <= 0) return;
            if (prevRows != null && prevRowCount == rows && prevCols == cols) return;
            capturePrevSnapshot(em);
        }

        void capturePrevSnapshot(TerminalEmulator em) {
            int rows = em.mRows;
            int cols = em.mColumns;
            if (rows <= 0 || cols <= 0) return;
            TerminalBuffer screen = em.getScreen();
            if (prevRows == null || prevRows.length < rows || prevCols != cols) {
                prevRows = new TerminalRow[rows];
                for (int r = 0; r < rows; r++) {
                    prevRows[r] = new TerminalRow(cols, DEFAULT_STYLE);
                }
            }
            for (int r = 0; r < rows; r++) {
                copyRow(prevRows[r], rowAt(screen, r), cols);
            }
            prevRowCount = rows;
            prevCols = cols;
            prevCursorRow = em.getCursorRow();
        }

        void pushTopOverflow(TerminalRow row) {
            int moveCount = Math.min(topCount, MAX_OVERFLOW_ROWS - 1);
            if (moveCount > 0) {
                System.arraycopy(topBuf, 0, topBuf, 1, moveCount);
            }
            topBuf[0] = row;
            topCount = Math.min(MAX_OVERFLOW_ROWS, topCount + 1);
        }

        void popTopOverflow(int n) {
            if (n <= 0 || topCount <= 0) return;
            if (n >= topCount) {
                topCount = 0;
                return;
            }
            int rem = topCount - n;
            System.arraycopy(topBuf, n, topBuf, 0, rem);
            topCount = rem;
        }

        void pushBotOverflow(TerminalRow row) {
            int moveCount = Math.min(botCount, MAX_OVERFLOW_ROWS - 1);
            if (moveCount > 0) {
                System.arraycopy(botBuf, 0, botBuf, 1, moveCount);
            }
            botBuf[0] = row;
            botCount = Math.min(MAX_OVERFLOW_ROWS, botCount + 1);
        }

        void popBotOverflow(int n) {
            if (n <= 0 || botCount <= 0) return;
            if (n >= botCount) {
                botCount = 0;
                return;
            }
            int rem = botCount - n;
            System.arraycopy(botBuf, n, botBuf, 0, rem);
            botCount = rem;
        }
    }

    private static final int MAX_ALT_STEP_LINES = AltSmoothEngine.MAX_STEP_LINES;
    private static final int MAX_ALT_DETECT_SHIFT = AltSmoothEngine.MAX_DETECT_SHIFT;
    private static final int MAX_TAP_CURSOR_STEPS = 512;
    private static final int MAX_ALT_TAP_STEPS = 120;
    static final long DEFAULT_STYLE =
            (((long) (TextStyle.COLOR_INDEX_FOREGROUND & 0x1FF)) << 40)
            | (((long) (TextStyle.COLOR_INDEX_BACKGROUND & 0x1FF)) << 16);
    private static final long ALT_SETTLE_FINISH_WATCHDOG_MS = 220L;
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
    private final AltSmoothEngine alt = new AltSmoothEngine();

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
    private boolean stoppedFlingOnDown;
    private int altLastFlingY;
    private int mouseScrollCol = 1;
    private int mouseScrollRow = 1;
    private boolean touching;
    private boolean pendingLongPress;
    private float pendingLongPressX;
    private float pendingLongPressY;
    private int pendingLongPressDir;
    private int pendingLongPressRemaining;
    private final Runnable pendingLongPressFallback = this::completePendingLongPress;
    private boolean lastReportedUp;
    private int lastReportedLines = -1;
    private int lastKnownRows = -1;
    private int lastKnownCols = -1;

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
            if (!touching) {
                listener.onScrollActivityChanged(false, false);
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
                int linePx = lineSpacing();
                if (alt.shouldStopFlingAtBoundary(dy, linePx)) {
                    alt.shiftY = alt.currentDrawShiftY(linePx);
                    cancelAltFling();
                    startAltSettle(true);
                    return;
                }
                advanceAltSmoothScroll(dy);
                if (!scroller.isFinished() && altFlinging) {
                    postOnAnimation(this);
                    return;
                }
            }
            altFlinging = false;
            startAltSettle(true);
        }
    };

    private final Runnable altSettleFinishWatchdog = new Runnable() {
        @Override public void run() {
            if (!alt.settlingFinish) return;
            alt.finishSettleTimeout();
            invalidate();
        }
    };

    private final Runnable altSettleTick = new Runnable() {
        @Override public void run() {
            if (!alt.settling) return;
            TerminalEmulator em = view.mEmulator;
            if (em == null || !isAltOrMouseMode(em)) {
                cancelAltSettle();
                alt.clearOverflow();
                alt.regionValid = false;
                return;
            }
            long now = SystemClock.uptimeMillis();
            float t = Math.min(1f, (now - alt.settleStartMs) / (float) AltSmoothEngine.SETTLE_DURATION_MS);
            float eased = settleInterpolator.getInterpolation(t);
            int res = alt.stepSettle(now, eased, lineSpacing());
            if (res == Integer.MIN_VALUE) {
                removeCallbacks(altSettleFinishWatchdog);
                invalidate();
                return;
            }
            if (res != 0) {
                sendAltScrollSteps(res);
                removeCallbacks(altSettleFinishWatchdog);
                postDelayed(altSettleFinishWatchdog, ALT_SETTLE_FINISH_WATCHDOG_MS);
                invalidate();
                return;
            }
            if (!alt.settling && alt.settlingFinish) {
                removeCallbacks(altSettleFinishWatchdog);
                postDelayed(altSettleFinishWatchdog, ALT_SETTLE_FINISH_WATCHDOG_MS);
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
                    if (isAltOrMouseModeSafe() && Math.abs(alt.shiftY) >= 0.5f) {
                        startAltSettle(false);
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
                cancelPendingLongPress();
                if (view.isSelectingText()) {
                    forceStopTextSelection();
                    invalidate();
                }
                cancelScrollAnim();
                if (isAltOrMouseMode(em)) {
                    int linePx = lineSpacing();
                    float drawShiftY = alt.currentDrawShiftY(linePx);
                    int send = alt.snapToRestBeforeTap(linePx);
                    if (send != 0) {
                        sendAltScrollSteps(send);
                        invalidate();
                        float fracResidual = drawShiftY + send * (float) linePx;
                        schedulePendingLongPress(e.getX(), e.getY() - fracResidual, send);
                        return;
                    }
                    invalidate();
                    tryStartTextSelectionAt(e.getX(), e.getY() - drawShiftY);
                    return;
                }
                float oldShiftY = currentShiftY();
                tryStartTextSelectionAt(e.getX(), e.getY() - oldShiftY);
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
            cancelPendingLongPress();
            stoppedFlingOnDown = flinging || altFlinging;
            ignoreUntilUp = false;
            touching = true;
            flinging = false;
            altFlinging = false;
            cancelAltSettle();
            animatingToBottom = false;
            lastDragDown = false;
            flingExtraOffset = 0f;
            scroller.forceFinished(true);
            removeCallbacks(flingTick);
            removeCallbacks(altFlingTick);
            removeCallbacks(fadeTick);
            scaling = false;
            multiTouch = false;
            scaleAccum = 1f;
            if (isMainScrolledUp()) {
                listener.onScrollActivityChanged(true, false);
            }
            if (isAltOrMouseMode(em)) {
                alt.onTouchDown(em);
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
                if (!flinging && !altFlinging) {
                    listener.onScrollActivityChanged(false, false);
                }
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
            if (isAltOrMouseMode(em) && !altFlinging && !alt.settling && Math.abs(alt.shiftY) >= 0.5f) {
                startAltSettle(false);
            }
            if (!flinging && lastDragDown && scrollY >= -lineSpacing() * 0.5f) {
                followBottom = true;
                setScrollYPx(0f, false);
            }
            lastDragDown = false;
            if (!flinging && !altFlinging) {
                listener.onScrollActivityChanged(false, false);
                if (scrollBarAlpha > 0f) {
                    lastScrollAt = SystemClock.uptimeMillis();
                    postDelayed(fadeTick, SCROLLBAR_HOLD_MS);
                }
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
        alt.cancelSettle();
        removeCallbacks(altSettleTick);
        removeCallbacks(altSettleFinishWatchdog);
    }

    private void resetAltSmoothState() {
        cancelAltFling();
        cancelAltSettle();
        alt.reset();
    }

    private void snapAltToRestBeforeTap() {
        cancelAltSettle();
        int send = alt.snapToRestBeforeTap(lineSpacing());
        if (send != 0) {
            sendAltScrollSteps(send);
        }
        invalidate();
    }

    /**
     * Smoothly and monotonically settles any sub-row offset onto an integer row when the
     * user releases or a fling finishes. Never bounces; sends any finishing step only after
     * reaching the target row so live Vim syncs with zero visible jump.
     */
    private void startAltSettle(boolean fromFling) {
        removeCallbacks(altSettleTick);
        removeCallbacks(altSettleFinishWatchdog);
        if (!alt.beginSettle(lineSpacing(), fromFling, SystemClock.uptimeMillis())) {
            invalidate();
            return;
        }
        postOnAnimation(altSettleTick);
    }

    private void advanceAltSmoothScroll(float distanceY) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || Math.abs(distanceY) < 0.001f) return;
        removeCallbacks(altSettleTick);
        removeCallbacks(altSettleFinishWatchdog);
        int clicks = alt.advanceScroll(em, distanceY, lineSpacing(), altFlinging, SystemClock.uptimeMillis());
        if (clicks != 0) {
            sendAltScrollSteps(clicks);
        }
        invalidate();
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

    private static void copyRow(TerminalRow dst, TerminalRow src, int cols) {
        dst.clear(DEFAULT_STYLE);
        dst.copyInterval(src, 0, cols, 0);
    }

    private static TerminalRow cloneRow(TerminalRow src, int cols) {
        TerminalRow copy = new TerminalRow(cols, DEFAULT_STYLE);
        copyRow(copy, src, cols);
        return copy;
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
                    boolean eq = rowsMatchForScroll(curRows[r], prev[r + k], r, r + k, rows, cols);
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
            // Expand across changed or blank editor rows (never mistake a blank line or '@@@'
            // for a pinned bottom statusline); only keep unchanged distinct status/cmdline pinned.
            while (regionBot < rows - 1
                    && (!rowsEqual(curRows[regionBot], prev[regionBot], cols) || !isDistinctContentRow(curRows[regionBot]))) {
                regionBot++;
            }
        } else {
            int s = -bestK;
            regionTop = Math.max(0, bestTop - s);
            while (regionTop > 0 && !rowsEqual(curRows[regionTop - 1], prev[regionTop - 1], cols)) {
                regionTop--;
            }
            regionBot = Math.min(rows, bestBot + 1);
            while (regionBot < rows - 1
                    && (!rowsEqual(curRows[regionBot], prev[regionBot], cols) || !isDistinctContentRow(curRows[regionBot]))) {
                regionBot++;
            }
        }
        if (regionBot - regionTop < 4) return null;
        return new AltScrollMatch(bestK, regionTop, regionBot);
    }

    private static boolean rowsMatchForScroll(TerminalRow curRow, TerminalRow prevRow,
                                              int curIdx, int prevIdx, int rows, int cols) {
        if (rowsEqual(curRow, prevRow, cols)) return true;
        if (curIdx <= 1 || prevIdx <= 1) {
            if (rowsMatchIgnoringSmoothPrefix(curRow, prevRow) || rowsMatchIgnoringSmoothPrefix(prevRow, curRow)) {
                return true;
            }
        }
        if (curIdx >= rows - 3 || prevIdx >= rows - 3) {
            if (rowsMatchIgnoringLastlineSuffix(curRow, prevRow) || rowsMatchIgnoringLastlineSuffix(prevRow, curRow)) {
                return true;
            }
        }
        return false;
    }

    static int findSmoothScrollPrefixEnd(TerminalRow row) {
        int used = row.getSpaceUsed();
        char[] t = row.mText;
        int limit = Math.min(used - 3, 12);
        for (int i = 0; i <= limit; i++) {
            if (t[i] == '<' && t[i + 1] == '<' && t[i + 2] == '<') {
                return i + 3;
            }
            char c = t[i];
            if (c != ' ' && (c < '0' || c > '9')) break;
        }
        return -1;
    }

    static boolean rowsMatchIgnoringSmoothPrefix(TerminalRow withPrefix, TerminalRow clean) {
        int start = findSmoothScrollPrefixEnd(withPrefix);
        if (start < 0) return false;
        int ua = trimmedEnd(withPrefix);
        int ub = trimmedEnd(clean);
        if (ua != ub || ua - start < 3) return false;
        char[] ta = withPrefix.mText;
        char[] tb = clean.mText;
        for (int i = start; i < ua; i++) {
            if (ta[i] != tb[i]) return false;
        }
        return true;
    }

    static int findLastlineSuffixStart(TerminalRow row) {
        int end = trimmedEnd(row);
        char[] t = row.mText;
        if (end >= 3 && t[end - 3] == '@' && t[end - 2] == '@' && t[end - 1] == '@') {
            return end - 3;
        }
        return -1;
    }

    static boolean rowsMatchIgnoringLastlineSuffix(TerminalRow withSuffix, TerminalRow clean) {
        int stop = findLastlineSuffixStart(withSuffix);
        if (stop < 4) return false;
        int ub = trimmedEnd(clean);
        if (ub < stop) return false;
        char[] ta = withSuffix.mText;
        char[] tb = clean.mText;
        for (int i = 0; i < stop; i++) {
            if (ta[i] != tb[i]) return false;
        }
        return true;
    }

    private static int trimmedEnd(TerminalRow row) {
        int end = row.getSpaceUsed();
        char[] t = row.mText;
        while (end > 0 && (t[end - 1] == ' ' || t[end - 1] == '\0')) end--;
        return end;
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

    private void schedulePendingLongPress(float x, float y, int sendSteps) {
        pendingLongPress = true;
        pendingLongPressX = x;
        pendingLongPressY = y;
        pendingLongPressDir = Integer.signum(sendSteps);
        pendingLongPressRemaining = Math.abs(sendSteps);
        ignoreUntilUp = true;
        removeCallbacks(pendingLongPressFallback);
        postDelayed(pendingLongPressFallback, 120L);
    }

    private void cancelPendingLongPress() {
        if (!pendingLongPress) return;
        pendingLongPress = false;
        pendingLongPressRemaining = 0;
        pendingLongPressDir = 0;
        removeCallbacks(pendingLongPressFallback);
    }

    private void completePendingLongPress() {
        if (!pendingLongPress) return;
        float x = pendingLongPressX;
        float y = pendingLongPressY;
        cancelPendingLongPress();
        tryStartTextSelectionAt(x, y);
    }

    private boolean tryStartTextSelectionAt(float x, float adjustedY) {
        TerminalEmulator em = view.mEmulator;
        if (em == null || view.mRenderer == null) return false;
        float fontWidth = view.mRenderer.getFontWidth();
        int linePx = lineSpacing();
        if (fontWidth <= 0f || linePx <= 0) return false;

        int topOff = cachedTopOffset;
        if (x < 0f || adjustedY < topOff) return false;

        int col = (int) Math.floor(x / fontWidth);
        int visualRow = (int) Math.floor((adjustedY - topOff) / (double) linePx);
        if (col < 0 || col >= em.mColumns) return false;

        boolean altBuf = em.isAlternateBufferActive();
        int topRow = altBuf ? 0 : view.getTopRow();
        int bufRow = topRow + visualRow;
        if (altBuf && (visualRow < 0 || visualRow >= em.mRows)) return false;
        if (!hasSelectableTextAt(em.getScreen(), em.mRows, em.mColumns, bufRow, col)) {
            return false;
        }

        // Pin synthetic event to the exact center of the validated cell so Termux's
        // getColumnAndRow(event, true) resolves to the identical (col, bufRow).
        float cellCenterX = (col + 0.5f) * fontWidth;
        float cellCenterY = topOff + (visualRow + 0.5f) * linePx;
        long now = SystemClock.uptimeMillis();
        MotionEvent synthetic = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cellCenterX, cellCenterY, 0);
        ignoreUntilUp = true;
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        view.startTextSelectionMode(synthetic);
        synthetic.recycle();
        hookSelectionHandles();
        syncCurrentSelectionHandles();
        invalidate();
        return true;
    }

    /**
     * Returns true iff the exact terminal cell {@code (externalRow, col)} contains a visible
     * non-whitespace glyph (including either half of a wide CJK/emoji glyph). Returns false for
     * blank/unwritten cells, spaces, or out-of-bounds coordinates.
     */
    static boolean hasSelectableTextAt(TerminalBuffer screen, int screenRows, int cols,
                                       int externalRow, int col) {
        if (screen == null || screenRows <= 0 || cols <= 0) return false;
        if (col < 0 || col >= cols) return false;
        int minRow = -screen.getActiveTranscriptRows();
        if (externalRow < minRow || externalRow >= screenRows) return false;

        int internalRow = screen.externalToInternalRow(externalRow);
        TerminalRow row = screen.allocateFullLineIfNecessary(internalRow);
        if (row == null) return false;
        char[] text = row.mText;
        int used = row.getSpaceUsed();
        int curCol = 0;
        int i = 0;
        while (i < used && curCol <= col) {
            int cp = Character.codePointAt(text, i, used);
            i += Character.charCount(cp);
            int w = WcWidth.width(cp);
            if (w <= 0) continue;
            if (col >= curCol && col < curCol + w) {
                return cp != 0 && cp != ' ' && !Character.isWhitespace(cp) && !Character.isSpaceChar(cp);
            }
            curCol += w;
        }
        return false;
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
            syncCurrentSelectionHandles();
            invalidate();
            return handled;
        });
    }

    private void syncCurrentSelectionHandles() {
        if (!view.isSelectingText()) return;
        TerminalEmulator em = view.mEmulator;
        if (em == null) return;
        if (isAltOrMouseMode(em) && alt.regionValid) {
            int linePx = lineSpacing();
            float topY = cachedTopOffset + alt.regionTop * (float) linePx;
            float botY = Math.min(getHeight(), cachedTopOffset + alt.regionBot * (float) linePx);
            syncSelectionHandles(alt.currentDrawShiftY(linePx), topY, botY);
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

            if (pendingLongPress) {
                if (alt.expectsCursor && !em.isCursorEnabled()) {
                    return;
                }
                AltScrollMatch m = detectScrollShift(
                        alt.prevRows, em.getScreen(), em.mRows, em.mColumns, pendingLongPressDir);
                alt.capturePrevSnapshot(em);
                view.onScreenUpdated();
                invalidate();
                if (m != null && Integer.signum(m.shift) == pendingLongPressDir) {
                    pendingLongPressRemaining -= Math.abs(m.shift);
                    if (pendingLongPressRemaining <= 0) {
                        completePendingLongPress();
                    }
                }
                return;
            }

            int linePx = lineSpacing();
            AltSmoothEngine.ScreenUpdateOutcome outcome = alt.onScreenUpdated(
                    em, linePx, touching, altFlinging, SystemClock.uptimeMillis());
            if (outcome.deferred) {
                return;
            }
            if (outcome.selectionRowDelta != 0 && view.isSelectingText()) {
                shiftSelectionRowsBy(outcome.selectionRowDelta);
            }
            if (!alt.settlingFinish) {
                removeCallbacks(altSettleFinishWatchdog);
            }
            if (outcome.clicksToSend != 0) {
                sendAltScrollSteps(outcome.clicksToSend);
                if (alt.settlingFinish) {
                    removeCallbacks(altSettleFinishWatchdog);
                    postDelayed(altSettleFinishWatchdog, ALT_SETTLE_FINISH_WATCHDOG_MS);
                }
            }
            if (!alt.isVisualOverlayActive(linePx, touching, altFlinging)) {
                view.onScreenUpdated();
            }
            if (outcome.shouldInvalidate) {
                invalidate();
            }
            return;
        }
        view.onScreenUpdated();
        if (alt.regionValid || alt.topCount > 0 || alt.botCount > 0 || Math.abs(alt.shiftY) > 0.01f) {
            resetAltSmoothState();
        }
        cancelPendingLongPress();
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
        notifyScrollListener();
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
        if (showBar && isMainScrolledUp()) {
            listener.onScrollActivityChanged(touching || flinging, true);
        }
        invalidate();
    }

    private boolean isMainScrolledUp() {
        return !followBottom && !animatingToBottom && scrollY < -lineSpacing() * 0.35f;
    }

    private void notifyScrollListener() {
        int linePx = lineSpacing();
        boolean up = isMainScrolledUp();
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
        cancelPendingLongPress();
        cancelScrollAnim();
        resetAltSmoothState();
        touching = false;
        removeCallbacks(fadeTick);
        super.onDetachedFromWindow();
    }

    @Override public void onDescendantInvalidated(View child, View target) {
        super.onDescendantInvalidated(child, target);
        if (view.getTopRow() < 0 || scrollBarAlpha > 0.01f || view.isSelectingText()
                || (isAltOrMouseModeSafe() && alt.isVisualOverlayActive(lineSpacing(), touching, altFlinging))) {
            invalidate();
        }
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        TerminalEmulator em = view.mEmulator;
        if (em != null && view.mRenderer != null && isAltOrMouseMode(em)
                && alt.isVisualOverlayActive(lineSpacing(), touching, altFlinging)) {
            float drawShiftY = alt.currentDrawShiftY(lineSpacing());
            if (renderAltSubPixel(canvas, em, drawShiftY)) {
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
        int regTop = Math.max(0, Math.min(origRows - 1, alt.regionTop));
        int regBot = Math.max(regTop + 1, Math.min(origRows, alt.regionBot));
        int visRows = regBot - regTop;
        if (!ensureCompositeBuffers(origRows, cols)) return false;

        int linePx = lineSpacing();
        int topOff = cachedTopOffset;
        int hostW = getWidth();
        int hostH = getHeight();
        int firstV = (int) Math.floor(-drawShiftY / (double) linePx);
        float fracShiftY = drawShiftY + firstV * (float) linePx; // in (-linePx, 0]
        int drawCount = Math.min(altCompositeRows, visRows + 1);

        boolean usePrevSnapshot = alt.midRedraw && alt.prevRows != null
                && alt.prevRowCount == origRows && alt.prevCols == cols;
        TerminalBuffer liveScreen = em.getScreen();
        int origCursorRow = em.getCursorRow();
        int renderCursorRow = usePrevSnapshot ? alt.prevCursorRow : origCursorRow;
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
                    src = idx < alt.topCount ? alt.topBuf[idx] : altEmptyRow;
                } else if (v < visRows) {
                    if (usePrevSnapshot) {
                        src = (v == 0 && alt.cleanLiveTop != null) ? alt.cleanLiveTop
                                : (v == visRows - 1 && alt.cleanLiveBot != null) ? alt.cleanLiveBot
                                : alt.prevRows[regTop + v];
                    } else if (v == 0 && alt.cleanLiveTop != null) {
                        src = alt.cleanLiveTop;
                    } else if (v == visRows - 1 && alt.cleanLiveBot != null) {
                        src = alt.cleanLiveBot;
                    } else {
                        src = rowAt(liveScreen, regTop + v);
                    }
                } else {
                    int idx = v - visRows;
                    src = idx < alt.botCount ? alt.botBuf[idx] : altEmptyRow;
                }
                compLines[i] = src;
            }

            float viewportTopY = topOff + regTop * (float) linePx;
            float viewportBotY = Math.min(hostH, topOff + regBot * (float) linePx);

            // 1. Pinned top band (e.g. tabline), if any.
            if (regTop > 0) {
                for (int r = 0; r < regTop; r++) {
                    pinLines[r] = usePrevSnapshot ? alt.prevRows[r] : rowAt(liveScreen, r);
                }
                fEmScreen.set(em, altPinnedBuf);
                em.mRows = regTop;
                fEmCursorRow.setInt(em, (renderCursorRow >= 0 && renderCursorRow < regTop) ? renderCursorRow : -1);
                int sTop = canvas.save();
                canvas.clipRect(0f, 0f, hostW, viewportTopY);
                view.mRenderer.render(em, canvas, 0, -1, -1, -1, -1);
                canvas.restoreToCount(sTop);
            }

            // 2. Smoothly translated main viewport (single-pass hardware GPU draw).
            int compCursorRow = (renderCursorRow >= regTop && renderCursorRow < regBot)
                    ? ((renderCursorRow - regTop) - firstV) : -1;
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
                    pinLines[i] = usePrevSnapshot ? alt.prevRows[regBot + i] : rowAt(liveScreen, regBot + i);
                }
                fEmScreen.set(em, altPinnedBuf);
                em.mRows = botCount;
                fEmCursorRow.setInt(em, (renderCursorRow >= regBot && renderCursorRow < origRows)
                        ? (renderCursorRow - regBot) : -1);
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
