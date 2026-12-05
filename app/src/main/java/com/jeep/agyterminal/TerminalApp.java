package com.jeep.agyterminal;

import android.app.Application;

public final class TerminalApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        TerminalActivity.publishShortcuts(this);
    }
}
