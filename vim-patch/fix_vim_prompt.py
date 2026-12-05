from pathlib import Path

src = Path("/root/vim-src/src")

def patch_file(rel, old, new):
    p = src / rel
    text = p.read_text()
    if new in text:
        print(f"Already patched {rel}")
        return
    assert old in text, f"Target not found in {rel}:\n{old[:180]}"
    assert text.count(old) == 1, f"Target matched multiple times in {rel}"
    p.write_text(text.replace(old, new, 1))
    print(f"Patched {rel}")

# 1. term.c: disable overscan during startup, swap/confirm/more/hitreturn prompts, or msg_scrolled > 0
patch_file(
    "term.c",
    """    int
agy_overscan_rows(void)
{
    if (!agy_smooth_confirmed || curwin == NULL)
\treturn 0;
    if (firstwin != lastwin)
\treturn 0;
    if (curwin->w_height >= 24)
\treturn 12;
    if (curwin->w_height >= 16)
\treturn 8;
    if (curwin->w_height >= 10)
\treturn 4;
    return 0;
}""",
    """    int
agy_overscan_rows(void)
{
    if (!agy_smooth_confirmed || curwin == NULL)
\treturn 0;
    if (firstwin != lastwin || starting != 0 || msg_scrolled > 0 || exmode_active)
\treturn 0;
    if (State == MODE_HITRETURN || State == MODE_ASKMORE
\t    || State == MODE_CONFIRM || State == MODE_EXTERNCMD)
\treturn 0;
    if (curwin->w_height >= 12)
\treturn 12;
    if (curwin->w_height >= 8)
\treturn 4;
    return 0;
}"""
)

# Also in term.c: when 7700;1u ACK arrives while still starting (e.g. swap prompt), don't emit overscan state yet
patch_file(
    "term.c",
    """\t\t    if (code == 0 && a1 == 1)
\t\t    {
\t\t\tagy_smooth_confirmed = TRUE;
\t\t\tif (curwin != NULL)
\t\t\t    curwin->w_p_sms = TRUE;
\t\t\tredraw_all_later(UPD_CLEAR);
\t\t\tagy_emit_viewport_state();
\t\t\tout_flush();
\t\t    }""",
    """\t\t    if (code == 0 && a1 == 1)
\t\t    {
\t\t\tagy_smooth_confirmed = TRUE;
\t\t\tif (curwin != NULL)
\t\t\t    curwin->w_p_sms = TRUE;
\t\t\tif (starting == 0 && msg_scrolled == 0)
\t\t\t{
\t\t\t    redraw_all_later(UPD_CLEAR);
\t\t\t    agy_emit_viewport_state();
\t\t\t    out_flush();
\t\t\t}
\t\t    }"""
)

# 2. message.c: when msg_scroll_up scrolls the screen for messages/prompts, notify TerminalHost (os=0)
patch_file(
    "message.c",
    """    ++msg_scrolled;
    set_must_redraw(UPD_VALID);""",
    """    ++msg_scrolled;
    if (agy_smooth_confirmed && msg_scrolled == 1)
    {
\tagy_emit_viewport_state();
\tout_flush();
    }
    set_must_redraw(UPD_VALID);"""
)

print("Fixed Vim swap/prompt overscan handling!")
