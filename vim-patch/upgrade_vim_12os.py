from pathlib import Path

src = Path("/root/vim-src/src")

def patch_file(rel, old, new):
    p = src / rel
    text = p.read_text()
    if new in text:
        print(f"Already patched {rel}")
        return
    assert old in text, f"Target not found in {rel}:\n{old[:160]}"
    assert text.count(old) == 1, f"Target matched multiple times in {rel}"
    p.write_text(text.replace(old, new, 1))
    print(f"Patched {rel}")

# 1. globals.h: add agy_last_ack
patch_file(
    "globals.h",
    """EXTERN int agy_scroll_step INIT(= 0);
EXTERN int agy_force_mouse INIT(= FALSE);""",
    """EXTERN int agy_scroll_step INIT(= 0);
EXTERN int agy_last_ack INIT(= 0);
EXTERN int agy_force_mouse INIT(= FALSE);"""
)

# 2. proto/term.pro: add agy_emit_frame_begin and agy_pop_scroll_step
patch_file(
    "proto/term.pro",
    """void agy_emit_off(void);
void agy_emit_viewport_state(void);""",
    """void agy_emit_off(void);
void agy_emit_frame_begin(void);
int agy_pop_scroll_step(void);
void agy_emit_viewport_state(void);"""
)

# 3. term.c: forward declaration + check_termcode queue + 12-row overscan + frame_begin + ack/crow
patch_file(
    "term.c",
    '#include "vim.h"\n',
    '#include "vim.h"\n\nstatic void agy_push_scroll_step(int steps, int ack_id);\n'
)

patch_file(
    "term.c",
    """\t\t    else if (code == 1 || code == 2)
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
\t\t    }""",
    """\t\t    else if (code == 1 || code == 2)
\t\t    {
\t\t\tif (a1 < 1) a1 = 1;
\t\t\tif (a1 > 100) a1 = 100;
\t\t\tagy_push_scroll_step(a1, a2);
\t\t\tif (curwin != NULL)
\t\t\t{
\t\t\t    mouse_row = W_WINROW(curwin);
\t\t\t    mouse_col = curwin->w_wincol;
\t\t\t}
\t\t\tkey_name[1] = (code == 1) ? (int)KE_MOUSEUP : (int)KE_MOUSEDOWN;
\t\t    }"""
)

patch_file(
    "term.c",
    """    int
agy_overscan_rows(void)
{
    if (!agy_smooth_confirmed || curwin == NULL)
\treturn 0;
    if (firstwin != lastwin || curwin->w_height < 10)
\treturn 0;
    return 4;
}

    int
agy_top_overscan(void)
{
    int total_os = agy_overscan_rows();
    if (total_os <= 0 || curwin == NULL)
\treturn 0;
    long approx_vtop = (long)(curwin->w_topline - 1) + agy_skiprows(curwin);
    if (approx_vtop <= 0)
\treturn 0;
    if (approx_vtop == 1)
\treturn 1;
    return 2;
}""",
    """#define AGY_STEP_Q_SIZE 32
static int agy_step_q_steps[AGY_STEP_Q_SIZE];
static int agy_step_q_ack[AGY_STEP_Q_SIZE];
static int agy_step_q_head = 0;
static int agy_step_q_tail = 0;

    static void
agy_push_scroll_step(int steps, int ack_id)
{
    int next_tail = (agy_step_q_tail + 1) % AGY_STEP_Q_SIZE;
    if (next_tail == agy_step_q_head)
    {
\tint last = (agy_step_q_tail - 1 + AGY_STEP_Q_SIZE) % AGY_STEP_Q_SIZE;
\tagy_step_q_steps[last] += steps;
\tif (agy_step_q_steps[last] > 100)
\t    agy_step_q_steps[last] = 100;
\tif (ack_id > 0)
\t    agy_step_q_ack[last] = ack_id;
\treturn;
    }
    agy_step_q_steps[agy_step_q_tail] = steps;
    agy_step_q_ack[agy_step_q_tail] = ack_id;
    agy_step_q_tail = next_tail;
}

    int
agy_pop_scroll_step(void)
{
    if (agy_step_q_head == agy_step_q_tail)
    {
\tint s = agy_scroll_step;
\tagy_scroll_step = 0;
\treturn s;
    }
    int steps = agy_step_q_steps[agy_step_q_head];
    int ack_id = agy_step_q_ack[agy_step_q_head];
    agy_step_q_head = (agy_step_q_head + 1) % AGY_STEP_Q_SIZE;
    if (ack_id > 0)
\tagy_last_ack = ack_id;
    return steps;
}

    int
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
}

    int
agy_top_overscan(void)
{
    int total_os = agy_overscan_rows();
    if (total_os <= 0 || curwin == NULL)
\treturn 0;
    int half = total_os / 2;
    long approx_vtop = (long)(curwin->w_topline - 1) + agy_skiprows(curwin);
    if (approx_vtop <= 0)
\treturn 0;
    if (approx_vtop < half)
\treturn (int)approx_vtop;
    return half;
}"""
)

patch_file(
    "term.c",
    """    void
agy_emit_off(void)
{
    if (!agy_smooth_enabled && !agy_smooth_confirmed)
\treturn;
    agy_smooth_enabled = FALSE;
    agy_smooth_confirmed = FALSE;
    out_str_nf((char_u *)"\\033]2;__AGY_VIM__:off\\007");
    out_flush();
}""",
    """    void
agy_emit_off(void)
{
    if (!agy_smooth_enabled && !agy_smooth_confirmed)
\treturn;
    agy_smooth_enabled = FALSE;
    agy_smooth_confirmed = FALSE;
    agy_step_q_head = 0;
    agy_step_q_tail = 0;
    agy_last_ack = 0;
    out_str_nf((char_u *)"\\033]2;__AGY_VIM__:off\\007");
    out_flush();
}

    void
agy_emit_frame_begin(void)
{
    if (!agy_smooth_confirmed || curwin == NULL)
\treturn;
    out_str_nf((char_u *)"\\033]2;__AGY_VIM__:b\\007");
}"""
)

patch_file(
    "term.c",
    """    char buf[224];
    vim_snprintf(buf, sizeof(buf),
\t    "\\033]2;__AGY_VIM__:s,top=%d,bot=%d,rows=%d,os=%d,tos=%d,vtop=%ld,jmp=%u,up=%d,dn=%d,ln=%ld,tot=%ld,seq=%u\\007",
\t    top, bot, (int)Rows, os, tos, vtop, jump_id, can_up, can_down,
\t    (long)topline, (long)total, ++frame_seq);""",
    """    int crow = top + curwin->w_wrow;
    char buf[256];
    vim_snprintf(buf, sizeof(buf),
\t    "\\033]2;__AGY_VIM__:s,top=%d,bot=%d,rows=%d,os=%d,tos=%d,vtop=%ld,jmp=%u,up=%d,dn=%d,ln=%ld,tot=%ld,ack=%d,crow=%d,seq=%u\\007",
\t    top, bot, (int)Rows, os, tos, vtop, jump_id, can_up, can_down,
\t    (long)topline, (long)total, agy_last_ack, crow, ++frame_seq);"""
)

# 4. drawscreen.c: call agy_emit_frame_begin() at start of update_screen()
patch_file(
    "drawscreen.c",
    """    if (hid_cursor)
\tcursor_off();
    term_set_sync_output(TERM_SYNC_OUTPUT_ENABLE);""",
    """    agy_emit_frame_begin();
    if (hid_cursor)
\tcursor_off();
    term_set_sync_output(TERM_SYNC_OUTPUT_ENABLE);"""
)

# 5. mouse.c: pop from scroll step queue in do_mousescroll()
patch_file(
    "mouse.c",
    """\tif (agy_scroll_step > 0)
\t{
\t    if (agy_smooth_confirmed)
\t\tcurwin->w_p_sms = TRUE;
\t    cap->count1 = agy_scroll_step;
\t    agy_scroll_step = 0;
\t    cap->count0 = cap->count1;""",
    """\tint agy_step = agy_pop_scroll_step();
\tif (agy_step > 0)
\t{
\t    if (agy_smooth_confirmed)
\t\tcurwin->w_p_sms = TRUE;
\t    cap->count1 = agy_step;
\t    cap->count0 = cap->count1;"""
)

print("Upgraded Vim to 12-row symmetric overscan + frame begin/end + step queue + ack!")
