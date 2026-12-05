package com.jeep.agyterminal;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.util.SparseIntArray;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.Window;

import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.DynamicColorsOptions;
import com.google.android.material.color.MaterialColors;

/**
 * Material 3 theming: supports Android 12+ Monet Dynamic Color as well as curated Material 3
 * palettes, independent light/dark/system modes, AMOLED pure black, and live theme restyling.
 * All Material 3 components and custom views resolve colours through {@link #ctx} and {@link #color}.
 */
final class Themes {
    static final class Theme {
        final String id, name;
        final int lightOverlay, darkOverlay;
        final int[] swatchLight, swatchDark;

        Theme(String id, String name, int lightOverlay, int darkOverlay, int[] swatchLight, int[] swatchDark) {
            this.id = id;
            this.name = name;
            this.lightOverlay = lightOverlay;
            this.darkOverlay = darkOverlay;
            this.swatchLight = swatchLight;
            this.swatchDark = swatchDark;
        }

        int[] swatch(boolean night) { return night ? swatchDark : swatchLight; }
    }

    static final Theme[] ALL = {
            new Theme("dynamic", "莫奈动态", 0, 0,
                    new int[]{0xFF4355B9, 0xFFDFE0FF, 0xFFE1E1F9, 0xFFFFD7F1, 0xFFFFFFFF},
                    new int[]{0xFFBAC3FF, 0xFF293CA0, 0xFF3F4257, 0xFF5D3B56, 0xFF082089}),
            new Theme("indigo", "星云靛", 0, 0,
                    new int[]{0xFF4355B9, 0xFFDFE0FF, 0xFFE1E1F9, 0xFFFFD7F1, 0xFFFFFFFF},
                    new int[]{0xFFBAC3FF, 0xFF293CA0, 0xFF3F4257, 0xFF5D3B56, 0xFF082089}),
            new Theme("ocean", "海湾蓝",
                    R.style.ThemeOverlay_Palette_Ocean_Light, R.style.ThemeOverlay_Palette_Ocean_Dark,
                    new int[]{0xFF116682, 0xFFBDE9FF, 0xFFD0E6F2, 0xFFE3DFFF, 0xFFFFFFFF},
                    new int[]{0xFF8BD0EF, 0xFF004D64, 0xFF354A53, 0xFF454364, 0xFF003546}),
            new Theme("spring", "原野绿",
                    R.style.ThemeOverlay_Palette_Spring_Light, R.style.ThemeOverlay_Palette_Spring_Dark,
                    new int[]{0xFF4C662B, 0xFFCDEDA3, 0xFFDCE7C8, 0xFFBCECE7, 0xFFFFFFFF},
                    new int[]{0xFFB1D18A, 0xFF354E16, 0xFF404A33, 0xFF1F4E4B, 0xFF1F3701}),
            new Theme("sakura", "樱花粉",
                    R.style.ThemeOverlay_Palette_Sakura_Light, R.style.ThemeOverlay_Palette_Sakura_Dark,
                    new int[]{0xFF8E4955, 0xFFFFD9DD, 0xFFF9DCE0, 0xFFFFDDB8, 0xFFFFFFFF},
                    new int[]{0xFFFFB2BC, 0xFF72333E, 0xFF5C3F43, 0xFF5E411C, 0xFF561D28}),
            new Theme("autumn", "秋黄",
                    R.style.ThemeOverlay_Palette_Autumn_Light, R.style.ThemeOverlay_Palette_Autumn_Dark,
                    new int[]{0xFF735C0C, 0xFFFFE08B, 0xFFF2E1BB, 0xFFC8ECC9, 0xFFFFFFFF},
                    new int[]{0xFFE3C46D, 0xFF584400, 0xFF50462A, 0xFF2F4D34, 0xFF3D2F00}),
            new Theme("minimal", "极简白",
                    R.style.ThemeOverlay_Palette_Minimal_Light, R.style.ThemeOverlay_Palette_Minimal_Dark,
                    new int[]{0xFF2563EB, 0xFFE7F0FE, 0xFFEFF0F2, 0xFFFCEFCE, 0xFFFFFFFF},
                    new int[]{0xFF8CB0FF, 0xFF1D3E7F, 0xFF3A3D43, 0xFF5B4400, 0xFF082C6E}),
            new Theme("claude", "陶土",
                    R.style.ThemeOverlay_Palette_Claude_Light, R.style.ThemeOverlay_Palette_Claude_Dark,
                    new int[]{0xFFC25E3D, 0xFFFFDBD0, 0xFFECE8DF, 0xFFEBDBBC, 0xFFFFFFFF},
                    new int[]{0xFFFFB59E, 0xFF7A3620, 0xFF3D3B36, 0xFF5C4525, 0xFF5F1A04}),
            new Theme("black", "中性黑",
                    R.style.ThemeOverlay_Palette_Black_Light, R.style.ThemeOverlay_Palette_Black_Dark,
                    new int[]{0xFF383838, 0xFFE6E6E6, 0xFFEDEDED, 0xFFDCDCDC, 0xFFFFFFFF},
                    new int[]{0xFFE2E2E2, 0xFF3B3B3B, 0xFF333333, 0xFF444444, 0xFF242424}),
    };

    static final String[] MODES = {"跟随系统", "浅色", "深色"};

    private static Theme theme;
    private static int mode;
    private static boolean black;
    private static final SparseIntArray overLight = new SparseIntArray(), overDark = new SparseIntArray();
    private static Context lightRes, darkRes;
    private static Context cachedLightCtx, cachedDarkCtx;
    private static String cachedKey;

    private Themes() {}

    static boolean dynamicSupported() {
        return DynamicColors.isDynamicColorAvailable();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("app", Context.MODE_PRIVATE);
    }

    static Theme current(Context c) {
        if (theme == null) load(c);
        return theme;
    }

    static int mode(Context c) {
        current(c);
        return mode;
    }

    static boolean pureBlack(Context c) {
        current(c);
        return black;
    }

    static boolean immersive(Context c) {
        return prefs(c).getBoolean("immersive", false);
    }

    static boolean showTitle(Context c) {
        return prefs(c).getBoolean("title", true);
    }

    static boolean showThinking(Context c) {
        return prefs(c).getBoolean("thinking", true);
    }

    static void setShowThinking(Context c, boolean on) {
        prefs(c).edit().putBoolean("thinking", on).apply();
    }

    static void setShowTitle(Context c, boolean on) {
        prefs(c).edit().putBoolean("title", on).apply();
    }

    static void setImmersive(Context c, boolean on) {
        prefs(c).edit().putBoolean("immersive", on).apply();
    }

    static void set(Context c, String id) {
        prefs(c).edit().putString("palette", id).putBoolean("m3Migrated", true).apply();
        invalidate();
        load(c);
    }

    static void setMode(Context c, int m) {
        prefs(c).edit().putInt("darkMode", Math.max(0, Math.min(MODES.length - 1, m))).apply();
        invalidate();
        load(c);
    }

    static void setPureBlack(Context c, boolean on) {
        prefs(c).edit().putBoolean("pureBlack", on).apply();
        invalidate();
        load(c);
    }

    private static void invalidate() {
        cachedLightCtx = null;
        cachedDarkCtx = null;
        cachedKey = null;
    }

    private static void migrate(SharedPreferences p) {
        Object old = p.getAll().get("mode");
        if (old instanceof Integer) p.edit().putInt("darkMode", (Integer) old).remove("mode").apply();
        if (!p.contains("palette") && p.contains("theme")) {
            String palette = "dynamic";
            int m = 0;
            boolean pure = false;
            switch (p.getString("theme", "system")) {
                case "light": m = 1; break;
                case "dark": m = 2; break;
                case "black": m = 2; pure = true; break;
                case "white": case "mist": palette = "minimal"; m = 1; break;
                case "paper": palette = "autumn"; m = 1; break;
                case "blue": palette = "ocean"; m = 1; break;
                case "slate": palette = "black"; m = 2; break;
                default: break;
            }
            p.edit().putString("palette", palette).putInt("darkMode", m).putBoolean("pureBlack", pure)
                    .putBoolean("m3Migrated", true).remove("theme").apply();
            return;
        }
        if (!p.getBoolean("m3Migrated", false)) {
            String prev = p.getString("palette", "");
            // Upgrade users from the legacy default warm-paper theme onto Material You once so the M3 redesign takes effect immediately.
            if (prev.isEmpty() || "claude".equals(prev)) {
                p.edit().putString("palette", "dynamic").putBoolean("m3Migrated", true).apply();
            } else {
                p.edit().putBoolean("m3Migrated", true).apply();
            }
        }
    }

    private static synchronized void load(Context c) {
        SharedPreferences p = prefs(c);
        migrate(p);
        String id = p.getString("palette", "dynamic");
        Theme t = ALL[0];
        for (Theme x : ALL) if (x.id.equals(id)) t = x;
        mode = Math.max(0, Math.min(MODES.length - 1, p.getInt("darkMode", 0)));
        black = p.getBoolean("pureBlack", false);
        if (lightRes == null) {
            lightRes = night(c, false);
            darkRes = night(c, true);
        }
        theme = t;
        String key = t.id + "|" + black;
        if (!key.equals(cachedKey)) {
            cachedKey = key;
            cachedLightCtx = buildThemedContext(c.getApplicationContext(), t, false, false);
            cachedDarkCtx = buildThemedContext(c.getApplicationContext(), t, true, black);
            extractColors(overLight, cachedLightCtx, false, false);
            extractColors(overDark, cachedDarkCtx, true, black);
        }
    }

    private static Context buildThemedContext(Context appCtx, Theme t, boolean isDark, boolean pureBlack) {
        Context base = night(appCtx, isDark);
        ContextThemeWrapper wrapper = new ContextThemeWrapper(base, isDark ? R.style.AppTheme_Dark : R.style.AppTheme_Light);
        Context out = wrapper;
        if ("dynamic".equals(t.id) && DynamicColors.isDynamicColorAvailable()) {
            out = DynamicColors.wrapContextIfAvailable(wrapper, isDark
                    ? com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_Dark
                    : com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_Light);
        } else {
            int overlay = isDark ? t.darkOverlay : t.lightOverlay;
            if (overlay != 0) wrapper.getTheme().applyStyle(overlay, true);
        }
        if (isDark && pureBlack) {
            out.getTheme().applyStyle(R.style.ThemeOverlay_PureBlack, true);
        }
        return out;
    }

    private static void extractColors(SparseIntArray map, Context ctx, boolean isDark, boolean pureBlack) {
        map.clear();
        int fallbackSurface = isDark ? 0xFF11131A : 0xFFF8F9FF;
        int fallbackOnSurface = isDark ? 0xFFE2E2EC : 0xFF191B23;
        int fallbackPrimary = isDark ? 0xFFBAC3FF : 0xFF4355B9;

        int surface = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurface, fallbackSurface);
        int surfaceLowest = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurfaceContainerLowest,
                isDark ? 0xFF0C0E14 : 0xFFFFFFFF);
        int surfaceLow = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurfaceContainerLow,
                isDark ? 0xFF191B23 : 0xFFF1F3FC);
        int surfaceContainer = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurfaceContainer,
                isDark ? 0xFF1D2028 : 0xFFECEEF8);
        int surfaceHigh = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurfaceContainerHigh,
                isDark ? 0xFF272A33 : 0xFFE6E8F4);
        int surfaceHighest = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurfaceContainerHighest,
                isDark ? 0xFF32353E : 0xFFE0E2EE);

        if (isDark && pureBlack) {
            surface = 0xFF000000;
            surfaceLowest = 0xFF000000;
            surfaceLow = 0xFF090A0D;
            surfaceContainer = 0xFF121318;
            surfaceHigh = 0xFF1B1D24;
            surfaceHighest = 0xFF242730;
        }

        int primary = MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorPrimary, fallbackPrimary);
        int onPrimary = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnPrimary, isDark ? 0xFF082089 : 0xFFFFFFFF);
        int primaryContainer = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorPrimaryContainer,
                isDark ? 0xFF293CA0 : 0xFFDFE0FF);
        int onPrimaryContainer = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnPrimaryContainer,
                isDark ? 0xFFDFE0FF : 0xFF000E5F);
        int secondaryContainer = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSecondaryContainer,
                isDark ? 0xFF3F4257 : 0xFFE1E1F9);
        int onSecondaryContainer = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSecondaryContainer,
                isDark ? 0xFFE1E1F9 : 0xFF181A2C);
        int tertiaryContainer = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorTertiaryContainer,
                isDark ? 0xFF5D3B56 : 0xFFFFD7F1);
        int onTertiaryContainer = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnTertiaryContainer,
                isDark ? 0xFFFFD7F1 : 0xFF2B1226);

        int onSurface = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurface, fallbackOnSurface);
        int onSurfaceVariant = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant,
                isDark ? 0xFFC5C6D4 : 0xFF454652);
        int outline = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOutline,
                isDark ? 0xFF8F909E : 0xFF757684);
        int outlineVariant = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOutlineVariant,
                isDark ? 0xFF454652 : 0xFFC5C6D4);

        int text3 = blend(onSurfaceVariant, surface, 0.35f);
        int accentPress = blend(primary, onSurface, isDark ? 0.14f : 0.16f);

        int lightBg = blend(surface, 0xFFFFFFFF, 0.35f);
        int lightLow = blend(surfaceLow, 0xFFFFFFFF, 0.35f);
        int lightSubtle = blend(surfaceContainer, 0xFFFFFFFF, 0.45f);

        map.put(R.color.cream, isDark ? surface : lightBg);
        map.put(R.color.bg, isDark ? surface : lightBg);
        map.put(R.color.sidebar, isDark ? surfaceLow : lightLow);
        map.put(R.color.surfaceLowest, surfaceLowest);
        map.put(R.color.surfaceLow, isDark ? surfaceLow : lightLow);
        map.put(R.color.surface, isDark ? surfaceContainer : surfaceLowest);
        map.put(R.color.surface2, isDark ? surfaceHigh : lightSubtle);
        map.put(R.color.surfaceHighest, isDark ? surfaceHighest : surfaceContainer);
        map.put(R.color.codeBg, isDark ? surfaceLow : lightLow);
        map.put(R.color.hover, alpha(primary, isDark ? 0.12f : 0.07f));
        map.put(R.color.active, alpha(primary, isDark ? 0.22f : 0.13f));
        map.put(R.color.border, outlineVariant);
        map.put(R.color.borderStrong, outline);
        map.put(R.color.text, onSurface);
        map.put(R.color.text2, onSurfaceVariant);
        map.put(R.color.text3, text3);
        map.put(R.color.accent, primary);
        map.put(R.color.accentPress, accentPress);
        map.put(R.color.accentSoft, primaryContainer);
        map.put(R.color.onAccent, onPrimary);
        map.put(R.color.user, primaryContainer);
        map.put(R.color.onUser, onPrimaryContainer);
        map.put(R.color.secondaryContainer, secondaryContainer);
        map.put(R.color.onSecondaryContainer, onSecondaryContainer);
        map.put(R.color.tertiaryContainer, tertiaryContainer);
        map.put(R.color.onTertiaryContainer, onTertiaryContainer);
        map.put(R.color.inlineCode, primary);
    }

    /** Returns live swatch colors for the palette grid, including live Monet Dynamic colors when selected. */
    static int[] swatchColors(Context c, Theme t, boolean isDark) {
        if ("dynamic".equals(t.id) && DynamicColors.isDynamicColorAvailable()) {
            Context dyn = buildThemedContext(c.getApplicationContext(), t, isDark, false);
            return new int[]{
                    MaterialColors.getColor(dyn, androidx.appcompat.R.attr.colorPrimary, t.swatch(isDark)[0]),
                    MaterialColors.getColor(dyn, com.google.android.material.R.attr.colorPrimaryContainer, t.swatch(isDark)[1]),
                    MaterialColors.getColor(dyn, com.google.android.material.R.attr.colorSecondaryContainer, t.swatch(isDark)[2]),
                    MaterialColors.getColor(dyn, com.google.android.material.R.attr.colorTertiaryContainer, t.swatch(isDark)[3]),
                    MaterialColors.getColor(dyn, com.google.android.material.R.attr.colorOnPrimary, t.swatch(isDark)[4]),
            };
        }
        return t.swatch(isDark);
    }

    /** Returns a Context wrapped with the active Material 3 theme, light/dark mode, and palette/DynamicColors. */
    static Context ctx(Context c) {
        Theme t = current(c);
        boolean isDark = dark(c);
        ContextThemeWrapper wrapper = new ContextThemeWrapper(c, 0);
        Configuration cfg = new Configuration();
        cfg.uiMode = (c.getResources().getConfiguration().uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (isDark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        wrapper.applyOverrideConfiguration(cfg);
        wrapper.setTheme(isDark ? R.style.AppTheme_Dark : R.style.AppTheme_Light);
        Context out = wrapper;
        if ("dynamic".equals(t.id) && DynamicColors.isDynamicColorAvailable()) {
            out = DynamicColors.wrapContextIfAvailable(wrapper, isDark
                    ? com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_Dark
                    : com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_Light);
        } else {
            int overlay = isDark ? t.darkOverlay : t.lightOverlay;
            if (overlay != 0) wrapper.getTheme().applyStyle(overlay, true);
        }
        if (isDark && black) out.getTheme().applyStyle(R.style.ThemeOverlay_PureBlack, true);
        return out;
    }

    /** Applies the active Material 3 theme and DynamicColors/Palette overlay directly onto an Activity. */
    static void applyTheme(Activity a) {
        Theme t = current(a);
        boolean isDark = dark(a);
        a.setTheme(isDark ? R.style.AppTheme_Dark : R.style.AppTheme_Light);
        applyOverlay(a, a.getTheme(), t, isDark);
    }

    /** Applies the active palette overlay (and pure black if enabled) onto a Theme (e.g., Activity or BottomSheetDialog). */
    static void applyOverlay(Context c, Resources.Theme target, Theme t, boolean isDark) {
        if ("dynamic".equals(t.id) && DynamicColors.isDynamicColorAvailable()) {
            int dynOverlay = isDark
                    ? com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_Dark
                    : com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_Light;
            if (c instanceof Activity) {
                DynamicColorsOptions opts = new DynamicColorsOptions.Builder()
                        .setThemeOverlay(dynOverlay)
                        .build();
                DynamicColors.applyToActivityIfAvailable((Activity) c, opts);
            } else if (target != null) {
                target.applyStyle(dynOverlay, true);
            }
        } else {
            int overlay = isDark ? t.darkOverlay : t.lightOverlay;
            if (overlay != 0 && target != null) target.applyStyle(overlay, true);
        }
        if (isDark && black && target != null) target.applyStyle(R.style.ThemeOverlay_PureBlack, true);
    }

    static int sheetStyle(Context c) {
        return dark(c) ? R.style.Sheet_Dark : R.style.Sheet_Light;
    }

    static int color(Context c, int id) {
        current(c);
        boolean d = dark(c);
        SparseIntArray over = d ? overDark : overLight;
        int i = over.indexOfKey(id);
        if (i >= 0) return over.valueAt(i);
        return (mode == 0 ? c : d ? darkRes : lightRes).getColor(id);
    }

    static boolean dark(Context c) {
        current(c);
        if (mode != 0) return mode == 2;
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private static Context night(Context c, boolean dark) {
        Context app = c.getApplicationContext();
        Configuration cfg = new Configuration(app.getResources().getConfiguration());
        cfg.uiMode = (cfg.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        return app.createConfigurationContext(cfg);
    }

    static void window(Window w, Context c) {
        if (w == null) return;
        int bg = color(c, R.color.bg);
        w.setBackgroundDrawable(new ColorDrawable(bg));
        w.setStatusBarColor(bg);
        w.setNavigationBarColor(bg);
        View d = w.getDecorView();
        int light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        int flags = d.getSystemUiVisibility();
        d.setSystemUiVisibility(dark(c) ? flags & ~light : flags | light);
    }

    static int alpha(int color, float f) {
        return Color.argb(Math.round(Color.alpha(color) * f), Color.red(color), Color.green(color), Color.blue(color));
    }

    static int blend(int a, int b, float t) {
        int ar = Color.alpha(a), rr = Color.red(a), gr = Color.green(a), br = Color.blue(a);
        return Color.argb(
                Math.round(ar + (Color.alpha(b) - ar) * t),
                Math.round(rr + (Color.red(b) - rr) * t),
                Math.round(gr + (Color.green(b) - gr) * t),
                Math.round(br + (Color.blue(b) - br) * t));
    }
}
