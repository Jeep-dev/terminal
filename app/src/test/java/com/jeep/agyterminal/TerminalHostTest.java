package com.jeep.agyterminal;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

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
}
