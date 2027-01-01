package com.github.catvod.utils;

import android.content.Context;
import cn.liuguang.cinema.catalog.DirectoryTransport;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Bounded notification sink for spider calls; captures the latest short status message. */
public final class Notify {
    private static final int MAX_SCOPES = 64;
    private static final ThreadLocal<String> LAST = new ThreadLocal<>();
    private static final Map<Object, String> SCOPED = new ConcurrentHashMap<>();
    private Notify() {}

    private static Object key() {
        Object scope = DirectoryTransport.current();
        return scope != null ? scope : null;
    }

    public static void show(String message) {
        if (message != null && !message.trim().isEmpty()) {
            String clean = message.trim().substring(0, Math.min(240, message.trim().length()));
            Object scope = key();
            if (scope != null) {
                if (SCOPED.size() >= MAX_SCOPES && !SCOPED.containsKey(scope)) SCOPED.clear();
                SCOPED.put(scope, clean);
            } else LAST.set(clean);
        }
    }
    public static void show(int resId) {
        Context ctx = com.github.catvod.Init.context();
        if (ctx != null) {
            try { show(ctx.getString(resId)); } catch (Throwable ignored) {}
        }
    }
    public static void show(Context context, String message) { show(message); }
    public static void dismiss() {}
    public static void progress(Context context) {}
    public static Notify get() { return new Notify(); }
    public static String consumeLast() {
        Object scope = key();
        if (scope != null) {
            String value = SCOPED.remove(scope);
            if (value != null) return value;
        }
        String value = LAST.get();
        LAST.remove();
        return value == null ? "" : value;
    }
    public static void clear() {
        Object scope = key();
        if (scope != null) SCOPED.remove(scope);
        LAST.remove();
    }
    public static void log(String message) {}
    public static void log(Throwable error) {}
}
