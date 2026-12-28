package com.fongmi.android.tv;

import com.github.catvod.utils.Prefers;

/** Minimal FongMi Setting shim backed by scoped Prefers. */
public final class Setting {
    private Setting() {}
    public static String getUa() { return com.github.catvod.utils.Util.CHROME; }
    public static String getDoh() { return ""; }
    public static String getProxy() { return ""; }
    public static boolean isIncognito() { return false; }
    public static String get(String key, String fallback) { return Prefers.get(key, fallback); }
    public static void put(String key, Object value) { Prefers.put(key, value); }
}
