package com.jeep.agyterminal;

import androidx.appcompat.app.AppCompatActivity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.content.res.Configuration;
import android.graphics.drawable.Icon;
import android.graphics.drawable.InsetDrawable;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone multi-window Android root terminal app with Material 3 theming, 120Hz sub-pixel
 * main-buffer smooth scrolling, and quick container entry (Debian chroot / DroidSpaces Arch).
 */
public final class TerminalActivity extends AppCompatActivity implements TerminalSessionClient, TerminalViewClient {
    public static final String ACTION_OPEN_TERMINAL = "com.jeep.agyterminal.action.OPEN_TERMINAL";
    public static final String EXTRA_USERLAND_BASE = "extra_userland_base";
    public static final String EXTRA_OWNER_UID = "extra_owner_uid";

    private static final String ACTION_NEW_WINDOW = "com.jeep.agyterminal.action.NEW_TERMINAL_WINDOW";
    private static final String ACTION_SHORTCUT_NEW = "com.jeep.agyterminal.action.SHORTCUT_NEW_TERMINAL";
    private static final String ACTION_SHORTCUT_DEBIAN = "com.jeep.agyterminal.action.SHORTCUT_NEW_DEBIAN";
    private static final String ACTION_SHORTCUT_ARCH = "com.jeep.agyterminal.action.SHORTCUT_NEW_ARCH";
    private static final String EXTRA_WINDOW_ID = "window_id";
    private static final String EXTRA_DEBIAN = "debian";
    private static final String EXTRA_MODE = "mode";
    private static final String STATE_WINDOW_ID = "terminal_window_id";
    private static final String STATE_DEBIAN = "terminal_debian";
    private static final String STATE_MODE = "terminal_mode";

    enum Mode {
        HOST("host", "terminal #"),
        DEBIAN("debian", "Debian #"),
        ARCH("arch", "Arch #");

        final String key;
        final String titlePrefix;

        Mode(String key, String titlePrefix) {
            this.key = key;
            this.titlePrefix = titlePrefix;
        }

        static Mode fromKey(String key) {
            if (DEBIAN.key.equals(key)) return DEBIAN;
            if (ARCH.key.equals(key)) return ARCH;
            return HOST;
        }
    }

    private static final class WindowSlot {
        final int id;
        final Mode mode;
        int taskId = -1;
        TerminalSession session;
        String pidFile;
        TerminalActivity shown;
        boolean starting;
        String shellTitle;
        boolean keyboardOpen;

        WindowSlot(int id, Mode mode) {
            this.id = id;
            this.mode = mode != null ? mode : Mode.HOST;
        }

        boolean alive() {
            return starting || (session != null && session.isRunning());
        }

        String baseTitle() {
            return mode.titlePrefix + id;
        }

        String displayTitle() {
            String base = baseTitle();
            if (shellTitle == null) return base;
            String clean = shellTitle.trim();
            if (clean.isEmpty()) return base;
            if (clean.length() > 22) clean = clean.substring(0, 22) + "…";
            return base + " · " + clean;
        }
    }

    /** Active terminal windows keyed by window id (main thread only). */
    private static final LinkedHashMap<Integer, WindowSlot> SLOTS = new LinkedHashMap<>();
    private static int nextWindowId = 1;
    private static int lastActiveWindowId = -1;
    private int textSizeDp = 12;

    private WindowSlot slot;
    private RootUserland userland;
    private LinearLayout rootLayout;
    private FrameLayout stageLayout;
    private View dividerView;
    private HorizontalScrollView keyBarView;
    private TerminalView view;
    private TerminalHost host;
    private static final long JUMP_AUTO_HIDE_MS = 1200L;
    private LinearLayout jumpBottomPill;
    private ImageView jumpBottomArrow;
    private boolean jumpScrolledUp;
    private boolean jumpVisible;
    private final Runnable hideJumpPillTask = () -> setJumpPillVisible(false);
    private boolean ctrl, alt;
    private TextView ctrlKey, altKey;
    private int nightMask;
    private boolean resumed;
    private boolean hardwareKeyboard;
    private InputManager inputManager;
    private InputManager.InputDeviceListener inputDeviceListener;
    private boolean restoringKeyboard;
    private ViewTreeObserver.OnGlobalLayoutListener imeLayoutListener;
    private final Runnable clearRestoringKeyboard = () -> restoringKeyboard = false;
    private final Runnable restoreKeyboardTask = () -> {
        if (isFinishing() || isDestroyed() || !resumed || !hasWindowFocus() || slot == null || !slot.keyboardOpen) return;
        showKeyboardInternal(false);
    };

    /** Publishes launcher long-press shortcuts onto the Terminal icon. */
    static void publishShortcuts(Context context) {
        try {
            ShortcutManager sm = context.getSystemService(ShortcutManager.class);
            if (sm == null) return;
            ComponentName terminalComponent = new ComponentName(context, TerminalActivity.class);

            Intent newIntent = new Intent(ACTION_SHORTCUT_NEW, null, context, TerminalActivity.class);
            newIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            ShortcutInfo sNew = new ShortcutInfo.Builder(context, "terminal_new")
                    .setActivity(terminalComponent)
                    .setShortLabel("新建终端")
                    .setLongLabel("新建终端窗口")
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_shortcut_terminal_new))
                    .setIntent(newIntent)
                    .setRank(0)
                    .build();

            Intent debIntent = new Intent(ACTION_SHORTCUT_DEBIAN, null, context, TerminalActivity.class);
            debIntent.putExtra(EXTRA_MODE, Mode.DEBIAN.key);
            debIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            ShortcutInfo sDeb = new ShortcutInfo.Builder(context, "terminal_debian")
                    .setActivity(terminalComponent)
                    .setShortLabel("新建 Debian")
                    .setLongLabel("新建 Debian 容器终端")
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_shortcut_terminal_debian))
                    .setIntent(debIntent)
                    .setRank(1)
                    .build();

            Intent archIntent = new Intent(ACTION_SHORTCUT_ARCH, null, context, TerminalActivity.class);
            archIntent.putExtra(EXTRA_MODE, Mode.ARCH.key);
            archIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            ShortcutInfo sArch = new ShortcutInfo.Builder(context, "terminal_arch")
                    .setActivity(terminalComponent)
                    .setShortLabel("新建 Arch")
                    .setLongLabel("新建 Arch 容器终端")
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_shortcut_terminal_arch))
                    .setIntent(archIntent)
                    .setRank(2)
                    .build();

            sm.setDynamicShortcuts(Arrays.asList(sNew, sDeb, sArch));
        } catch (Throwable ignored) {
        }
    }

    /** Launches a brand-new independent terminal card in Recents. */
    static void openNewWindow(Context context, Mode mode) {
        pruneDeadSlots();
        WindowSlot created = createSlot(mode);
        Intent intent = new Intent(ACTION_NEW_WINDOW, windowUri(created.id), context, TerminalActivity.class);
        intent.putExtra(EXTRA_WINDOW_ID, created.id);
        intent.putExtra(EXTRA_MODE, created.mode.key);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    private static Uri windowUri(int id) {
        return Uri.parse("agy-terminal://window/" + id);
    }

    private static int allocateWindowId() {
        while (nextWindowId == Integer.MAX_VALUE || SLOTS.containsKey(nextWindowId)) {
            nextWindowId = (nextWindowId == Integer.MAX_VALUE) ? 1 : (nextWindowId + 1);
        }
        return nextWindowId++;
    }

    private static WindowSlot createSlot(Mode mode) {
        int id = allocateWindowId();
        WindowSlot s = new WindowSlot(id, mode);
        SLOTS.put(id, s);
        return s;
    }

    private static void pruneDeadSlots() {
        Iterator<Map.Entry<Integer, WindowSlot>> it = SLOTS.entrySet().iterator();
        while (it.hasNext()) {
            WindowSlot s = it.next().getValue();
            if (!s.alive() && s.shown == null) {
                if (lastActiveWindowId == s.id) lastActiveWindowId = -1;
                it.remove();
            }
        }
    }

    private static WindowSlot findPreferredSlot(int excludeId) {
        WindowSlot last = SLOTS.get(lastActiveWindowId);
        if (last != null && last.id != excludeId && (last.alive() || last.shown != null)) {
            return last;
        }
        WindowSlot fallback = null;
        for (WindowSlot s : SLOTS.values()) {
            if (s.id != excludeId && (s.alive() || s.shown != null)) fallback = s;
        }
        return fallback;
    }

    private static boolean bringToFront(Context context, WindowSlot target) {
        if (target == null) return false;
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am != null && target.taskId != -1) {
                for (ActivityManager.AppTask task : am.getAppTasks()) {
                    ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                    if (info != null && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? info.taskId : info.id) == target.taskId) {
                        task.moveToFront();
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (target.alive()) {
            Intent intent = new Intent(ACTION_NEW_WINDOW, windowUri(target.id), context, TerminalActivity.class);
            intent.putExtra(EXTRA_WINDOW_ID, target.id);
            intent.putExtra(EXTRA_MODE, target.mode.key);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        }
        return false;
    }

    private static void restyleAllWindows() {
        for (WindowSlot s : SLOTS.values()) {
            if (s.shown != null && !s.shown.isFinishing() && !s.shown.isDestroyed()) {
                s.shown.restyle();
            }
        }
    }

    @Override public void finish() {
        super.finish();
        if (slot != null) {
            overridePendingTransition(R.anim.page_under_in, R.anim.page_out);
        }
    }

    @Override protected void onCreate(Bundle state) {
        Themes.applyTheme(this);
        super.onCreate(state);
        publishShortcuts(this);
        nightMask = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;

        userland = new RootUserland(this);
        Intent launchIntent = getIntent();
        String hintBase = launchIntent != null ? launchIntent.getStringExtra(EXTRA_USERLAND_BASE) : null;

        pruneDeadSlots();
        slot = resolveSlot(state, launchIntent);
        if (state == null && (slot == null || slot.alive())) {
            userland.rememberHint(hintBase);
        }
        if (slot == null) {
            finishAndRemoveTask();
            overridePendingTransition(0, 0);
            return;
        }
        slot.taskId = getTaskId();
        lastActiveWindowId = slot.id;
        updateTaskDescription();

        textSizeDp = Math.max(7, Math.min(28,
                getSharedPreferences("app", MODE_PRIVATE).getInt("terminalTextSizeDp", textSizeDp)));

        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(Ui.color(this, R.color.bg));
        Themes.window(getWindow(), this);
        applyColors();

        view = new TerminalView(this, null);
        view.setTerminalViewClient(this);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);

        stageLayout = new FrameLayout(this);
        stageLayout.setBackgroundColor(Ui.color(this, R.color.bg));
        stageLayout.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), 0);
        host = new TerminalHost(this, view, new TerminalHost.Listener() {
            @Override public void onTap() { showKeyboard(); }
            @Override public void onScaleStep(int delta) { stepTextSize(delta); }
            @Override public void onScrollStateChanged(boolean scrolledUp, int linesFromBottom) {
                updateJumpPill(scrolledUp);
            }
            @Override public void onScrollActivityChanged(boolean active, boolean userScrolled) {
                onJumpScrollActivity(active, userScrolled);
            }
        });
        host.setTextSizePx(Ui.dp(this, textSizeDp));
        stageLayout.addView(host, new FrameLayout.LayoutParams(-1, -1));
        stageLayout.addView(buildJumpPill(), jumpPillParams());
        rootLayout.addView(stageLayout, new LinearLayout.LayoutParams(-1, 0, 1));

        dividerView = new View(this);
        dividerView.setBackgroundColor(Themes.alpha(Ui.color(this, R.color.border), 0.35f));
        rootLayout.addView(dividerView, new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(this, 0.75f))));

        keyBarView = keys();
        rootLayout.addView(keyBarView, new LinearLayout.LayoutParams(-1, Ui.dp(this, 48)));

        setContentView(rootLayout);
        installImeStateTracker();
        installHardwareKeyboardTracker();
        refreshHardwareKeyboardMode(getResources().getConfiguration(), true);

        slot.shown = this;
        if (slot.session != null && slot.session.isRunning()) {
            slot.session.updateTerminalSessionClient(this);
            attach();
            return;
        }
        if (slot.starting) return;
        startSession(slot, state == null ? hintBase : null);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        int now = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (now != nightMask) {
            nightMask = now;
            if (Themes.mode(this) == 0) restyle();
        }
        refreshHardwareKeyboardMode(newConfig, true);
    }

    /** Applies updated theme colors live without restarting the Activity or losing any running shell. */
    private void restyle() {
        if (rootLayout == null) return;
        Themes.applyTheme(this);
        Themes.window(getWindow(), this);
        applyColors();

        int bg = Ui.color(this, R.color.bg);
        rootLayout.setBackgroundColor(bg);
        if (stageLayout != null) stageLayout.setBackgroundColor(bg);
        if (dividerView != null) {
            dividerView.setBackgroundColor(Themes.alpha(Ui.color(this, R.color.border), 0.35f));
        }

        if (slot != null && slot.session != null && slot.session.getEmulator() != null) {
            slot.session.getEmulator().mColors.reset();
        }
        if (host != null) host.refreshThemeColors();

        if (jumpBottomPill != null) {
            jumpBottomPill.setBackground(Ui.press(this, Ui.round(Ui.color(this, R.color.surface2), Ui.dp(this, 18),
                    Math.max(1, Ui.dp(this, 0.8f)), Themes.alpha(Ui.color(this, R.color.borderStrong), 0.45f)), Ui.dp(this, 18)));
            if (jumpBottomArrow != null) {
                jumpBottomArrow.setImageTintList(android.content.res.ColorStateList.valueOf(Ui.color(this, R.color.accent)));
            }
        }

        if (keyBarView != null) {
            int scrollX = keyBarView.getScrollX();
            int idx = rootLayout.indexOfChild(keyBarView);
            if (idx >= 0) {
                rootLayout.removeViewAt(idx);
                keyBarView = keys();
                rootLayout.addView(keyBarView, idx, new LinearLayout.LayoutParams(-1, Ui.dp(this, 48)));
                keyBarView.post(() -> keyBarView.scrollTo(scrollX, 0));
            }
        }
        applyHardwareKeyboardMode();
        updateTaskDescription();
    }

    private void openThemeSheet() {
        ThemeSheet.show(this, TerminalActivity::restyleAllWindows);
    }

    private static Mode modeFromIntent(Intent intent) {
        if (intent == null) return Mode.HOST;
        String explicit = intent.getStringExtra(EXTRA_MODE);
        if (explicit != null) return Mode.fromKey(explicit);
        String action = intent.getAction();
        if (ACTION_SHORTCUT_ARCH.equals(action)) return Mode.ARCH;
        if (ACTION_SHORTCUT_DEBIAN.equals(action) || intent.getBooleanExtra(EXTRA_DEBIAN, false)) {
            return Mode.DEBIAN;
        }
        return Mode.HOST;
    }

    static WindowSlot restoreSlot(int id, Mode mode, int taskId) {
        WindowSlot existing = SLOTS.get(id);
        if (existing != null && existing.taskId == taskId) {
            return existing;
        }
        if (existing != null || id <= 0 || id == Integer.MAX_VALUE) {
            id = allocateWindowId();
        }
        WindowSlot restored = new WindowSlot(id, mode);
        restored.taskId = taskId;
        SLOTS.put(id, restored);
        if (nextWindowId <= id) nextWindowId = id + 1;
        return restored;
    }

    private WindowSlot resolveSlot(Bundle state, Intent intent) {
        if (state != null && state.containsKey(STATE_WINDOW_ID)) {
            int savedId = state.getInt(STATE_WINDOW_ID, -1);
            Mode savedMode;
            if (state.containsKey(STATE_MODE)) {
                savedMode = Mode.fromKey(state.getString(STATE_MODE));
            } else if (state.getBoolean(STATE_DEBIAN, false)) {
                savedMode = Mode.DEBIAN;
            } else {
                savedMode = modeFromIntent(intent);
            }
            return restoreSlot(savedId, savedMode, getTaskId());
        }

        String action = intent != null ? intent.getAction() : null;
        if (ACTION_SHORTCUT_NEW.equals(action)) {
            return createSlot(Mode.HOST);
        }
        if (ACTION_SHORTCUT_DEBIAN.equals(action)) {
            return createSlot(Mode.DEBIAN);
        }
        if (ACTION_SHORTCUT_ARCH.equals(action)) {
            return createSlot(Mode.ARCH);
        }
        if (ACTION_NEW_WINDOW.equals(action) && intent != null) {
            int requestedId = intent.getIntExtra(EXTRA_WINDOW_ID, -1);
            WindowSlot detached = SLOTS.get(requestedId);
            if (detached != null && detached.shown == null && detached.alive()) {
                return detached;
            }
            return restoreSlot(requestedId, modeFromIntent(intent), getTaskId());
        }

        for (WindowSlot current : SLOTS.values()) {
            if (current.taskId == getTaskId()) return current;
        }

        // Standard launcher tap or OPEN_TERMINAL: reuse existing terminal card if open.
        WindowSlot preferred = findPreferredSlot(-1);
        if (preferred != null && preferred.taskId != getTaskId() && bringToFront(this, preferred)) {
            return null;
        }
        return createSlot(modeFromIntent(intent));
    }

    private void startSession(WindowSlot targetSlot, String hintBase) {
        targetSlot.starting = true;
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        String pidFile = userland.newSessionPidFile(targetSlot.id);
        int ownerPid = android.os.Process.myPid();
        targetSlot.pidFile = pidFile;
        new Thread(() -> {
            List<String> cmd;
            try {
                if (targetSlot.mode == Mode.DEBIAN) {
                    cmd = userland.debianShellCommand(hintBase, ownerPid, pidFile);
                } else if (targetSlot.mode == Mode.ARCH) {
                    userland.requireRoot();
                    cmd = userland.archShellCommand(ownerPid, pidFile);
                } else {
                    userland.requireRoot();
                    cmd = userland.hostShellCommand(ownerPid, pidFile);
                }
            } catch (IOException e) {
                main.post(() -> {
                    targetSlot.starting = false;
                    if (!removeWindow(targetSlot)) return;
                    TerminalActivity targetAct = targetSlot.shown;
                    if (targetAct == null || targetAct.isFinishing() || targetAct.isDestroyed()) return;
                    Toast.makeText(targetAct, e.getMessage(), Toast.LENGTH_LONG).show();
                    targetAct.finishAndRemoveTask();
                });
                return;
            }
            main.post(() -> {
                targetSlot.starting = false;
                if (SLOTS.get(targetSlot.id) != targetSlot) return;
                TerminalActivity targetAct = targetSlot.shown;
                if (targetAct == null || targetAct.isFinishing() || targetAct.isDestroyed()) {
                    removeWindow(targetSlot);
                    return;
                }
                if (targetSlot.session != null && targetSlot.session.isRunning()) {
                    targetSlot.session.updateTerminalSessionClient(targetAct);
                    targetAct.attach();
                    return;
                }
                targetSlot.session = new TerminalSession(
                        cmd.get(0), userland.workingDir(), cmd.toArray(new String[0]),
                        userland.env(), 3000, targetAct);
                targetAct.attach();
            });
        }, "terminal-start-" + targetSlot.id).start();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        userland.rememberHint(intent.getStringExtra(EXTRA_USERLAND_BASE));
        String action = intent.getAction();
        if (ACTION_SHORTCUT_NEW.equals(action)) {
            openNewWindow(this, Mode.HOST);
        } else if (ACTION_SHORTCUT_DEBIAN.equals(action)) {
            openNewWindow(this, Mode.DEBIAN);
        } else if (ACTION_SHORTCUT_ARCH.equals(action)) {
            openNewWindow(this, Mode.ARCH);
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (slot != null) {
            outState.putInt(STATE_WINDOW_ID, slot.id);
            outState.putString(STATE_MODE, slot.mode.key);
            outState.putBoolean(STATE_DEBIAN, slot.mode == Mode.DEBIAN);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (slot == null) return;
        slot.taskId = getTaskId();
        lastActiveWindowId = slot.id;
        updateTaskDescription();
        if (slot.session != null && slot.session.isRunning() && slot.shown != this && view != null) {
            slot.session.updateTerminalSessionClient(this);
            attach();
        }
        refreshHardwareKeyboardMode(getResources().getConfiguration(), true);
        scheduleKeyboardRestore();
    }

    @Override protected void onPause() {
        syncImeStateNow();
        resumed = false;
        restoringKeyboard = false;
        if (view != null) {
            view.removeCallbacks(restoreKeyboardTask);
            view.removeCallbacks(clearRestoringKeyboard);
        }
        if (jumpBottomPill != null) {
            jumpBottomPill.removeCallbacks(hideJumpPillTask);
            setJumpPillVisible(false);
        }
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyHardwareKeyboardMode();
            scheduleKeyboardRestore();
        }
    }

    private void installHardwareKeyboardTracker() {
        inputManager = getSystemService(InputManager.class);
        if (inputManager == null) return;
        inputDeviceListener = new InputManager.InputDeviceListener() {
            @Override public void onInputDeviceAdded(int deviceId) {
                refreshHardwareKeyboardMode(getResources().getConfiguration(), false);
            }
            @Override public void onInputDeviceRemoved(int deviceId) {
                refreshHardwareKeyboardMode(getResources().getConfiguration(), false);
            }
            @Override public void onInputDeviceChanged(int deviceId) {
                refreshHardwareKeyboardMode(getResources().getConfiguration(), false);
            }
        };
        inputManager.registerInputDeviceListener(inputDeviceListener, new Handler(Looper.getMainLooper()));
    }

    private static boolean hasExternalKeyboard(Configuration cfg) {
        if (cfg != null
                && cfg.keyboard == Configuration.KEYBOARD_QWERTY
                && cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO) {
            return true;
        }
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice dev = InputDevice.getDevice(id);
            if (dev == null || dev.isVirtual()) continue;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !dev.isExternal()) continue;
            if ((dev.getSources() & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
                    && dev.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                return true;
            }
        }
        return false;
    }

    private void refreshHardwareKeyboardMode(Configuration cfg, boolean force) {
        boolean detected = hasExternalKeyboard(cfg);
        if (!force && detected == hardwareKeyboard) return;
        hardwareKeyboard = detected;
        applyHardwareKeyboardMode();
    }

    private void applyHardwareKeyboardMode() {
        Window w = getWindow();
        if (w == null || rootLayout == null) return;

        if (dividerView != null) dividerView.setVisibility(hardwareKeyboard ? View.GONE : View.VISIBLE);
        if (keyBarView != null) keyBarView.setVisibility(hardwareKeyboard ? View.GONE : View.VISIBLE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = w.getAttributes();
            int targetCutout = hardwareKeyboard
                    ? (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                            ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                            : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES)
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            if (lp.layoutInDisplayCutoutMode != targetCutout) {
                lp.layoutInDisplayCutoutMode = targetCutout;
                w.setAttributes(lp);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(!hardwareKeyboard);
            WindowInsetsController ctrl = w.getInsetsController();
            if (ctrl != null) {
                if (hardwareKeyboard) {
                    ctrl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                } else {
                    ctrl.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            }
        } else {
            View decor = w.getDecorView();
            int fsFlags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
            int flags = decor.getSystemUiVisibility();
            decor.setSystemUiVisibility(hardwareKeyboard ? (flags | fsFlags) : (flags & ~fsFlags));
        }

        if (!hardwareKeyboard) {
            Themes.window(w, this);
        } else if (view != null) {
            if (slot != null) slot.keyboardOpen = false;
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null && view.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
            }
        }

        updateStagePadding(w.getDecorView() != null ? w.getDecorView().getRootWindowInsets() : null);
    }

    private void updateStagePadding(WindowInsets insets) {
        if (stageLayout == null) return;
        if (!hardwareKeyboard) {
            stageLayout.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), 0);
            return;
        }
        int padH = Ui.dp(this, 4);
        int left = padH, top = 0, right = padH, bottom = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && insets != null) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                left = Math.max(left, cutout.getSafeInsetLeft());
                top = Math.max(top, cutout.getSafeInsetTop());
                right = Math.max(right, cutout.getSafeInsetRight());
                bottom = Math.max(bottom, cutout.getSafeInsetBottom());
            }
        }
        stageLayout.setPadding(left, top, right, bottom);
    }

    private void installImeStateTracker() {
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor == null) return;
        imeLayoutListener = this::syncImeStateNow;
        decor.getViewTreeObserver().addOnGlobalLayoutListener(imeLayoutListener);
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && resumed && hasWindowFocus() && !restoringKeyboard && slot != null && !hardwareKeyboard) {
                slot.keyboardOpen = insets.isVisible(WindowInsets.Type.ime());
            }
            updateStagePadding(insets);
            return v.onApplyWindowInsets(insets);
        });
    }

    private void syncImeStateNow() {
        if (!resumed || !hasWindowFocus() || restoringKeyboard || slot == null) return;
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsets wi = decor.getRootWindowInsets();
            if (wi != null) {
                slot.keyboardOpen = wi.isVisible(WindowInsets.Type.ime());
            }
        }
    }

    private void scheduleKeyboardRestore() {
        if (hardwareKeyboard || slot == null || !slot.keyboardOpen || view == null || !resumed) return;
        restoringKeyboard = true;
        view.removeCallbacks(restoreKeyboardTask);
        view.removeCallbacks(clearRestoringKeyboard);
        view.postDelayed(restoreKeyboardTask, 60L);
        view.postDelayed(clearRestoringKeyboard, 420L);
    }

    private void attach() {
        if (slot == null || slot.session == null) return;
        slot.shown = this;
        view.attachSession(slot.session);
        if (slot.session.getEmulator() != null) slot.session.getEmulator().mColors.reset();
        host.resetToBottom();
        view.requestFocus();
    }

    private void updateTaskDescription() {
        if (slot == null) return;
        String title = slot.displayTitle();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                setTaskDescription(new ActivityManager.TaskDescription(
                        title, R.mipmap.ic_terminal_launcher, Ui.color(this, R.color.bg)));
            } else {
                setTaskDescription(new ActivityManager.TaskDescription(title));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void terminateSession(TerminalSession s, String pidFile) {
        if (s == null) return;
        s.updateTerminalSessionClient(AWAY);
        int pid = s.getPid();
        if (pid > 1) s.finishIfRunning();
        if (pidFile != null && !pidFile.isEmpty()) {
            new Thread(() -> RootUserland.suCapture(RootUserland.buildKillByPidFileScript(pidFile), 6),
                    "terminal-kill-" + pid).start();
        }
    }

    static boolean removeWindow(WindowSlot window) {
        if (!SLOTS.remove(window.id, window)) return false;
        if (lastActiveWindowId == window.id) lastActiveWindowId = -1;
        return true;
    }

    private void closeCurrentWindow() {
        if (slot != null) {
            TerminalSession s = slot.session;
            String pf = slot.pidFile;
            slot.session = null;
            slot.pidFile = null;
            slot.shown = null;
            removeWindow(slot);
            terminateSession(s, pf);
        }
        finishAndRemoveTask();
    }

    private void showWindowMenu(View anchor) {
        PopupMenu menu = new PopupMenu(Themes.ctx(this), anchor);
        Menu m = menu.getMenu();
        final int ID_NEW = 1;
        final int ID_DEBIAN = 2;
        final int ID_ARCH = 5;
        final int ID_THEME = 3;
        final int ID_CLOSE = 4;
        final int ID_SWITCH_BASE = 1000;

        m.add(0, ID_NEW, 0, "新建终端窗口");
        m.add(0, ID_DEBIAN, 1, "新建 Debian 容器");
        m.add(0, ID_ARCH, 2, "新建 Arch 容器");
        m.add(0, ID_THEME, 3, "外观与主题");

        List<WindowSlot> others = new ArrayList<>();
        pruneDeadSlots();
        int currentId = slot != null ? slot.id : -1;
        for (WindowSlot s : SLOTS.values()) {
            if (s.id != currentId && (s.alive() || s.shown != null)) others.add(s);
        }
        for (int i = 0; i < others.size(); i++) {
            m.add(1, ID_SWITCH_BASE + i, 10 + i, "切到 " + others.get(i).displayTitle());
        }
        m.add(2, ID_CLOSE, 99, "关闭当前窗口");

        menu.setOnMenuItemClickListener(item -> {
            int itemId = item.getItemId();
            if (itemId == ID_NEW) {
                openNewWindow(this, Mode.HOST);
                return true;
            }
            if (itemId == ID_DEBIAN) {
                openNewWindow(this, Mode.DEBIAN);
                return true;
            }
            if (itemId == ID_ARCH) {
                openNewWindow(this, Mode.ARCH);
                return true;
            }
            if (itemId == ID_THEME) {
                openThemeSheet();
                return true;
            }
            if (itemId == ID_CLOSE) {
                closeCurrentWindow();
                return true;
            }
            if (itemId >= ID_SWITCH_BASE) {
                int idx = itemId - ID_SWITCH_BASE;
                if (idx >= 0 && idx < others.size()) {
                    bringToFront(this, others.get(idx));
                }
                return true;
            }
            return false;
        });
        menu.show();
    }

    @Override protected void onDestroy() {
        if (jumpBottomPill != null) {
            jumpBottomPill.removeCallbacks(hideJumpPillTask);
            jumpBottomPill.animate().cancel();
        }
        if (inputManager != null && inputDeviceListener != null) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener);
            inputDeviceListener = null;
        }
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null && imeLayoutListener != null) {
            decor.getViewTreeObserver().removeOnGlobalLayoutListener(imeLayoutListener);
            imeLayoutListener = null;
        }
        if (slot != null) {
            boolean wasOwner = (slot.shown == this);
            if (wasOwner) {
                slot.shown = null;
                if (slot.session != null) slot.session.updateTerminalSessionClient(AWAY);
            }
            if (isFinishing() && !isChangingConfigurations() && (wasOwner || slot.shown == null)) {
                TerminalSession s = slot.session;
                String pf = slot.pidFile;
                slot.session = null;
                slot.pidFile = null;
                removeWindow(slot);
                terminateSession(s, pf);
            }
        }
        super.onDestroy();
    }

    private static final TerminalSessionClient AWAY = new TerminalSessionClient() {
        @Override public void onTextChanged(TerminalSession s) {}
        @Override public void onTitleChanged(TerminalSession s) {}
        @Override public void onSessionFinished(TerminalSession s) {
            Iterator<Map.Entry<Integer, WindowSlot>> it = SLOTS.entrySet().iterator();
            while (it.hasNext()) {
                WindowSlot w = it.next().getValue();
                if (w.session == s) {
                    w.session = null;
                    w.pidFile = null;
                    if (lastActiveWindowId == w.id) lastActiveWindowId = -1;
                    it.remove();
                    break;
                }
            }
        }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) {}
        @Override public void onPasteTextFromClipboard(TerminalSession s) {}
        @Override public void onBell(TerminalSession s) {}
        @Override public void onColorsChanged(TerminalSession s) {}
        @Override public void onTerminalCursorStateChange(boolean state) {}
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) {}
        @Override public void logWarn(String tag, String message) {}
        @Override public void logInfo(String tag, String message) {}
        @Override public void logDebug(String tag, String message) {}
        @Override public void logVerbose(String tag, String message) {}
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
        @Override public void logStackTrace(String tag, Exception e) {}
    };

    private void applyColors() {
        java.util.Properties p = new java.util.Properties();
        p.put("background", hex(Ui.color(this, R.color.bg)));
        p.put("foreground", hex(Ui.color(this, R.color.text)));
        p.put("cursor", hex(Ui.color(this, R.color.accent)));
        boolean night = Themes.dark(this);
        String[] ansi = night
                ? new String[]{"#000000", "#cd3131", "#0dbc79", "#e5e510", "#2472c8", "#bc3fbc", "#11a8cd", "#e5e5e5",
                        "#666666", "#f14c4c", "#23d18b", "#f5f543", "#3b8eea", "#d670d6", "#29b8db", "#ffffff"}
                : new String[]{"#1f1e1d", "#c4261d", "#1e7a34", "#946200", "#1f56c7", "#a2349f", "#0e7584", "#6b6a66",
                        "#5c5b57", "#d93a2f", "#2a9145", "#a87400", "#3567d9", "#b842b4", "#148a9b", "#3d3c39"};
        for (int i = 0; i < ansi.length; i++) p.put("color" + i, ansi[i]);
        com.termux.terminal.TerminalColors.COLOR_SCHEME.updateWith(p);
    }

    private static String hex(int color) { return String.format("#%06x", color & 0xFFFFFF); }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) {
            if (view != null && view.isSelectingText()) view.stopTextSelectionMode();
            else moveTaskToBack(true);
        }
        return true;
    }

    /** ESC, TAB, CTRL, ALT, arrows on the first screen (8 keys), followed by +, 主题, and extra keys when scrolled. */
    private HorizontalScrollView keys() {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setBackgroundColor(Ui.color(this, R.color.surfaceLow));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout firstPage = new LinearLayout(this);
        firstPage.setOrientation(LinearLayout.HORIZONTAL);
        firstPage.setGravity(Gravity.CENTER_VERTICAL);
        fitFirstPageKey(key(firstPage, "ESC", () -> view.handleKeyCode(KeyEvent.KEYCODE_ESCAPE, 0)), true, false);
        fitFirstPageKey(key(firstPage, "TAB", () -> sendKey(KeyEvent.KEYCODE_TAB)), false, false);
        ctrlKey = fitFirstPageKey(key(firstPage, "CTRL", () -> { ctrl = !ctrl; paint(); }, false), false, false);
        altKey = fitFirstPageKey(key(firstPage, "ALT", () -> { alt = !alt; paint(); }, false), false, false);
        fitFirstPageKey(repeatableKey(firstPage, "←", () -> sendKey(KeyEvent.KEYCODE_DPAD_LEFT)), false, false);
        fitFirstPageKey(repeatableKey(firstPage, "↓", () -> sendKey(KeyEvent.KEYCODE_DPAD_DOWN)), false, false);
        fitFirstPageKey(repeatableKey(firstPage, "↑", () -> sendKey(KeyEvent.KEYCODE_DPAD_UP)), false, false);
        fitFirstPageKey(repeatableKey(firstPage, "→", () -> sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)), false, true);

        int initW = getResources().getDisplayMetrics().widthPixels;
        LinearLayout.LayoutParams firstLp = new LinearLayout.LayoutParams(initW, -1);
        row.addView(firstPage, firstLp);
        scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l;
            if (w > 0 && firstLp.width != w) {
                firstLp.width = w;
                firstPage.post(() -> firstPage.setLayoutParams(firstLp));
            }
        });

        addNewWindowKey(row);
        key(row, "主题", this::openThemeSheet, false, false);
        key(row, "PGUP", () -> host.pageBy(-0.85f), false);
        key(row, "PGDN", () -> host.pageBy(0.85f), false);
        for (String c : new String[]{"/", "-", "|", "~", "*", "&", "$", ">"}) key(row, c, () -> type(c.codePointAt(0)));
        fitTrailingExtraKey(key(row, "粘贴", this::paste));
        scroll.addView(row, new FrameLayout.LayoutParams(-2, -1));
        paint();
        return scroll;
    }

    private void applyKeyPill(TextView k, int fillColor, int insetL, int insetT, int insetR, int insetB, int innerPadH) {
        int r = Ui.dp(this, 10);
        k.setBackground(new InsetDrawable(Ui.press(this, Ui.round(fillColor, r), r), insetL, insetT, insetR, insetB));
        k.setPadding(insetL + innerPadH, insetT, insetR + innerPadH, insetB);
    }

    private TextView fitFirstPageKey(TextView k, boolean first, boolean last) {
        int edge = Ui.dp(this, 6);
        int gap = Ui.dp(this, 3);
        int v = Ui.dp(this, 7);
        int insetL = first ? edge + gap : gap;
        int insetR = last ? edge + gap : gap;
        k.setMinWidth(0);
        k.setSingleLine(true);
        applyKeyPill(k, Ui.color(this, R.color.surface2), insetL, v, insetR, v, Ui.dp(this, 2));
        k.setLayoutParams(new LinearLayout.LayoutParams(first || last ? edge : 0, -1, 1f));
        return k;
    }

    private void fitTrailingExtraKey(TextView k) {
        int gap = Ui.dp(this, 2.5f);
        int insetR = gap + Ui.dp(this, 6);
        int v = Ui.dp(this, 7);
        k.setMinWidth(Ui.dp(this, 36) + gap + insetR);
        applyKeyPill(k, Ui.color(this, R.color.surface2), gap, v, insetR, v, Ui.dp(this, 9));
    }

    private void addNewWindowKey(LinearLayout row) {
        TextView k = new TextView(this);
        k.setText("+");
        k.setTextColor(Ui.color(this, R.color.accent));
        k.setTextSize(17);
        k.setTypeface(Ui.MEDIUM);
        k.setGravity(Gravity.CENTER);
        int gap = Ui.dp(this, 2.5f);
        int v = Ui.dp(this, 7);
        k.setMinWidth(Ui.dp(this, 36) + gap * 2);
        k.setContentDescription("新建终端窗口（长按更多选项）");
        applyKeyPill(k, Ui.color(this, R.color.surface2), gap, v, gap, v, Ui.dp(this, 10));
        k.setOnClickListener(v1 -> {
            v1.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            openNewWindow(this, Mode.HOST);
        });
        k.setOnLongClickListener(v1 -> {
            v1.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            showWindowMenu(v1);
            return true;
        });
        row.addView(k, new LinearLayout.LayoutParams(-2, -1));
    }

    private static final long KEY_REPEAT_INITIAL_MS = 380L;
    private static final long KEY_REPEAT_INTERVAL_MS = 65L;

    private TextView repeatableKey(LinearLayout row, String label, Runnable action) {
        TextView k = new TextView(this);
        k.setText(label);
        k.setTextColor(Ui.color(this, R.color.text));
        k.setTextSize(13);
        k.setTypeface(Ui.MEDIUM);
        k.setGravity(Gravity.CENTER);
        int gap = Ui.dp(this, 2.5f);
        int v = Ui.dp(this, 7);
        k.setMinWidth(Ui.dp(this, 36) + gap * 2);
        applyKeyPill(k, Ui.color(this, R.color.surface2), gap, v, gap, v, Ui.dp(this, 9));
        final boolean[] repeated = {false};
        final Runnable repeatTick = new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed() || !k.isAttachedToWindow() || !k.isPressed()) return;
                if (slot == null || slot.shown != TerminalActivity.this || slot.session == null) return;
                if (!repeated[0]) {
                    repeated[0] = true;
                    k.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                }
                action.run();
                if (host != null && host.isScrolledUp()) host.scrollToBottom(true);
                k.postDelayed(this, KEY_REPEAT_INTERVAL_MS);
            }
        };
        k.setOnTouchListener((v1, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                repeated[0] = false;
                v1.removeCallbacks(repeatTick);
                v1.postDelayed(repeatTick, KEY_REPEAT_INITIAL_MS);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                v1.removeCallbacks(repeatTick);
            }
            return false;
        });
        k.setOnClickListener(v1 -> {
            v1.removeCallbacks(repeatTick);
            if (repeated[0]) {
                repeated[0] = false;
                return;
            }
            if (slot == null || slot.shown != this || slot.session == null) return;
            v1.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            action.run();
            if (host != null && host.isScrolledUp()) host.scrollToBottom(true);
        });
        row.addView(k, new LinearLayout.LayoutParams(-2, -1));
        return k;
    }

    private TextView key(LinearLayout row, String label, Runnable action) {
        return key(row, label, action, true, true);
    }

    private TextView key(LinearLayout row, String label, Runnable action, boolean followBottom) {
        return key(row, label, action, followBottom, true);
    }

    private TextView key(LinearLayout row, String label, Runnable action, boolean followBottom, boolean requireSession) {
        TextView k = new TextView(this);
        k.setText(label);
        k.setTextColor(Ui.color(this, R.color.text));
        k.setTextSize(13);
        k.setTypeface(Ui.MEDIUM);
        k.setGravity(Gravity.CENTER);
        int gap = Ui.dp(this, 2.5f);
        int v = Ui.dp(this, 7);
        k.setMinWidth(Ui.dp(this, 36) + gap * 2);
        applyKeyPill(k, Ui.color(this, R.color.surface2), gap, v, gap, v, Ui.dp(this, 9));
        k.setOnClickListener(v1 -> {
            if (requireSession && (slot == null || slot.shown != this || slot.session == null)) return;
            v1.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            action.run();
            if (followBottom && host != null && host.isScrolledUp()) host.scrollToBottom(true);
        });
        row.addView(k, new LinearLayout.LayoutParams(-2, -1));
        return k;
    }

    private LinearLayout buildJumpPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setContentDescription("回到底部");
        pill.setBackground(Ui.press(this, Ui.round(Ui.color(this, R.color.surface2), Ui.dp(this, 18),
                Math.max(1, Ui.dp(this, 0.8f)), Themes.alpha(Ui.color(this, R.color.borderStrong), 0.45f)), Ui.dp(this, 18)));
        pill.setElevation(Ui.dp(this, 4));
        jumpBottomArrow = Ui.icon(this, R.drawable.ic_arrow_down, 16, R.color.accent);
        pill.addView(jumpBottomArrow);
        pill.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            v.removeCallbacks(hideJumpPillTask);
            setJumpPillVisible(false);
            host.scrollToBottom(true);
        });
        pill.setVisibility(View.GONE);
        pill.setAlpha(0f);
        jumpBottomPill = pill;
        return pill;
    }

    private FrameLayout.LayoutParams jumpPillParams() {
        int size = Ui.dp(this, 36);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size, Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, Ui.dp(this, 10), Ui.dp(this, 12));
        return lp;
    }

    private void updateJumpPill(boolean scrolledUp) {
        jumpScrolledUp = scrolledUp;
        if (!scrolledUp) {
            if (jumpBottomPill != null) jumpBottomPill.removeCallbacks(hideJumpPillTask);
            setJumpPillVisible(false);
        }
    }

    private void onJumpScrollActivity(boolean active, boolean userScrolled) {
        if (jumpBottomPill == null) return;
        if (!jumpScrolledUp) {
            jumpBottomPill.removeCallbacks(hideJumpPillTask);
            setJumpPillVisible(false);
            return;
        }
        if (userScrolled) {
            jumpBottomPill.removeCallbacks(hideJumpPillTask);
            setJumpPillVisible(true);
            if (!active) {
                jumpBottomPill.postDelayed(hideJumpPillTask, JUMP_AUTO_HIDE_MS);
            }
        } else if (active) {
            if (jumpVisible) {
                jumpBottomPill.removeCallbacks(hideJumpPillTask);
            }
        } else {
            if (jumpVisible) {
                jumpBottomPill.removeCallbacks(hideJumpPillTask);
                jumpBottomPill.postDelayed(hideJumpPillTask, JUMP_AUTO_HIDE_MS);
            }
        }
    }

    private void setJumpPillVisible(boolean visible) {
        if (jumpBottomPill == null || visible == jumpVisible) return;
        jumpVisible = visible;
        jumpBottomPill.animate().cancel();
        if (visible) {
            if (jumpBottomPill.getVisibility() != View.VISIBLE) {
                jumpBottomPill.setVisibility(View.VISIBLE);
                jumpBottomPill.setTranslationY(Ui.dp(this, 8));
            }
            jumpBottomPill.animate().alpha(1f).translationY(0f).setDuration(150).start();
        } else {
            jumpBottomPill.animate().alpha(0f).translationY(Ui.dp(this, 8)).setDuration(160)
                    .withEndAction(() -> {
                        if (!jumpVisible) jumpBottomPill.setVisibility(View.GONE);
                    }).start();
        }
    }

    private void stepTextSize(int delta) {
        int next = Math.max(7, Math.min(28, textSizeDp + delta));
        if (next == textSizeDp) return;
        textSizeDp = next;
        getSharedPreferences("app", MODE_PRIVATE).edit().putInt("terminalTextSizeDp", textSizeDp).apply();
        host.setTextSizePx(Ui.dp(this, textSizeDp));
    }

    private void paint() {
        if (ctrlKey == null || altKey == null) return;
        styleKey(ctrlKey, ctrl);
        styleKey(altKey, alt);
    }

    private void styleKey(TextView k, boolean active) {
        int gap = Ui.dp(this, 3);
        int v = Ui.dp(this, 7);
        k.setTextColor(Ui.color(this, active ? R.color.onUser : R.color.text));
        applyKeyPill(k, Ui.color(this, active ? R.color.user : R.color.surface2), gap, v, gap, v, Ui.dp(this, 2));
    }

    private void sendKey(int keyCode) {
        int mod = (readControlKey() ? KeyHandler.KEYMOD_CTRL : 0)
                | (readAltKey() ? KeyHandler.KEYMOD_ALT : 0);
        view.handleKeyCode(keyCode, mod);
    }

    private void type(int codePoint) {
        view.inputCodePoint(codePoint, readControlKey(), readAltKey());
    }

    private void paste() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        if (text != null && slot != null && slot.session != null && slot.session.getEmulator() != null) {
            slot.session.getEmulator().paste(text.toString());
        }
    }

    private void showKeyboard() {
        showKeyboardInternal(true);
    }

    private void showKeyboardInternal(boolean userInitiated) {
        if (hardwareKeyboard) {
            if (view != null) view.requestFocus();
            return;
        }
        if (slot != null && userInitiated) slot.keyboardOpen = true;
        if (view != null) {
            restoringKeyboard = true;
            view.removeCallbacks(clearRestoringKeyboard);
            view.postDelayed(clearRestoringKeyboard, 350L);
            view.requestFocus();
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    // ---- TerminalSessionClient ----

    @Override public void onTextChanged(TerminalSession s) {
        if (isFinishing() || isDestroyed()) return;
        if (host != null) host.onSessionTextChanged();
    }
    @Override public void onTitleChanged(TerminalSession s) {
        if (isFinishing() || isDestroyed()) return;
        if (slot != null && slot.session == s) {
            slot.shellTitle = s.getTitle();
            updateTaskDescription();
        }
    }
    @Override public void onSessionFinished(TerminalSession s) {
        if (isFinishing() || isDestroyed()) return;
        if (slot != null && slot.session == s) {
            slot.session = null;
            removeWindow(slot);
        }
        finishAndRemoveTask();
    }
    @Override public void onCopyTextToClipboard(TerminalSession s, String text) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("终端", text));
        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
    }
    @Override public void onPasteTextFromClipboard(TerminalSession s) {
        if (host != null && host.isScrolledUp()) host.resetToBottom();
        paste();
    }
    @Override public void onBell(TerminalSession s) {}
    @Override public void onColorsChanged(TerminalSession s) {}
    @Override public void onTerminalCursorStateChange(boolean state) {}
    @Override public Integer getTerminalCursorStyle() { return null; }

    // ---- TerminalViewClient ----

    @Override public float onScale(float scale) {
        if (scale < 0.9f || scale > 1.1f) {
            stepTextSize(scale > 1 ? 1 : -1);
            return 1f;
        }
        return scale;
    }
    @Override public void onSingleTapUp(MotionEvent e) { showKeyboard(); }
    @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
    @Override public boolean shouldEnforceCharBasedInput() { return false; }
    @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
    @Override public boolean isTerminalViewSelected() { return true; }
    @Override public void copyModeChanged(boolean copyMode) {}
    @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) {
        if (e != null && e.isCtrlPressed()) {
            if (e.isShiftPressed()) {
                if (keyCode == KeyEvent.KEYCODE_N) {
                    openNewWindow(this, Mode.HOST);
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_W) {
                    closeCurrentWindow();
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_T) {
                    openThemeSheet();
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_V) {
                    if (host != null && host.isScrolledUp()) host.resetToBottom();
                    paste();
                    return true;
                }
            } else {
                if (keyCode == KeyEvent.KEYCODE_EQUALS || keyCode == KeyEvent.KEYCODE_PLUS) {
                    stepTextSize(1);
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_MINUS) {
                    stepTextSize(-1);
                    return true;
                }
            }
        }
        if (!KeyEvent.isModifierKey(keyCode)
                && (e == null || !e.isSystem())
                && keyCode != KeyEvent.KEYCODE_BACK
                && keyCode != KeyEvent.KEYCODE_HOME
                && keyCode != KeyEvent.KEYCODE_POWER
                && keyCode != KeyEvent.KEYCODE_VOLUME_UP
                && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN
                && keyCode != KeyEvent.KEYCODE_VOLUME_MUTE) {
            if (host != null && host.isScrolledUp()) host.resetToBottom();
        }
        return false;
    }
    @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
    @Override public boolean onLongPress(MotionEvent e) { return false; }
    @Override public boolean readControlKey() {
        boolean on = ctrl;
        if (on) { ctrl = false; paint(); }
        return on;
    }
    @Override public boolean readAltKey() {
        boolean on = alt;
        if (on) { alt = false; paint(); }
        return on;
    }
    @Override public boolean readShiftKey() { return false; }
    @Override public boolean readFnKey() { return false; }
    @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) {
        if (host != null && host.isScrolledUp()) host.resetToBottom();
        return false;
    }
    @Override public void onEmulatorSet() {}

    // ---- logging ----

    @Override public void logError(String tag, String message) {}
    @Override public void logWarn(String tag, String message) {}
    @Override public void logInfo(String tag, String message) {}
    @Override public void logDebug(String tag, String message) {}
    @Override public void logVerbose(String tag, String message) {}
    @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
    @Override public void logStackTrace(String tag, Exception e) {}
}
