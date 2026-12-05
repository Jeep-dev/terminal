package com.jeep.agyterminal;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

/** Helpers for building the Material 3 interface cleanly in code. */
final class Ui {
    private Ui() {}

    static final Typeface SERIF = Typeface.create("serif", Typeface.NORMAL);
    static final Typeface MONO = Typeface.MONOSPACE;
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static int color(Context c, int res) { return Themes.color(c, res); }

    /** Returns a Context styled with the active Material 3 palette, mode, and DynamicColors. */
    static Context m3(Context c) { return Themes.ctx(c); }

    static GradientDrawable round(int fill, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        return d;
    }

    static GradientDrawable round(int fill, float radius, int strokeWidth, int stroke) {
        GradientDrawable d = round(fill, radius);
        d.setStroke(strokeWidth, stroke);
        return d;
    }

    static Drawable press(Context c, Drawable content, float radius) {
        GradientDrawable mask = round(0xFF000000, radius);
        return new RippleDrawable(ColorStateList.valueOf(color(c, R.color.active)), content, mask);
    }

    /** Material 3 Tonal Card without harsh 1dp strokes. */
    static MaterialCardView card(Context c, int bgRes, float radiusDp, float elevationDp) {
        MaterialCardView card = new MaterialCardView(m3(c));
        card.setRadius(dp(c, radiusDp));
        card.setCardBackgroundColor(color(c, bgRes));
        card.setCardElevation(dp(c, elevationDp));
        card.setStrokeWidth(0);
        card.setRippleColor(ColorStateList.valueOf(color(c, R.color.active)));
        card.setUseCompatPadding(false);
        return card;
    }

    /** Material 3 Outlined / Highlighted Card. */
    static MaterialCardView outlinedCard(Context c, int bgRes, int strokeRes, float radiusDp, float strokeDp) {
        MaterialCardView card = card(c, bgRes, radiusDp, 0);
        card.setStrokeWidth(dp(c, strokeDp));
        card.setStrokeColor(color(c, strokeRes));
        return card;
    }

    private static MaterialButton baseButton(Context c, String label, int iconRes) {
        MaterialButton b = new MaterialButton(m3(c));
        b.setText(label);
        b.setAllCaps(false);
        b.setLetterSpacing(0.01f);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        b.setTypeface(MEDIUM);
        b.setCornerRadius(dp(c, 22));
        b.setInsetTop(0);
        b.setInsetBottom(0);
        b.setMinHeight(dp(c, 42));
        b.setMinimumHeight(dp(c, 42));
        b.setStateListAnimator(null);
        b.setElevation(0);
        if (iconRes != 0) {
            b.setIconResource(iconRes);
            b.setIconSize(dp(c, 18));
            b.setIconPadding(dp(c, 8));
            b.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
        }
        return b;
    }

    static MaterialButton filledButton(Context c, String label, int iconRes, View.OnClickListener click) {
        MaterialButton b = baseButton(c, label, iconRes);
        b.setBackgroundTintList(ColorStateList.valueOf(color(c, R.color.accent)));
        b.setTextColor(color(c, R.color.onAccent));
        b.setIconTint(ColorStateList.valueOf(color(c, R.color.onAccent)));
        b.setRippleColor(ColorStateList.valueOf(Themes.alpha(color(c, R.color.onAccent), 0.16f)));
        b.setOnClickListener(click);
        return b;
    }

    static MaterialButton tonalButton(Context c, String label, int iconRes, View.OnClickListener click) {
        MaterialButton b = baseButton(c, label, iconRes);
        b.setBackgroundTintList(ColorStateList.valueOf(color(c, R.color.secondaryContainer)));
        b.setTextColor(color(c, R.color.onSecondaryContainer));
        b.setIconTint(ColorStateList.valueOf(color(c, R.color.onSecondaryContainer)));
        b.setRippleColor(ColorStateList.valueOf(color(c, R.color.active)));
        b.setOnClickListener(click);
        return b;
    }

    static MaterialButton outlinedButton(Context c, String label, int iconRes, View.OnClickListener click) {
        MaterialButton b = baseButton(c, label, iconRes);
        b.setBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT));
        b.setStrokeWidth(Math.max(1, dp(c, 1)));
        b.setStrokeColor(ColorStateList.valueOf(color(c, R.color.borderStrong)));
        b.setTextColor(color(c, R.color.text));
        b.setIconTint(ColorStateList.valueOf(color(c, R.color.text2)));
        b.setRippleColor(ColorStateList.valueOf(color(c, R.color.active)));
        b.setOnClickListener(click);
        return b;
    }

    static MaterialButton dangerButton(Context c, String label, int iconRes, View.OnClickListener click) {
        MaterialButton b = baseButton(c, label, iconRes);
        int onDanger = color(c, R.color.onDanger);
        b.setBackgroundTintList(ColorStateList.valueOf(color(c, R.color.danger)));
        b.setTextColor(onDanger);
        b.setIconTint(ColorStateList.valueOf(onDanger));
        b.setRippleColor(ColorStateList.valueOf(Themes.alpha(onDanger, 0.16f)));
        b.setOnClickListener(click);
        return b;
    }

    /** Material 3 Tonal / Surface Icon Button (circle or rounded square). */
    static ImageView tonalIconButton(Context c, int drawable, int sizeDp, int iconDp, int bgRes, int fgRes) {
        ImageView v = icon(c, drawable, sizeDp, fgRes);
        int pad = dp(c, (sizeDp - iconDp) / 2f);
        v.setPadding(pad, pad, pad, pad);
        Drawable fill = bgRes != 0 ? round(color(c, bgRes), dp(c, sizeDp / 2f)) : null;
        v.setBackground(press(c, fill, dp(c, sizeDp / 2f)));
        v.setClickable(true);
        return v;
    }

    /** Material 3 Switch synced with the active palette. */
    static MaterialSwitch switchM3(Context c, boolean on) {
        MaterialSwitch sw = new MaterialSwitch(m3(c));
        sw.setChecked(on);
        int accent = color(c, R.color.accent);
        int onAccent = color(c, R.color.onAccent);
        int surfHigh = color(c, R.color.surfaceHighest);
        int outline = color(c, R.color.borderStrong);
        int[][] states = {{android.R.attr.state_checked}, {}};
        sw.setTrackTintList(new ColorStateList(states, new int[]{accent, surfHigh}));
        sw.setTrackDecorationTintList(new ColorStateList(states, new int[]{accent, outline}));
        sw.setThumbTintList(new ColorStateList(states, new int[]{onAccent, outline}));
        sw.setThumbIconResource(R.drawable.ic_check);
        sw.setThumbIconTintList(new ColorStateList(states, new int[]{accent, Color.TRANSPARENT}));
        sw.setClickable(false);
        sw.setFocusable(false);
        return sw;
    }

    /** Material 3 CircularProgressIndicator synced with the active accent. */
    static CircularProgressIndicator progress(Context c, int sizeDp, int colorRes) {
        CircularProgressIndicator p = new CircularProgressIndicator(m3(c));
        p.setIndeterminate(true);
        p.setIndicatorSize(dp(c, sizeDp));
        p.setTrackThickness(Math.max(2, dp(c, Math.max(2f, sizeDp / 8f))));
        p.setIndicatorColor(color(c, colorRes));
        p.setTrackColor(Themes.alpha(color(c, colorRes), 0.18f));
        return p;
    }

    /** Material 3 Outlined TextInputLayout paired with a TextInputEditText. */
    static TextInputLayout inputLayout(Context c, String hint, TextInputEditText edit) {
        TextInputLayout til = new TextInputLayout(m3(c));
        til.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        float r = dp(c, 16);
        til.setBoxCornerRadii(r, r, r, r);
        int accent = color(c, R.color.accent);
        int outline = color(c, R.color.borderStrong);
        int[][] states = {{android.R.attr.state_focused}, {}};
        til.setBoxStrokeColorStateList(new ColorStateList(states, new int[]{accent, outline}));
        til.setHintTextColor(new ColorStateList(states, new int[]{accent, color(c, R.color.text3)}));
        til.setDefaultHintTextColor(ColorStateList.valueOf(color(c, R.color.text3)));
        til.setHint(hint);
        edit.setTextColor(color(c, R.color.text));
        edit.setHintTextColor(color(c, R.color.text3));
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        til.addView(edit, new LinearLayout.LayoutParams(-1, -2));
        return til;
    }

    static TextView text(Context c, CharSequence s, float sp, int colorRes) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color(c, colorRes));
        t.setIncludeFontPadding(false);
        return t;
    }

    static ImageView icon(Context c, int drawable, int sizeDp, int colorRes) {
        ImageView v = new ImageView(c);
        v.setImageResource(drawable);
        v.setImageTintList(ColorStateList.valueOf(color(c, colorRes)));
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return v;
    }

    static ImageView iconButton(Context c, int drawable, int sizeDp, int iconDp, int colorRes) {
        ImageView v = icon(c, drawable, sizeDp, colorRes);
        int pad = dp(c, (sizeDp - iconDp) / 2f);
        v.setPadding(pad, pad, pad, pad);
        v.setBackground(press(c, null, dp(c, sizeDp / 2f)));
        v.setClickable(true);
        return v;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams fill() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }

    static <T extends View> T margins(T v, Context c, int l, int t, int r, int b) {
        ViewGroup.LayoutParams p = v.getLayoutParams();
        ViewGroup.MarginLayoutParams m = p instanceof ViewGroup.MarginLayoutParams
                ? (ViewGroup.MarginLayoutParams) p : new LinearLayout.LayoutParams(p == null ? fill() : p);
        m.setMargins(dp(c, l), dp(c, t), dp(c, r), dp(c, b));
        v.setLayoutParams(m);
        return v;
    }

    static String base(String path) {
        if (path == null || path.isEmpty()) return "";
        String p = path.replaceAll("/+$", "");
        if (p.isEmpty()) return "/";
        int i = p.lastIndexOf('/');
        return i < 0 ? p : p.substring(i + 1);
    }

    static String size(long n) {
        if (n >= 1 << 20) return String.format(java.util.Locale.ROOT, "%.1f MB", n / 1048576.0);
        if (n >= 1024) return (n / 1024) + " KB";
        return n + " B";
    }
}
