from pathlib import Path

src = Path("/root/vim-src/src")

def patch_file(rel, old, new):
    p = src / rel
    text = p.read_text()
    assert old in text, f"Target not found in {rel}:\n{old[:120]}"
    assert text.count(old) == 1, f"Target matched multiple times in {rel}"
    p.write_text(text.replace(old, new, 1))
    print(f"Patched {rel}")

# 1. globals.h
patch_file(
    "globals.h",
    "EXTERN int allow_osc_key INIT(= 0);",
    """EXTERN int allow_osc_key INIT(= 0);
EXTERN int agy_smooth_enabled INIT(= FALSE);
EXTERN int agy_smooth_confirmed INIT(= FALSE);
EXTERN int agy_scroll_step INIT(= 0);
EXTERN int agy_force_mouse INIT(= FALSE);"""
)

# 2. proto/term.pro
patch_file(
    "proto/term.pro",
    "void term_set_sync_output(int flags);",
    """void term_set_sync_output(int flags);
int agy_bot_overscan(void);
void agy_emit_hello(void);
void agy_emit_off(void);
void agy_emit_viewport_state(void);"""
)

# 3. term.c: starttermcap -> agy_emit_hello()
patch_file(
    "term.c",
    """\tif (crv_status.tr_progress == STATUS_SENT)
\t    check_for_codes_from_term();
    }
#endif
}""",
    """\tif (crv_status.tr_progress == STATUS_SENT)
\t    check_for_codes_from_term();
    }
#endif
    agy_emit_hello();
}"""
)

# 4. term.c: stoptermcap -> agy_emit_off()
patch_file(
    "term.c",
    """    void
stoptermcap(void)
{
    screen_stop_highlight();""",
    """    void
stoptermcap(void)
{
    agy_emit_off();
    screen_stop_highlight();"""
)

# 5. term.c: check_termcode -> allow ESC[?770 in insert mode + parse CSI ? 770 ... u
patch_file(
    "term.c",
    """\tif (*tp == ESC && !p_ek && (State & MODE_INSERT))
\t    continue;""",
    """\tif (*tp == ESC && !p_ek && (State & MODE_INSERT)
\t\t&& !(len >= 3 && tp[1] == '[' && tp[2] == '?'))
\t    continue;"""
)

patch_file(
    "term.c",
    """#ifdef MSWIN
\t    if (len >= 3 && tp[0] == CSI && tp[1] == KS_EXTRA""",
    """\tif (len >= 3 && tp[0] == ESC && tp[1] == '[' && tp[2] == '?'
\t\t&& (len == 3 || tp[3] == '7'))
\t{
\t    int agy_handled = FALSE;
\t    if (len < 6)
\t    {
\t\tif (STRNCMP(tp, "\\033[?770", (size_t)len) == 0)
\t\t    return -1;
\t    }
\t    else if (STRNCMP(tp, "\\033[?770", 6) == 0)
\t    {
\t\tint k = 6;
\t\twhile (k < len && k < 32 && tp[k] != 'u')
\t\t{
\t\t    if (!((tp[k] >= '0' && tp[k] <= '9') || tp[k] == ';'))
\t\t\tbreak;
\t\t    ++k;
\t\t}
\t\tif (k >= len && k < 32)
\t\t    return -1;
\t\tif (k < len && tp[k] == 'u')
\t\t{
\t\t    char_u *q = tp + 6;
\t\t    int code = (int)getdigits(&q);
\t\t    int a1 = 0, a2 = 0;
\t\t    if (*q == ';')
\t\t    {
\t\t\t++q;
\t\t\ta1 = (int)getdigits(&q);
\t\t    }
\t\t    if (*q == ';')
\t\t    {
\t\t\t++q;
\t\t\ta2 = (int)getdigits(&q);
\t\t    }
\t\t    slen = k + 1;
\t\t    key_name[0] = (int)KS_EXTRA;
\t\t    key_name[1] = (int)KE_IGNORE;
\t\t    if (code == 0 && a1 == 1)
\t\t    {
\t\t\tagy_smooth_confirmed = TRUE;
\t\t\tif (curwin != NULL)
\t\t\t    curwin->w_p_sms = TRUE;
\t\t\tredraw_all_later(UPD_CLEAR);
\t\t    }
\t\t    else if (code == 1 || code == 2)
\t\t    {
\t\t\tif (a1 < 1) a1 = 1;
\t\t\tif (a1 > 50) a1 = 50;
\t\t\tagy_scroll_step = a1;
\t\t\tif (curwin != NULL)
\t\t\t{
\t\t\t    mouse_row = W_WINROW(curwin);
\t\t\t    mouse_col = curwin->w_wincol;
\t\t\t}
\t\t\tkey_name[1] = (code == 1) ? (int)KE_MOUSEUP : (int)KE_MOUSEDOWN;
\t\t    }
\t\t    else if (code == 3 || code == 4)
\t\t    {
\t\t\tmouse_row = a1;
\t\t\tmouse_col = a2;
\t\t\tagy_force_mouse = TRUE;
\t\t\tkey_name[1] = (code == 3) ? (int)KE_LEFTMOUSE : (int)KE_LEFTRELEASE;
\t\t    }
\t\t    agy_handled = TRUE;
\t\t}
\t    }
\t    if (!agy_handled)
\t\tgoto agy_termcode_fallback;
\t}
\telse
#ifdef MSWIN
\t    if (len >= 3 && tp[0] == CSI && tp[1] == KS_EXTRA"""
)

# Add label right before table lookup loop in check_termcode
patch_file(
    "term.c",
    """\t{
\t    int  mouse_index_found = -1;
\t    int keypad_index_found = -1;""",
    """\t{
agy_termcode_fallback:;
\t    int  mouse_index_found = -1;
\t    int keypad_index_found = -1;"""
)

# Append helper functions to end of term.c
term_c = src / "term.c"
term_c.write_text(term_c.read_text() + """

/*
 * Antigravity Android TerminalHost 120Hz sub-pixel smooth scroll protocol.
 */
    static int
agy_should_probe(void)
{
    char_u *env = mch_getenv((char_u *)"AGY_VIM_SMOOTH");
    if (env != NULL)
    {
	if (env[0] == '0')
	    return FALSE;
	if (env[0] == '1')
	    return TRUE;
    }
    if (mch_getenv((char_u *)"SSH_CONNECTION") != NULL
	    || mch_getenv((char_u *)"SSH_TTY") != NULL)
	return FALSE;
#ifdef UNIX
    {
	char path[64];
	char comm[64];
	FILE *fp;
	vim_snprintf(path, sizeof(path), "/proc/%ld/comm", (long)getppid());
	fp = fopen(path, "r");
	if (fp != NULL)
	{
	    if (fgets(comm, sizeof(comm), fp) != NULL
		    && STRNCMP(comm, "ttyd", 4) == 0)
	    {
		fclose(fp);
		return FALSE;
	    }
	    fclose(fp);
	}
    }
#endif
    return TRUE;
}

    int
agy_bot_overscan(void)
{
    if (!agy_smooth_confirmed || curwin == NULL)
	return 0;
    if (firstwin != lastwin || curwin->w_height < 4)
	return 0;
    return 1;
}

    void
agy_emit_hello(void)
{
    if (!full_screen || !agy_should_probe())
	return;
    agy_smooth_enabled = TRUE;
    out_str_nf((char_u *)"\\033]2;__AGY_VIM__:hi\\007");
    out_flush();
}

    void
agy_emit_off(void)
{
    if (!agy_smooth_enabled && !agy_smooth_confirmed)
	return;
    agy_smooth_enabled = FALSE;
    agy_smooth_confirmed = FALSE;
    out_str_nf((char_u *)"\\033]2;__AGY_VIM__:off\\007");
    out_flush();
}

    static int
agy_skiprows(win_T *wp)
{
    if (wp == NULL || wp->w_skipcol == 0)
	return 0;
    int width1 = wp->w_width - win_col_off(wp);
    if (width1 <= 0)
	return 0;
    int width2 = width1 + win_col_off2(wp);
    if (wp->w_skipcol >= width1 && width2 > 0)
	return (wp->w_skipcol - width1) / width2 + 1;
    return 0;
}

    void
agy_emit_viewport_state(void)
{
    static buf_T	*prev_buf = NULL;
    static int		prev_width = -1;
    static linenr_T	prev_topline = 0;
    static int		prev_skiprows = 0;
    static long		vtop = 0;
    static unsigned	jump_id = 0;
    static unsigned	frame_seq = 0;

    if (!agy_smooth_confirmed || curwin == NULL || curbuf == NULL)
	return;

    int os = agy_bot_overscan();
    int top = W_WINROW(curwin);
    int bot = top + curwin->w_height;
    int skiprows = agy_skiprows(curwin);
    linenr_T topline = curwin->w_topline;
    linenr_T total = curbuf->b_ml.ml_line_count;

    if (prev_buf != curbuf || prev_width != curwin->w_width || prev_topline <= 0)
    {
	vtop = (long)topline - 1 + skiprows;
	++jump_id;
    }
    else
    {
	long diff = (long)topline - (long)prev_topline;
	if (diff == 0)
	{
	    vtop += (long)(skiprows - prev_skiprows);
	}
	else if (diff > 0 && diff <= 200)
	{
	    long dv = 0;
	    for (linenr_T l = prev_topline; l < topline; ++l)
		dv += plines_win(curwin, l, FALSE);
	    dv += (long)(skiprows - prev_skiprows);
	    vtop += dv;
	}
	else if (diff < 0 && diff >= -200)
	{
	    long dv = 0;
	    for (linenr_T l = topline; l < prev_topline; ++l)
		dv -= plines_win(curwin, l, FALSE);
	    dv += (long)(skiprows - prev_skiprows);
	    vtop += dv;
	}
	else
	{
	    vtop = (long)topline - 1 + skiprows;
	    ++jump_id;
	}
    }
    prev_buf = curbuf;
    prev_width = curwin->w_width;
    prev_topline = topline;
    prev_skiprows = skiprows;

    int can_up = (topline > 1 || (curwin->w_p_sms && curwin->w_skipcol > 0)) ? 1 : 0;
    int can_down = 0;
    if (topline < total)
    {
	if (!(topline == 1 && curwin->w_botline > total && curwin->w_empty_rows >= os + 1))
	    can_down = 1;
    }
    else if (topline == total && curwin->w_p_wrap && curwin->w_p_sms)
    {
	int rem = plines_win(curwin, topline, FALSE) - skiprows;
	if (rem > 1)
	    can_down = 1;
    }

    char buf[192];
    vim_snprintf(buf, sizeof(buf),
	    "\\033]2;__AGY_VIM__:s,top=%d,bot=%d,rows=%d,os=%d,vtop=%ld,jmp=%u,up=%d,dn=%d,ln=%ld,tot=%ld,seq=%u\\007",
	    top, bot, (int)Rows, os, vtop, jump_id, can_up, can_down,
	    (long)topline, (long)total, ++frame_seq);
    out_str_nf((char_u *)buf);
}
""")
print("Appended agy helpers to term.c")

# 6. drawscreen.c: call agy_emit_viewport_state() right before sync output disable
patch_file(
    "drawscreen.c",
    """    term_set_sync_output(TERM_SYNC_OUTPUT_DISABLE);
    if (hid_cursor)
	cursor_on();""",
    """    agy_emit_viewport_state();
    term_set_sync_output(TERM_SYNC_OUTPUT_DISABLE);
    if (hid_cursor)
	cursor_on();"""
)

# 7. mouse.c: agy_scroll_step in do_mousescroll + agy_force_mouse in mouse_has / nv_mouse / ins_mouse
patch_file(
    "mouse.c",
    """    if (cap->arg == MSCR_UP || cap->arg == MSCR_DOWN)
    {
\t// Vertical scrolling
\tif (!(State & MODE_INSERT) && (mouse_vert_step < 0 || shift_or_ctrl))""",
    """    if (cap->arg == MSCR_UP || cap->arg == MSCR_DOWN)
    {
\t// Vertical scrolling
\tif (agy_scroll_step > 0)
\t{
\t    if (agy_smooth_confirmed)
\t\tcurwin->w_p_sms = TRUE;
\t    cap->count1 = agy_scroll_step;
\t    agy_scroll_step = 0;
\t    cap->count0 = cap->count1;
\t    nv_scroll_line(cap);
\t    if (agy_smooth_confirmed)
\t\tredraw_later(UPD_VALID);
\t}
\telse if (!(State & MODE_INSERT) && (mouse_vert_step < 0 || shift_or_ctrl))"""
)

patch_file(
    "mouse.c",
    """    int
mouse_has(int c)
{
    char_u\t*p;""",
    """    int
mouse_has(int c)
{
    char_u\t*p;

    if (agy_force_mouse)
\treturn TRUE;"""
)

patch_file(
    "mouse.c",
    """    void
nv_mouse(cmdarg_T *cap)
{
    (void)do_mouse(cap->oap, cap->cmdchar, BACKWARD, cap->count1, 0);
}""",
    """    void
nv_mouse(cmdarg_T *cap)
{
    (void)do_mouse(cap->oap, cap->cmdchar, BACKWARD, cap->count1, 0);
    agy_force_mouse = FALSE;
}"""
)

patch_file(
    "mouse.c",
    """\tif (!mouse_has(MOUSE_INSERT))
\t    return;

    undisplay_dollar();
    tpos = curwin->w_cursor;
    if (do_mouse(NULL, c, BACKWARD, 1L, 0))""",
    """\tif (!mouse_has(MOUSE_INSERT))
\t    return;

    undisplay_dollar();
    tpos = curwin->w_cursor;
    int did_ins_mouse = do_mouse(NULL, c, BACKWARD, 1L, 0);
    agy_force_mouse = FALSE;
    if (did_ins_mouse)"""
)

# 8. move.c: protect 1 bottom overscan row in update_topline and scrolldown
patch_file(
    "move.c",
    """    while (wrow >= curwin->w_height && curwin->w_cursor.lnum > 1)""",
    """    while (wrow >= curwin->w_height - agy_bot_overscan() && curwin->w_cursor.lnum > 1)"""
)

patch_file(
    "move.c",
    """\t// May need to set w_skipcol when cursor in w_topline.
\tif (curwin->w_cursor.lnum == curwin->w_topline)
\t    validate_cursor();
    }

    *so_ptr = save_so;""",
    """\t// May need to set w_skipcol when cursor in w_topline.
\tif (curwin->w_cursor.lnum == curwin->w_topline)
\t    validate_cursor();
    }

    if (agy_bot_overscan() > 0)
    {
\tstatic int in_agy_guard = FALSE;
\tif (!in_agy_guard)
\t{
\t    in_agy_guard = TRUE;
\t    validate_cursor();
\t    if (curwin->w_wrow >= curwin->w_height - 1)
\t    {
\t\tscrollup((long)(curwin->w_wrow - (curwin->w_height - 2)), TRUE);
\t\tredraw_later(UPD_VALID);
\t    }
\t    in_agy_guard = FALSE;
\t}
    }

    *so_ptr = save_so;"""
)

print("All Vim patches applied cleanly!")
