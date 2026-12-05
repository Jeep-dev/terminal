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

# 1. term.c: upgrade overscan to 24 rows (12 up + 12 down) when w_height >= 20
patch_file(
    "term.c",
    """    if (curwin->w_height >= 12)
\treturn 12;
    if (curwin->w_height >= 8)
\treturn 4;
    return 0;""",
    """    if (curwin->w_height >= 20)
\treturn 24;
    if (curwin->w_height >= 12)
\treturn 12;
    if (curwin->w_height >= 8)
\treturn 4;
    return 0;"""
)

# 2. term.c: don't cancel Command-line mode (: / ?) on 7703/7704 tap
patch_file(
    "term.c",
    """\t\t    else if (code == 3 || code == 4)
\t\t    {
\t\t\tmouse_row = a1;
\t\t\tmouse_col = a2;
\t\t\tagy_force_mouse = TRUE;
\t\t\tkey_name[1] = (code == 3) ? (int)KE_LEFTMOUSE : (int)KE_LEFTRELEASE;
\t\t    }""",
    """\t\t    else if (code == 3 || code == 4)
\t\t    {
\t\t\tif (!(State & MODE_CMDLINE))
\t\t\t{
\t\t\t    mouse_row = a1;
\t\t\t    mouse_col = a2;
\t\t\t    agy_force_mouse = TRUE;
\t\t\t    key_name[1] = (code == 3) ? (int)KE_LEFTMOUSE : (int)KE_LEFTRELEASE;
\t\t\t}
\t\t    }"""
)

# 3. mouse.c: bypass scrolloff interference during exact agy smooth scroll steps (all modes)
patch_file(
    "mouse.c",
    """\tint agy_step = agy_pop_scroll_step();
\tif (agy_step > 0)
\t{
\t    if (agy_smooth_confirmed)
\t\tcurwin->w_p_sms = TRUE;
\t    cap->count1 = agy_step;
\t    cap->count0 = cap->count1;
\t    nv_scroll_line(cap);
\t    if (agy_smooth_confirmed)
\t\tredraw_later(UPD_VALID);
\t}""",
    """\tint agy_step = agy_pop_scroll_step();
\tif (agy_step > 0)
\t{
\t    long save_p_so = p_so;
\t    long save_w_so = curwin->w_p_so;
\t    if (agy_smooth_confirmed)
\t    {
\t\tcurwin->w_p_sms = TRUE;
\t\tp_so = 0;
\t\tcurwin->w_p_so = -1;
\t    }
\t    cap->count1 = agy_step;
\t    cap->count0 = cap->count1;
\t    nv_scroll_line(cap);
\t    p_so = save_p_so;
\t    curwin->w_p_so = save_w_so;
\t    if (agy_smooth_confirmed)
\t\tredraw_later(UPD_VALID);
\t}"""
)

print("Upgraded Vim: 24-row overscan + exact scrolloff-free scroll + cmdline-safe tap!")
