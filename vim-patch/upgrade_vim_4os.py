from pathlib import Path

src = Path("/root/vim-src/src")

def patch_file(rel, old, new):
    p = src / rel
    text = p.read_text()
    assert old in text, f"Target not found in {rel}:\n{old[:140]}"
    assert text.count(old) == 1, f"Target matched multiple times in {rel}"
    p.write_text(text.replace(old, new, 1))
    print(f"Patched {rel}")

# 1. proto/term.pro: add agy_top_overscan and agy_overscan_rows
patch_file(
    "proto/term.pro",
    "int agy_bot_overscan(void);",
    """int agy_overscan_rows(void);
int agy_top_overscan(void);
int agy_bot_overscan(void);"""
)

# 2. term.c: upgrade overscan to 4 symmetric rows (2 top + 2 bottom) and emit tos=
patch_file(
    "term.c",
    """    int
agy_bot_overscan(void)
{
    if (!agy_smooth_confirmed || curwin == NULL)
	return 0;
    if (firstwin != lastwin || curwin->w_height < 4)
	return 0;
    return 1;
}""",
    """    static int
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

    int
agy_overscan_rows(void)
{
    if (!agy_smooth_confirmed || curwin == NULL)
	return 0;
    if (firstwin != lastwin || curwin->w_height < 10)
	return 0;
    return 4;
}

    int
agy_top_overscan(void)
{
    int total_os = agy_overscan_rows();
    if (total_os <= 0 || curwin == NULL)
	return 0;
    long approx_vtop = (long)(curwin->w_topline - 1) + agy_skiprows(curwin);
    if (approx_vtop <= 0)
	return 0;
    if (approx_vtop == 1)
	return 1;
    return 2;
}

    int
agy_bot_overscan(void)
{
    int total_os = agy_overscan_rows();
    if (total_os <= 0)
	return 0;
    return total_os - agy_top_overscan();
}"""
)

# Remove duplicate agy_skiprows lower down in term.c
patch_file(
    "term.c",
    """    static int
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
agy_emit_viewport_state(void)""",
    """    void
agy_emit_viewport_state(void)"""
)

# Update agy_emit_viewport_state to use agy_overscan_rows() and emit tos=
patch_file(
    "term.c",
    """    int os = agy_bot_overscan();
    int top = W_WINROW(curwin);""",
    """    int os = agy_overscan_rows();
    int tos = agy_top_overscan();
    int top = W_WINROW(curwin);"""
)

patch_file(
    "term.c",
    """    char buf[192];
    vim_snprintf(buf, sizeof(buf),
	    "\\033]2;__AGY_VIM__:s,top=%d,bot=%d,rows=%d,os=%d,vtop=%ld,jmp=%u,up=%d,dn=%d,ln=%ld,tot=%ld,seq=%u\\007",
	    top, bot, (int)Rows, os, vtop, jump_id, can_up, can_down,
	    (long)topline, (long)total, ++frame_seq);""",
    """    char buf[224];
    vim_snprintf(buf, sizeof(buf),
	    "\\033]2;__AGY_VIM__:s,top=%d,bot=%d,rows=%d,os=%d,tos=%d,vtop=%ld,jmp=%u,up=%d,dn=%d,ln=%ld,tot=%ld,seq=%u\\007",
	    top, bot, (int)Rows, os, tos, vtop, jump_id, can_up, can_down,
	    (long)topline, (long)total, ++frame_seq);"""
)

# 3. move.c: keep cursor inside [tos, w_height - 1 - bos] in update_topline
patch_file(
    "move.c",
    """    if (agy_bot_overscan() > 0)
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
    }""",
    """    if (agy_overscan_rows() > 0)
    {
\tstatic int in_agy_guard = FALSE;
\tif (!in_agy_guard)
\t{
\t    in_agy_guard = TRUE;
\t    int bos = agy_bot_overscan();
\t    int tos = agy_top_overscan();
\t    validate_cursor();
\t    if (curwin->w_wrow >= curwin->w_height - bos)
\t    {
\t\tscrollup((long)(curwin->w_wrow - (curwin->w_height - bos - 1)), TRUE);
\t\tredraw_later(UPD_VALID);
\t    }
\t    else if (tos > 0 && curwin->w_wrow < tos)
\t    {
\t\tscrolldown((long)(tos - curwin->w_wrow), TRUE);
\t\tredraw_later(UPD_VALID);
\t    }
\t    in_agy_guard = FALSE;
\t}
    }"""
)

print("Upgraded Vim patch to 4-row symmetric overscan!")
