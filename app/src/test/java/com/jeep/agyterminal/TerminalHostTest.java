package com.jeep.agyterminal;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.WcWidth;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
        assertEquals(-5, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 12, 1, 7));
        assertEquals(0, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 12, 1, 30));
        assertEquals(5, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 7, 1, 30));
        assertEquals(0, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 12, 0, 3));
        assertEquals(0, TerminalHost.computeTapCursorDelta(buf, 5, 40, 1, 12, 2, 3));
    }

    @Test
    public void wrappedCjkLineExactCharacterSteps() {
        TerminalBuffer buf = new TerminalBuffer(36, 6, 6);
        writeText(buf, 2, 0, "root@my-debian:~# 男男女女牛奶你男男");
        buf.setLineWrap(2);
        writeText(buf, 3, 0, "女女京津冀牛奶");

        assertEquals(-5, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 14, 3, 4));
        assertEquals(-5, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 14, 3, 5));
        assertEquals(-12, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 14, 2, 26));
        assertEquals(-12, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 14, 2, 27));
        assertEquals(5, TerminalHost.computeTapCursorDelta(buf, 6, 36, 3, 4, 3, 28));
        assertEquals(7, TerminalHost.computeTapCursorDelta(buf, 6, 36, 2, 26, 3, 4));
    }

    @Test
    public void oddWidthWideCharWrapPaddingSkipped() {
        TerminalBuffer buf = new TerminalBuffer(5, 4, 4);
        writeText(buf, 0, 0, "abcd");
        buf.setLineWrap(0);
        writeText(buf, 1, 0, "中");

        assertEquals(-2, TerminalHost.computeTapCursorDelta(buf, 4, 5, 1, 2, 0, 3));
        assertEquals(-5, TerminalHost.computeTapCursorDelta(buf, 4, 5, 1, 2, 0, 0));
    }

    @Test
    public void trailingSpacesBeforeCursorAreNavigable() {
        TerminalBuffer buf = new TerminalBuffer(20, 3, 3);
        writeText(buf, 0, 0, "ls");
        assertEquals(-2, TerminalHost.computeTapCursorDelta(buf, 3, 20, 0, 5, 0, 3));
    }

    @Test
    public void hasSelectableTextAtRejectsWhitespaceAndAir() {
        int rows = 10, cols = 40;
        TerminalBuffer buf = new TerminalBuffer(cols, rows, rows);
        writeText(buf, 2, 0, "    void");
        writeText(buf, 4, 0, "        term_rgb_color(T_8F, rgb);");
        writeText(buf, 5, 0, "  你好 world");

        for (int c = 0; c < 4; c++) {
            assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, c));
        }
        for (int c = 4; c <= 7; c++) {
            assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, c));
        }
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 2, 8));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 3, 0));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 4, 7));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 4, 8));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 1));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 2));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 3));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 4));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 5));
        assertFalse(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 6));
        assertTrue(TerminalHost.hasSelectableTextAt(buf, rows, cols, 5, 7));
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

        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 0));
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 1));
        assertTrue(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 2));
        assertTrue(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 6));
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -2, 7));
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -1, 0));
        assertFalse(TerminalHost.hasSelectableTextAt(screen, screenRows, cols, -screen.getActiveTranscriptRows() - 1, 0));
    }
}
