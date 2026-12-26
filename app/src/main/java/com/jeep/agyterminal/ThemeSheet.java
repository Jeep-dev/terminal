package com.jeep.agyterminal;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;

/**
 * Antigravity's Material 3 theme picker ported to the standalone Terminal app:
 * 9 curated Material 3 palettes (including Android 12+ Monet Dynamic Color),
 * Light / Dark / System mode selector, and AMOLED Pure Black toggle.
 */
final class ThemeSheet {
    private ThemeSheet() {}

    static void show(Activity activity, Runnable onChanged) {
        BottomSheetDialog dialog = new BottomSheetDialog(Themes.ctx(activity), Themes.sheetStyle(activity));
        FrameLayout container = new FrameLayout(activity);
        buildContent(activity, dialog, container, onChanged, 0);
        dialog.setContentView(container, new ViewGroup.LayoutParams(-1, -2));
        dialog.setOnShowListener(di -> {
            FrameLayout sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet != null) {
                sheet.setBackgroundColor(Color.TRANSPARENT);
                BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
                behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
                behavior.setSkipCollapsed(true);
            }
            styleWindow(dialog.getWindow(), activity);
        });
        dialog.show();
    }

    private static void styleWindow(Window w, Activity a) {
        if (w == null) return;
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.setNavigationBarColor(Ui.color(a, R.color.surface));
        View d = w.getDecorView();
        int lightNav = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        int flags = d.getSystemUiVisibility();
        d.setSystemUiVisibility(Themes.dark(a) ? (flags & ~lightNav) : (flags | lightNav));
    }

    private static void buildContent(Activity a, BottomSheetDialog dialog, FrameLayout container, Runnable onChanged, int scrollY) {
        container.removeAllViews();
        int dp16 = Ui.dp(a, 16);
        int dp20 = Ui.dp(a, 20);

        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(Ui.color(a, R.color.surface));
        float topR = Ui.dp(a, 26);
        sheetBg.setCornerRadii(new float[]{topR, topR, topR, topR, 0, 0, 0, 0});

        LinearLayout root = Ui.column(a);
        root.setBackground(sheetBg);
        root.setPadding(dp16, Ui.dp(a, 10), dp16, dp20);

        // Drag handle
        View handle = new View(a);
        handle.setBackground(Ui.round(Themes.alpha(Ui.color(a, R.color.borderStrong), 0.55f), Ui.dp(a, 2)));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(Ui.dp(a, 36), Ui.dp(a, 4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = Ui.dp(a, 12);
        root.addView(handle, hlp);

        // Header
        LinearLayout header = Ui.row(a);
        header.setPadding(Ui.dp(a, 4), 0, 0, Ui.dp(a, 10));
        TextView title = Ui.text(a, "外观与主题", 18, R.color.text);
        title.setTypeface(Ui.MEDIUM);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView close = Ui.iconButton(a, R.drawable.ic_x, 36, 18, R.color.text2);
        close.setContentDescription("关闭");
        close.setOnClickListener(v -> dialog.dismiss());
        header.addView(close);
        root.addView(header, Ui.fill());

        ScrollView scroll = new ScrollView(a);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = Ui.column(a);

        // Palette card
        LinearLayout card = Ui.column(a);
        card.setBackground(Ui.round(Ui.color(a, R.color.surfaceLow), Ui.dp(a, 20)));
        card.setPadding(Ui.dp(a, 8), Ui.dp(a, 12), Ui.dp(a, 8), Ui.dp(a, 8));

        String now = Themes.current(a).id;
        boolean dark = Themes.dark(a);
        LinearLayout row = null;
        for (int i = 0; i < Themes.ALL.length; i++) {
            if (i % 4 == 0) {
                row = Ui.row(a);
                row.setGravity(Gravity.TOP);
                card.addView(row, Ui.fill());
                if (i > 0) Ui.margins(row, a, 0, 8, 0, 0);
            }
            Themes.Theme t = Themes.ALL[i];
            View cell = swatch(a, t, t.id.equals(now), dark, () -> {
                Themes.set(a, t.id);
                onChanged.run();
                buildContent(a, dialog, container, onChanged, scroll.getScrollY());
                styleWindow(dialog.getWindow(), a);
            });
            row.addView(cell, new LinearLayout.LayoutParams(0, -2, 1));
            if (i % 4 > 0) Ui.margins(cell, a, 4, 0, 0, 0);
        }
        int rem = Themes.ALL.length % 4;
        if (rem > 0 && row != null) {
            for (int i = rem; i < 4; i++) {
                View spacer = new View(a);
                row.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));
                Ui.margins(spacer, a, 4, 0, 0, 0);
            }
        }

        if ("dynamic".equals(now)) {
            TextView note = Ui.text(a, Themes.dynamicSupported()
                    ? "已启用 Material You 动态取色，自动匹配系统壁纸色系"
                    : "当前系统不支持动态取色，已回退到「星云靛」", 12.5f, R.color.text3);
            note.setPadding(Ui.dp(a, 8), Ui.dp(a, 10), Ui.dp(a, 8), Ui.dp(a, 4));
            card.addView(note, Ui.fill());
        }

        // Divider
        View div1 = new View(a);
        div1.setBackgroundColor(Themes.alpha(Ui.color(a, R.color.border), 0.45f));
        LinearLayout.LayoutParams d1 = new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 0.75f)));
        d1.setMargins(Ui.dp(a, 8), Ui.dp(a, 10), Ui.dp(a, 8), Ui.dp(a, 10));
        card.addView(div1, d1);

        // Dark mode segmented row
        LinearLayout modeBlock = Ui.column(a);
        modeBlock.setPadding(Ui.dp(a, 8), Ui.dp(a, 2), Ui.dp(a, 8), Ui.dp(a, 6));
        TextView modeLabel = Ui.text(a, "深色模式", 14.5f, R.color.text);
        modeLabel.setTypeface(Ui.MEDIUM);
        modeBlock.addView(modeLabel, Ui.wrap());

        LinearLayout seg = Ui.row(a);
        seg.setBackground(Ui.round(Ui.color(a, R.color.surface2), Ui.dp(a, 14)));
        int pad3 = Ui.dp(a, 3);
        seg.setPadding(pad3, pad3, pad3, pad3);
        int curMode = Themes.mode(a);
        for (int i = 0; i < Themes.MODES.length; i++) {
            final int m = i;
            boolean active = (i == curMode);
            TextView pill = Ui.text(a, Themes.MODES[i], 13.5f, active ? R.color.onUser : R.color.text2);
            pill.setTypeface(active ? Ui.MEDIUM : android.graphics.Typeface.DEFAULT);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(0, Ui.dp(a, 9), 0, Ui.dp(a, 9));
            pill.setBackground(Ui.press(a,
                    active ? Ui.round(Ui.color(a, R.color.user), Ui.dp(a, 11)) : null,
                    Ui.dp(a, 11)));
            pill.setOnClickListener(v -> {
                if (m == Themes.mode(a)) return;
                Themes.setMode(a, m);
                onChanged.run();
                buildContent(a, dialog, container, onChanged, scroll.getScrollY());
                styleWindow(dialog.getWindow(), a);
            });
            seg.addView(pill, new LinearLayout.LayoutParams(0, -2, 1));
        }
        LinearLayout.LayoutParams segLp = Ui.fill();
        segLp.topMargin = Ui.dp(a, 10);
        modeBlock.addView(seg, segLp);
        card.addView(modeBlock, Ui.fill());

        // Divider
        View div2 = new View(a);
        div2.setBackgroundColor(Themes.alpha(Ui.color(a, R.color.border), 0.45f));
        LinearLayout.LayoutParams d2 = new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 0.75f)));
        d2.setMargins(Ui.dp(a, 8), Ui.dp(a, 8), Ui.dp(a, 8), Ui.dp(a, 4));
        card.addView(div2, d2);

        // Pure black toggle row
        LinearLayout blackRow = Ui.row(a);
        blackRow.setPadding(Ui.dp(a, 8), Ui.dp(a, 10), Ui.dp(a, 8), Ui.dp(a, 10));
        blackRow.setBackground(Ui.press(a, null, Ui.dp(a, 14)));
        LinearLayout blackText = Ui.column(a);
        TextView bt = Ui.text(a, "纯黑背景", 14.5f, R.color.text);
        bt.setTypeface(Ui.MEDIUM);
        TextView bs = Ui.text(a, "深色时终端与页面使用纯黑", 12.5f, R.color.text3);
        bs.setPadding(0, Ui.dp(a, 3), 0, 0);
        blackText.addView(bt, Ui.wrap());
        blackText.addView(bs, Ui.wrap());
        blackRow.addView(blackText, new LinearLayout.LayoutParams(0, -2, 1));
        Toggle toggle = new Toggle(a, Themes.pureBlack(a));
        blackRow.addView(toggle, Ui.wrap());
        blackRow.setOnClickListener(v -> {
            toggle.flip();
            Themes.setPureBlack(a, toggle.isOn());
            onChanged.run();
            if (Themes.dark(a)) {
                v.postDelayed(() -> {
                    if (dialog.isShowing() && v.isAttachedToWindow()) {
                        buildContent(a, dialog, container, onChanged, scroll.getScrollY());
                        styleWindow(dialog.getWindow(), a);
                    }
                }, 180);
            }
        });
        card.addView(blackRow, Ui.fill());

        body.addView(card, Ui.fill());
        scroll.addView(body, new FrameLayout.LayoutParams(-1, -2));
        root.addView(scroll, Ui.fill());

        container.addView(root, new FrameLayout.LayoutParams(-1, -2));
        if (scrollY > 0) {
            scroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v, int l, int t, int r, int b, int oldL, int oldT, int oldR, int oldB) {
                    v.removeOnLayoutChangeListener(this);
                    v.scrollTo(0, scrollY);
                }
            });
        }
    }

    private static View swatch(Activity a, Themes.Theme t, boolean chosen, boolean dark, Runnable onPick) {
        int[] c = Themes.swatchColors(a, t, dark);
        LinearLayout cell = Ui.column(a);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(Ui.dp(a, 4), Ui.dp(a, 10), Ui.dp(a, 4), Ui.dp(a, 10));
        cell.setBackground(Ui.press(a, chosen ? Ui.round(Ui.color(a, R.color.surface2), Ui.dp(a, 16)) : null, Ui.dp(a, 16)));
        FrameLayout disc = new FrameLayout(a);
        View circle = new View(a) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            final RectF oval = new RectF();

            @Override protected void onDraw(Canvas canvas) {
                float w = getWidth(), r = w / 2f;
                oval.set(0, 0, w, w);
                p.setColor(c[1]);
                canvas.drawArc(oval, 90, 180, true, p);
                p.setColor(c[2]);
                canvas.drawArc(oval, 270, 90, true, p);
                p.setColor(c[3]);
                canvas.drawArc(oval, 0, 90, true, p);
                p.setColor(c[0]);
                canvas.drawCircle(r, r, Ui.dp(a, chosen ? 12 : 8), p);
            }
        };
        int d48 = Ui.dp(a, 48);
        disc.addView(circle, new FrameLayout.LayoutParams(d48, d48));
        if (chosen) {
            ImageView tick = new ImageView(a);
            tick.setImageResource(R.drawable.ic_check);
            tick.setImageTintList(ColorStateList.valueOf(c[4]));
            int d16 = Ui.dp(a, 16);
            disc.addView(tick, new FrameLayout.LayoutParams(d16, d16, Gravity.CENTER));
        }
        cell.addView(disc, new LinearLayout.LayoutParams(d48, d48));
        TextView name = Ui.text(a, t.name, 12.5f, R.color.text);
        name.setTextColor(chosen ? c[0] : Ui.color(a, R.color.text2));
        name.setTypeface(Ui.MEDIUM);
        name.setPadding(0, Ui.dp(a, 6), 0, 0);
        name.setSingleLine(true);
        cell.addView(name);
        cell.setOnClickListener(v -> {
            if (!chosen) onPick.run();
        });
        return cell;
    }
}
