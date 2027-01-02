package com.github.catvod;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Lightweight standard TVBox host facade for directory spiders. */
public final class Init {
    // Worker threads are pooled across archives. Bind the owning context for
    // each request and carry it explicitly through this facade's callbacks.
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();
    private static volatile Context ACTIVE_WINDOW_CONTEXT;
    private static volatile java.lang.ref.WeakReference<android.app.Activity> CUSTOM_ACTIVITY;
    private static volatile Handler MAIN_HANDLER;
    private static final ExecutorService EXECUTOR = new ThreadPoolExecutor(
            4, 24, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "catvod-compat");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
    private Init() {}
    public static void init(Application value) { init((Context) value); }
    public static void init(Context value) {
        if (value == null) CURRENT.remove();
        else CURRENT.set(value.getApplicationContext() == null ? value : value.getApplicationContext());
    }
    public static void setActiveWindowContext(Context value) { ACTIVE_WINDOW_CONTEXT = value; }
    public static void clearActiveWindowContext(Context expected) {
        if (expected != null && ACTIVE_WINDOW_CONTEXT == expected) ACTIVE_WINDOW_CONTEXT = null;
    }
    public static void clearActivity(android.app.Activity expected) {
        if (expected == null) return;
        java.lang.ref.WeakReference<android.app.Activity> ref = CUSTOM_ACTIVITY;
        if (ref != null && ref.get() == expected) CUSTOM_ACTIVITY = null;
    }
    public static void clearStaleActivity() {
        java.lang.ref.WeakReference<android.app.Activity> ref = CUSTOM_ACTIVITY;
        android.app.Activity value = ref != null ? ref.get() : null;
        if (value == null || value.isFinishing() || value.isDestroyed()) CUSTOM_ACTIVITY = null;
    }
    public static Context context() {
        Context local = CURRENT.get();
        return local != null ? local : ACTIVE_WINDOW_CONTEXT;
    }
    public static Context getContext() { return context(); }
    public static Context get() { return context(); }
    public static Application application() { return context() instanceof Application ? (Application) context() : null; }
    public static Handler handler() {
        Handler existing = MAIN_HANDLER;
        if (existing != null) return existing;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) {
                Handler created = new Handler(looper);
                MAIN_HANDLER = created;
                return created;
            }
        } catch (Throwable ignored) {}
        return null;
    }
    public static Handler getHandler() { return handler(); }
    public static ExecutorService executor() { return EXECUTOR; }
    public static void checkPermission() {
        try {
            cn.liuguang.cinema.catalog.DirectoryContextRequest.notifyStoragePermissionNeeded(context());
        } catch (Throwable ignored) {}
    }
    public static void setActivity(android.app.Activity activity) {
        CUSTOM_ACTIVITY = activity == null ? null : new java.lang.ref.WeakReference<>(activity);
    }
    private static Runnable bind(Runnable runnable) { return bind(runnable, false); }
    private static Runnable bind(Runnable runnable, boolean trackMain) {
        Context owner = context();
        com.github.catvod.utils.Path.CredentialLookup credBridge = com.github.catvod.utils.Path.getCredentialBridge();
        boolean allFiles = com.github.catvod.utils.Path.isAllFilesAllowed();
        if (owner == null) {
            Runnable callback = cn.liuguang.cinema.catalog.DirectoryWindow.bindCallback(runnable);
            if (callback != null) return callback;
        }
        Runnable body = cn.liuguang.cinema.catalog.DirectoryTransport.bind(() -> {
            Context previous = CURRENT.get();
            com.github.catvod.utils.Path.CredentialLookup prevBridge = com.github.catvod.utils.Path.getCredentialBridge();
            boolean prevAllFiles = com.github.catvod.utils.Path.isAllFilesAllowed();
            ClassLoader parent = Thread.currentThread().getContextClassLoader();
            try {
                init(owner);
                if (credBridge != null) com.github.catvod.utils.Path.setCredentialBridge(credBridge);
                com.github.catvod.utils.Path.setAllFilesAllowed(allFiles);
                if (owner != null) Thread.currentThread().setContextClassLoader(owner.getClassLoader());
                runnable.run();
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable ignored) {
                // Third-party spider callbacks posted to the compat pool or helper main looper
                // must not take down the entire directory process on optional hook/linkage faults.
            } finally {
                init(previous);
                com.github.catvod.utils.Path.setCredentialBridge(prevBridge);
                com.github.catvod.utils.Path.setAllFilesAllowed(prevAllFiles);
                Thread.currentThread().setContextClassLoader(parent);
            }
        });
        return trackMain ? cn.liuguang.cinema.catalog.DirectoryWindow.wrapMainWindow(body) : body;
    }
    public static void execute(Runnable runnable) { if (runnable != null) EXECUTOR.execute(bind(runnable)); }
    public static void run(Runnable runnable) { post(runnable); }
    public static void run(Runnable runnable, int delay) { postDelayed(runnable, delay); }
    public static void run(Runnable runnable, long delay) { postDelayed(runnable, delay); }
    public static void show(String message) {
        try { com.github.catvod.utils.Notify.show(message); } catch (Throwable ignored) {}
    }
    public static void show(String message, int duration) { show(message); }
    public static void post(Runnable runnable) {
        if (runnable == null) return;
        Runnable task = bind(runnable, true);
        if (cn.liuguang.cinema.catalog.DirectoryWindow.scheduleMainPost(task, 0L)) return;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) { new Handler(looper).post(task); return; }
        } catch (Throwable ignored) {}
        EXECUTOR.execute(task);
    }
    public static void post(Runnable runnable, int delay) { postDelayed(runnable, delay); }
    public static void post(Runnable runnable, long delay) { postDelayed(runnable, delay); }
    public static void postDelayed(Runnable runnable, long delay) {
        if (runnable == null) return;
        final long wait = Math.max(0L, Math.min(30_000L, delay));
        Runnable task = bind(runnable, true);
        if (cn.liuguang.cinema.catalog.DirectoryWindow.scheduleMainPost(task, wait)) return;
        try {
            Looper looper = Looper.getMainLooper();
            if (looper != null) { new Handler(looper).postDelayed(task, wait); return; }
        } catch (Throwable ignored) {}
        EXECUTOR.execute(() -> {
            if (wait > 0) {
                try { Thread.sleep(wait); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            task.run();
        });
    }
    private static void ensureWindow() {
        try {
            cn.liuguang.cinema.catalog.DirectoryWindow.ensureOpen();
        } catch (Throwable ignored) {}
    }
    public static android.app.Activity activity() { return getActivity(); }
    public static android.app.Activity getCurrentActivity() { return getActivity(); }
    public static android.app.Activity getActivity() {
        ensureWindow();
        android.app.Activity active = cn.liuguang.cinema.catalog.DirectoryWindow.currentActivity();
        clearStaleActivity();
        java.lang.ref.WeakReference<android.app.Activity> ref = CUSTOM_ACTIVITY;
        android.app.Activity custom = ref != null ? ref.get() : null;
        if (custom != null && (custom.isFinishing() || custom.isDestroyed())) custom = null;
        return active != null ? active : custom;
    }
}
