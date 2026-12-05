package com.jeep.agyterminal;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.WcWidth;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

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

    @Test
    public void parseVimStateDecodesAllFields() {
        TerminalHost.VimState st = TerminalHost.parseVimState(
                "__AGY_VIM__:s,top=1,bot=45,rows=46,os=12,tos=6,vtop=42,jmp=3,up=1,dn=1,ln=35,tot=200,ack=9,crow=14,seq=17");
        assertEquals(1, st.top);
        assertEquals(45, st.bot);
        assertEquals(46, st.rows);
        assertEquals(12, st.overscan);
        assertEquals(6, st.topOverscan);
        assertEquals(42L, st.vtop);
        assertEquals(3, st.jumpId);
        assertEquals(true, st.canUp);
        assertEquals(true, st.canDown);
        assertEquals(35L, st.lineNum);
        assertEquals(200L, st.totalLines);
        assertEquals(9, st.ack);
        assertEquals(14, st.cursorRow);
        assertEquals(17, st.seq);
    }
}
