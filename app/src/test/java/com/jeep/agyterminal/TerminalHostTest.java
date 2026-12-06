package com.jeep.agyterminal;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TerminalHostTest {

    private static void writeText(TerminalBuffer buf, int row, int startCol, String s) {
        int col = startCol;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            buf.setChar(col, row, cp, 0L);
            col += Math.max(0, WcWidth.width(cp));
        }
    }

    @Test
    public void asciiSingleLineMoveLeftRightAndPastEnd() {
        TerminalBuffer buf = new TerminalBuffer(40, 5, 5);
        writeText(buf, 1, 0, "$ echo hello");
        // cursor after 'o' at col 12
        assertEquals(-5, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 12, 1, 7)); // on 'h'
        assertEquals(0, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 12, 1, 30)); // past end while at end
        // cursor on 'h' at col 7, tap past end -> jumps to col 12 (+5)
        assertEquals(5, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 7, 1, 30));
        // tap outside current line -> ignored
        assertEquals(0, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 12, 0, 3));
        assertEquals(0, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 12, 2, 3));
    }

    @Test
    public void wrappedCjkLineExactCharacterSteps() {
        // Exact layout from user's screenshot: 36 columns
        // Row 2 (wrapped): "root@my-debian:~# " (18 cols) + "男男女女牛奶你男男" (9 CJK = 18 cols)
        // Row 3:           "女女京津冀牛奶" (7 CJK = 14 cols), cursor at col 14
        TerminalBuffer buf = new TerminalBuffer(36, 6, 6);
        writeText(buf, 2, 0, "root@my-debian:~# 男男女女牛奶你男男");
        buf.setLineWrap(2);
        writeText(buf, 3, 0, "女女京津冀牛奶");

        // Tap left or right half of '京' (cols 4, 5 on row 3) -> 5 chars left from col 14
        assertEquals(-5, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 14, 3, 4));
        assertEquals(-5, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 14, 3, 5));

        // Tap '牛' on row 2 (cols 26, 27) -> 7 on row 3 + 5 on row 2 = 12 chars left
        assertEquals(-12, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 14, 2, 26));
        assertEquals(-12, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 14, 2, 27));

        // Cursor on '京' (row 3, col 4), tap blank space at end of row 3 -> 5 chars right
        assertEquals(5, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 4, 3, 28));

        // Cursor on '牛' (row 2, col 26), tap '京' (row 3, col 4) -> 7 chars right
        assertEquals(7, TerminalHost.computeTapCursorDelta(buf, 6, 36, 2, 26, 3, 4));
    }

    @Test
    public void oddWidthWideCharWrapPaddingSkipped() {
        // 5 columns: row 0 has "abcd" (cols 0..3) + padding space (col 4), wrapped because '中' (width 2) wrapped to row 1 col 0
        TerminalBuffer buf = new TerminalBuffer(5, 4, 4);
        writeText(buf, 0, 0, "abcd");
        buf.setLineWrap(0);
        writeText(buf, 1, 0, "中");

        // Cursor after '中' at (1, 2): tapping 'd' at (0, 3) should be -2 ('中' then 'd'), NOT -3
        assertEquals(-2, TerminalHost.computeTapCursorDelta(buf, 4, 5, 1, 2, 0, 3));
        // Tapping 'a' at (0, 0) should be -5
        assertEquals(-5, TerminalHost.computeTapCursorDelta(buf, 4, 5, 1, 2, 0, 0));
    }

    @Test
    public void trailingSpacesBeforeCursorAreNavigable() {
        TerminalBuffer buf = new TerminalBuffer(20, 3, 3);
        writeText(buf, 0, 0, "ls");
        // User typed 3 trailing spaces so cursor is at col 5
        assertEquals(-2, TerminalHost.computeTapCursorDelta(buf, 3, 20, 0, 5, 0, 3));
    }

    private static TerminalRow[] snapshot(TerminalBuffer buf, int rows, int cols) {
        TerminalRow[] out = new TerminalRow[rows];
        for (int r = 0; r < rows; r++) {
            out[r] = new TerminalRow(cols, TerminalHost.DEFAULT_STYLE);
            TerminalRow src = buf.allocateFullLineIfNecessary(buf.externalToInternalRow(r));
            out[r].copyInterval(src, 0, cols, 0);
        }
        return out;
    }

    private static TerminalBuffer makeVimScreen(int rows, int cols, int startLine, String tabline, String statusline) {
        TerminalBuffer buf = new TerminalBuffer(cols, rows, rows);
        int top = tabline != null ? 1 : 0;
        int bot = statusline != null ? rows - 1 : rows;
        if (tabline != null) writeText(buf, 0, 0, tabline);
        for (int r = top; r < bot; r++) {
            int ln = startLine + (r - top);
            writeText(buf, r, 0, "line " + ln + " code_content_" + (ln * 7));
        }
        if (statusline != null) writeText(buf, rows - 1, 0, statusline);
        return buf;
    }

    @Test
    public void detectScrollShiftDownAndUpWithStatusline() {
        int rows = 20, cols = 40;
        TerminalBuffer before = makeVimScreen(rows, cols, 10, null, "-- INSERT --   15,4   2%");
        TerminalRow[] prev = snapshot(before, rows, cols);

        // Scroll down 1 row: viewport rows 0..18 shift up by 1, row 19 stays pinned statusline.
        TerminalBuffer afterDown1 = makeVimScreen(rows, cols, 11, null, "-- INSERT --   16,4   2%");
        TerminalHost.AltScrollMatch mDown1 = TerminalHost.detectScrollShift(prev, afterDown1, rows, cols, 1);
        assertNotNull(mDown1);
        assertEquals(1, mDown1.shift);
        assertEquals(0, mDown1.regionTop);
        assertEquals(19, mDown1.regionBot);

        // Scroll down 3 rows (e.g. fast fling or default Vim ver:3).
        TerminalBuffer afterDown3 = makeVimScreen(rows, cols, 13, null, "-- INSERT --   18,4   2%");
        TerminalHost.AltScrollMatch mDown3 = TerminalHost.detectScrollShift(prev, afterDown3, rows, cols, 1);
        assertNotNull(mDown3);
        assertEquals(3, mDown3.shift);
        assertEquals(0, mDown3.regionTop);
        assertEquals(19, mDown3.regionBot);

        // Scroll up 1 row: viewport rows 0..18 shift down by 1, row 19 stays pinned statusline.
        TerminalBuffer afterUp1 = makeVimScreen(rows, cols, 9, null, "-- INSERT --   14,4   2%");
        TerminalHost.AltScrollMatch mUp1 = TerminalHost.detectScrollShift(prev, afterUp1, rows, cols, -1);
        assertNotNull(mUp1);
        assertEquals(-1, mUp1.shift);
        assertEquals(0, mUp1.regionTop);
        assertEquals(19, mUp1.regionBot);
    }

    @Test
    public void detectScrollShiftPinsTablineAndStatusline() {
        int rows = 20, cols = 40;
        TerminalBuffer before = makeVimScreen(rows, cols, 50, " [1] term.c  [2] move.c ", "term.c   55,1   5%");
        TerminalRow[] prev = snapshot(before, rows, cols);

        TerminalBuffer after = makeVimScreen(rows, cols, 52, " [1] term.c  [2] move.c ", "term.c   57,1   5%");
        TerminalHost.AltScrollMatch m = TerminalHost.detectScrollShift(prev, after, rows, cols, 1);
        assertNotNull(m);
        assertEquals(2, m.shift);
        assertEquals(1, m.regionTop);
        assertEquals(19, m.regionBot);
    }

    @Test
    public void detectScrollShiftRejectsNoScrollInsertTypingAndTildeEof() {
        int rows = 20, cols = 40;
        // 1. Insert mode typing on 1 line (no scroll) -> must return null!
        TerminalBuffer before = makeVimScreen(rows, cols, 10, null, "-- INSERT --   15,4   2%");
        TerminalRow[] prev = snapshot(before, rows, cols);
        TerminalBuffer edited = makeVimScreen(rows, cols, 10, null, "-- INSERT --   15,9   2%");
        writeText(edited, 5, 0, "EDITED LINE IN INSERT MODE");
        assertNull(TerminalHost.detectScrollShift(prev, edited, rows, cols, 1));

        // 2. Short 4-line file padded with '~' at EOF (didn't scroll) -> must return null!
        TerminalBuffer shortBuf = new TerminalBuffer(cols, rows, rows);
        for (int r = 0; r < 4; r++) writeText(shortBuf, r, 0, "short line " + r);
        for (int r = 4; r < rows - 1; r++) writeText(shortBuf, r, 0, "~");
        writeText(shortBuf, rows - 1, 0, "1,1 All");
        TerminalRow[] shortPrev = snapshot(shortBuf, rows, cols);
        assertNull(TerminalHost.detectScrollShift(shortPrev, shortBuf, rows, cols, 1));
    }

    @Test
    public void detectScrollShiftKeepsRegionBotStableAcrossVimAtAtAtWrap() {
        int rows = 20, cols = 40;
        TerminalBuffer before = makeVimScreen(rows, cols, 10, null, "10,1   1%");
        // Simulate Vim showing '@@@' on bottom editor row 18 before scrolling
        before.allocateFullLineIfNecessary(before.externalToInternalRow(18)).clear(TerminalHost.DEFAULT_STYLE);
        writeText(before, 18, 0, "@@@");
        TerminalRow[] prev = snapshot(before, rows, cols);

        // After scrolling down 1 row, row 17 gets expanded wrapped text (doesn't match prev[18]='@@@')
        // and row 18 gets next line; regionBot must STILL stay 19 (never shrink to 18!).
        TerminalBuffer after = makeVimScreen(rows, cols, 11, null, "11,1   1%");
        TerminalHost.AltScrollMatch m = TerminalHost.detectScrollShift(prev, after, rows, cols, 1);
        assertNotNull(m);
        assertEquals(1, m.shift);
        assertEquals(0, m.regionTop);
        assertEquals(19, m.regionBot);
    }

    private static TerminalEmulator newAltEmulator(int rows, int cols) {
        TerminalOutput out = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {}
        };
        TerminalSessionClient client = new TerminalSessionClient() {
            @Override public void onTextChanged(TerminalSession s) {}
            @Override public void onTitleChanged(TerminalSession s) {}
            @Override public void onSessionFinished(TerminalSession s) {}
            @Override public void onCopyTextToClipboard(TerminalSession s, String t) {}
            @Override public void onPasteTextFromClipboard(TerminalSession s) {}
            @Override public void onBell(TerminalSession s) {}
            @Override public void onColorsChanged(TerminalSession s) {}
            @Override public void onTerminalCursorStateChange(boolean st) {}
            @Override public Integer getTerminalCursorStyle() { return null; }
            @Override public void logError(String a, String b) {}
            @Override public void logWarn(String a, String b) {}
            @Override public void logInfo(String a, String b) {}
            @Override public void logDebug(String a, String b) {}
            @Override public void logVerbose(String a, String b) {}
            @Override public void logStackTraceWithMessage(String a, String b, Exception e) {}
            @Override public void logStackTrace(String a, Exception e) {}
        };
        TerminalEmulator em = new TerminalEmulator(out, cols, rows, 0, 0, 100, client);
        // Enter alternate screen + SGR mouse mode
        byte[] enterAlt = "\u001b[?1049h\u001b[?1000h\u001b[?1006h\u001b[?25h".getBytes(StandardCharsets.UTF_8);
        em.append(enterAlt, enterAlt.length);
        return em;
    }

    private static void renderFakeVimScreen(TerminalEmulator em, int startLine, int rows, int cols,
                                            boolean withSmoothPrefix, boolean withAtAtAt) {
        StringBuilder sb = new StringBuilder();
        sb.append("\u001b[?25l");
        for (int r = 0; r < rows - 1; r++) {
            int ln = startLine + r;
            String text = "line_" + String.format("%04d", ln) + " struct_field_value_" + (ln * 13);
            if (text.length() > cols) text = text.substring(0, cols);
            if (r == 0 && withSmoothPrefix && text.length() >= 6) {
                text = "<<<" + text.substring(3);
            }
            if (r == rows - 2 && withAtAtAt && text.length() >= 8) {
                text = text.substring(0, text.length() - 3) + "@@@";
            }
            sb.append("\u001b[").append(r + 1).append(";1H").append(text).append("\u001b[K");
        }
        sb.append("\u001b[").append(rows).append(";1H-- INSERT --   ").append(startLine + 5).append(",14   5%\u001b[K");
        sb.append("\u001b[6;10H\u001b[?25h");
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        em.append(bytes, bytes.length);
    }

    @Test
    public void altSmoothEngineZeroPingPongAndLocked120HzContinuity() {
        int rows = 34, cols = 38, linePx = 85;
        TerminalEmulator em = newAltEmulator(rows, cols);
        int liveTop = 100;
        renderFakeVimScreen(em, liveTop, rows, cols, false, false);

        TerminalHost.AltSmoothEngine eng = new TerminalHost.AltSmoothEngine();
        eng.onTouchDown(em);

        long now = 1000L;
        int reverseClicksDuringDown = 0;
        int reverseClicksDuringUp = 0;
        float expectedVisualPx = liveTop * (float) linePx;
        int pendingVimClicks = 0;
        long vimReplyAt = Long.MAX_VALUE;

        // 1. Continuous 120Hz drag + fling DOWN for 80 frames (~667ms, ~1600px)
        for (int f = 0; f < 80; f++) {
            now += 8L;
            // Deliver Vim reply with realistic 3ms latency BEFORE draw if due
            if (pendingVimClicks != 0 && now >= vimReplyAt) {
                liveTop += pendingVimClicks;
                pendingVimClicks = 0;
                vimReplyAt = Long.MAX_VALUE;
                renderFakeVimScreen(em, liveTop, rows, cols, (liveTop % 3) != 0, (liveTop % 4) == 0);
                TerminalHost.AltSmoothEngine.ScreenUpdateOutcome out = eng.onScreenUpdated(em, linePx, true, false, now - 5L);
                assertFalse(out.deferred);
                if (out.clicksToSend < 0) reverseClicksDuringDown++;
                if (out.clicksToSend != 0) {
                    pendingVimClicks += out.clicksToSend;
                    vimReplyAt = now - 2L;
                }
            }

            float dy = (f < 20) ? 14.5f : 26.0f; // slow drag -> fast drag
            int clicks = eng.advanceScroll(em, dy, linePx, f >= 20, now);
            if (clicks < 0) reverseClicksDuringDown++;
            if (clicks != 0) {
                pendingVimClicks += clicks;
                vimReplyAt = now + 3L;
            }
            expectedVisualPx += dy;

            // After frame 1 initial prefetch arrives, EVERY SINGLE FRAME must match finger to < 0.01px!
            if (f >= 2) {
                float actualVisualPx = liveTop * (float) linePx - eng.currentDrawShiftY(linePx);
                assertEquals("Frame " + f + " stalled or jumped!", expectedVisualPx, actualVisualPx, 0.01f);
            }
        }
        assertEquals("MUST NEVER send UP clicks during DOWN scroll!", 0, reverseClicksDuringDown);
        assertEquals(1, eng.rowsPerClick);

        // 2. Smoothly reverse direction and scroll UP for 80 frames
        for (int f = 0; f < 80; f++) {
            now += 8L;
            if (pendingVimClicks != 0 && now >= vimReplyAt) {
                liveTop += pendingVimClicks;
                pendingVimClicks = 0;
                vimReplyAt = Long.MAX_VALUE;
                renderFakeVimScreen(em, liveTop, rows, cols, (liveTop % 3) != 0, (liveTop % 4) == 0);
                TerminalHost.AltSmoothEngine.ScreenUpdateOutcome out = eng.onScreenUpdated(em, linePx, true, false, now - 5L);
                assertFalse(out.deferred);
                if (out.clicksToSend > 0) reverseClicksDuringUp++;
                if (out.clicksToSend != 0) {
                    pendingVimClicks += out.clicksToSend;
                    vimReplyAt = now - 2L;
                }
            }

            float dy = -22.0f;
            int clicks = eng.advanceScroll(em, dy, linePx, true, now);
            if (clicks > 0) reverseClicksDuringUp++;
            if (clicks != 0) {
                pendingVimClicks += clicks;
                vimReplyAt = now + 3L;
            }
            expectedVisualPx += dy;
            float actualVisualPx = liveTop * (float) linePx - eng.currentDrawShiftY(linePx);
            assertEquals("Up frame " + f + " stalled or jumped!", expectedVisualPx, actualVisualPx, 0.01f);
        }
        assertEquals("MUST NEVER send DOWN clicks during UP scroll!", 0, reverseClicksDuringUp);

        // 3. Release & settle while an in-flight shift arrives mid-settle -> ZERO visual jump!
        assertTrue(eng.beginSettle(linePx, true, now));
        float prevVisual = liveTop * (float) linePx - eng.currentDrawShiftY(linePx);
        for (int step = 1; step <= 14; step++) {
            now += 8L;
            if (pendingVimClicks != 0 && now >= vimReplyAt) {
                liveTop += pendingVimClicks;
                pendingVimClicks = 0;
                vimReplyAt = Long.MAX_VALUE;
                renderFakeVimScreen(em, liveTop, rows, cols, false, false);
                eng.onScreenUpdated(em, linePx, false, false, now - 4L);
            }
            float t = Math.min(1f, (now - eng.settleStartMs) / (float) TerminalHost.AltSmoothEngine.SETTLE_DURATION_MS);
            float eased = 1f - (1f - t) * (1f - t);
            int res = eng.stepSettle(now, eased, linePx);
            float curVisual = liveTop * (float) linePx - eng.currentDrawShiftY(linePx);
            // Settle must NEVER jump by more than 40px in a single frame
            assertTrue("Settle jumped: " + prevVisual + " -> " + curVisual, Math.abs(curVisual - prevVisual) < 40f);
            prevVisual = curVisual;
            if (res == Integer.MIN_VALUE) break;
            if (res != 0) {
                pendingVimClicks += res;
                vimReplyAt = now + 3L;
                break;
            }
        }
        // Deliver finishing sync step and verify 0.00px jump when landing at shiftY == 0!
        float lockedVisualBeforeFinish = liveTop * (float) linePx - eng.currentDrawShiftY(linePx);
        while (pendingVimClicks != 0) {
            now += 8L;
            liveTop += pendingVimClicks;
            pendingVimClicks = 0;
            renderFakeVimScreen(em, liveTop, rows, cols, false, false);
            TerminalHost.AltSmoothEngine.ScreenUpdateOutcome out = eng.onScreenUpdated(em, linePx, false, false, now);
            if (out.clicksToSend != 0) {
                pendingVimClicks += out.clicksToSend;
            }
        }
        float lockedVisualAfterFinish = liveTop * (float) linePx - eng.currentDrawShiftY(linePx);
        assertEquals("Finishing sync step must have 0.00px jump!", lockedVisualBeforeFinish, lockedVisualAfterFinish, 0.01f);
        assertEquals(0f, eng.shiftY, 0.01f);
        assertFalse(eng.settlingFinish);
    }

    @Test
    public void altSmoothEngineDefersTornMidRedrawFramesAndStripsSmoothMarkers() {
        int rows = 20, cols = 38, linePx = 80;
        TerminalEmulator em = newAltEmulator(rows, cols);
        renderFakeVimScreen(em, 50, rows, cols, false, false);

        TerminalHost.AltSmoothEngine eng = new TerminalHost.AltSmoothEngine();
        eng.onTouchDown(em);
        int clicks = eng.advanceScroll(em, 20f, linePx, false, 100L);
        assertTrue(clicks > 0);

        // Simulate Vim emitting 6-byte hide-cursor chunk (CSI ?25l) + partial half-screen update
        byte[] halfChunk = "\u001b[?25l\u001b[1;1H<<<e_0051 struct_field_value_663\u001b[K".getBytes(StandardCharsets.UTF_8);
        em.append(halfChunk, halfChunk.length);
        assertFalse(em.isCursorEnabled());

        TerminalHost.AltSmoothEngine.ScreenUpdateOutcome deferred = eng.onScreenUpdated(em, linePx, true, false, 102L);
        assertTrue("Half-frame must be deferred!", deferred.deferred);
        assertTrue(eng.midRedraw);

        // Now complete the redraw with CSI ?25h and <<< on row 0
        renderFakeVimScreen(em, 51, rows, cols, true, false);
        assertTrue(em.isCursorEnabled());
        TerminalHost.AltSmoothEngine.ScreenUpdateOutcome complete = eng.onScreenUpdated(em, linePx, true, false, 105L);
        assertFalse(complete.deferred);
        assertFalse(eng.midRedraw);
        assertEquals(1, eng.topCount);
        // cleanLiveTop must hold the original '<<<'-free line_0051 from before the shift!
        assertNotNull("cleanLiveTop must strip <<< marker!", eng.cleanLiveTop);
        String cleanText = new String(eng.cleanLiveTop.mText, 0, eng.cleanLiveTop.getSpaceUsed()).trim();
        assertTrue("Expected clean line_0051, got: " + cleanText, cleanText.startsWith("line_0051"));
    }

    @Test
    public void hasSelectableTextAtRejectsWhitespaceAndAcceptsExactGlyphs() {
        int rows = 8, cols = 40;
        TerminalBuffer buf = new TerminalBuffer(cols, rows, rows);
        writeText(buf, 2, 0, "    void");
        writeText(buf, 4, 0, "        term_rgb_color(T_8F, rgb);");
        writeText(buf, 5, 0, "  你好 world");

        // Leading indentation before "void" is air (cols 0..3)
        for (int c = 0; c < 4; c++) {
            assertFalse("Leading space col " + c + " must not be selectable",
                    TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, c));
        }
        // "void" occupies cols 4..7
        for (int c = 4; c <= 7; c++) {
            assertTrue("Glyph col " + c + " of void must be selectable",
                    TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, c));
        }
        // Trailing air after "void" (cols 8..39)
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, 8));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, 30));

        // Blank row 3 is air everywhere
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 3, 0));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 3, 5));

        // Indentation before term_rgb_color is air; 't' at col 8 is selectable
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 4, 4));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 4, 7));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 4, 8));

        // Wide CJK chars: "  你好 world" -> cols 0..1 space, 2..3 '你', 4..5 '好', 6 space, 7..11 'world'
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 1));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 2));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 3));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 4));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 5));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 6));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 7));

        // Out-of-bounds coordinates are rejected
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, -1));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, cols));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, -1, 4));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, rows, 4));
    }

    @Test
    public void hasSelectableTextAtSupportsScrollbackTranscriptRows() {
        int cols = 20, screenRows = 4;
        TerminalOutput out = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {}
        };
        TerminalSessionClient client = new TerminalSessionClient() {
            @Override public void onTextChanged(TerminalSession s) {}
            @Override public void onTitleChanged(TerminalSession s) {}
            @Override public void onSessionFinished(TerminalSession s) {}
            @Override public void onCopyTextToClipboard(TerminalSession s, String t) {}
            @Override public void onPasteTextFromClipboard(TerminalSession s) {}
            @Override public void onBell(TerminalSession s) {}
            @Override public void onColorsChanged(TerminalSession s) {}
            @Override public void onTerminalCursorStateChange(boolean st) {}
            @Override public Integer getTerminalCursorStyle() { return null; }
            @Override public void logError(String a, String b) {}
            @Override public void logWarn(String a, String b) {}
            @Override public void logInfo(String a, String b) {}
            @Override public void logDebug(String a, String b) {}
            @Override public void logVerbose(String a, String b) {}
            @Override public void logStackTraceWithMessage(String a, String b, Exception e) {}
            @Override public void logStackTrace(String a, Exception e) {}
        };
        TerminalEmulator em = new TerminalEmulator(out, cols, screenRows, 0, 0, 50, client);

        byte[] lines = "  alpha\r\n\r\nbeta\r\ngamma\r\ndelta\r\nepsilon".getBytes(StandardCharsets.UTF_8);
        em.append(lines, lines.length);
        TerminalBuffer screen = em.getScreen();
        assertTrue(screen.getActiveTranscriptRows() >= 2);

        // First line ("  alpha") scrolled into transcript at row -2
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 0));
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 1));
        assertTrue(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 2));
        assertTrue(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 6));
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 7));
        // Second line (blank) at row -1
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -1, 0));
        // Beyond active transcript is out-of-bounds
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -screen.getActiveTranscriptRows() - 1, 0));
    }
}
