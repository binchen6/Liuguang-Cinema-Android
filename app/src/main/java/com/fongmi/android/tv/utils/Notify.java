package com.fongmi.android.tv.utils;

/** Minimal FongMi Notify shim. */
public final class Notify {
    private Notify() {}
    public static void show(String msg) { com.github.catvod.utils.Notify.show(msg); }
    public static void show(int resId) { com.github.catvod.utils.Notify.show(resId); }
    public static void dismiss() { com.github.catvod.utils.Notify.dismiss(); }
}
