package cn.liuguang.cinema.catalog;

import android.app.Application;
import android.app.Activity;
import android.os.Bundle;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import cn.liuguang.cinema.data.SiteAccounts;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

/** The isolated UID has no credential-encrypted storage. Keep guest settings in
 * this application facade, scoped to the current verified archive and caller.
 * In the native helper process, provide a dedicated private scratch directory so
 * reviewed spiders that unpack ABI .so assets can call System.load without touching host data. */
final class DirectoryContext extends Application {
    private final Map<String, Preferences> stores = new HashMap<>();
    private final boolean isolated;
    private final ThreadLocal<DirectoryOptions.Edits> edits = new ThreadLocal<>();
    private final ThreadLocal<DirectoryNativeCredentials.Edits> nativeCreds = new ThreadLocal<>();
    private final java.util.concurrent.CopyOnWriteArrayList<DirectoryNativeCredentials.Edits> nativeCredStack =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Map<String, String> restoredNativeFileHashes = new HashMap<>();
    private final Set<String> nativeOwnedRelPaths = new HashSet<>();
    private final DirectoryNativeCredentials.Edits sessionNativeEdits = new DirectoryNativeCredentials.Edits();
    private volatile IReadPublic sessionNativeSink;
    private final com.github.catvod.utils.Path.NativeCredentialHook nativeFileHook =
        new com.github.catvod.utils.Path.NativeCredentialHook() {
            @Override public boolean preferLocalFile(File file) {
                return DirectoryContext.this.preferLocalNativeFile(file);
            }
            @Override public void onNativeFileWritten(File file, byte[] bytes) {
                DirectoryContext.this.captureNativeFileNow(file, bytes, true);
            }
            @Override public void onNativeFileDeleted(File file) {
                DirectoryContext.this.recordNativeFileDeleted(file);
            }
        };
    void editSettings(DirectoryOptions.Edits changes) {
        if (changes == null || isolated) edits.remove();
        else edits.set(changes);
    }
    void editNativeCredentials(DirectoryNativeCredentials.Edits changes) {
        if (changes == null || isolated) {
            DirectoryNativeCredentials.Edits prev = nativeCreds.get();
            nativeCreds.remove();
            if (prev != null) nativeCredStack.remove(prev);
        } else {
            DirectoryNativeCredentials.Edits prev = nativeCreds.get();
            if (prev != null && prev != changes) nativeCredStack.remove(prev);
            nativeCreds.set(changes);
            nativeCredStack.remove(changes);
            nativeCredStack.add(changes);
        }
    }
    private DirectoryOptions.Edits currentEdits() {
        DirectoryOptions.Edits changes = edits.get();
        return changes != null ? changes : DirectoryWindow.currentEdits(this);
    }
    private DirectoryNativeCredentials.Edits currentNativeCreds() {
        DirectoryNativeCredentials.Edits changes = nativeCreds.get();
        if (changes != null) return changes;
        changes = DirectoryWindow.currentNativeCreds(this);
        if (changes != null) return changes;
        if (isolated) return null;
        if (sessionNativeSink != null) return sessionNativeEdits;
        int size = nativeCredStack.size();
        return size > 0 ? nativeCredStack.get(size - 1) : sessionNativeEdits;
    }
    synchronized void restoreSettings(String raw) {
        if (isolated || raw == null || raw.isEmpty()) return;
        Map<String, Map<String,Object>> restored = DirectoryOptions.restore(raw);
        stores.clear();
        restored.forEach((namespace,values) -> {
            Preferences prefs = new Preferences(namespace);
            prefs.data.putAll(values);
            stores.put(namespace,prefs);
        });
    }
    private File existingScratchRoot() {
        if (isolated) return null;
        File current = cachedScratchRoot;
        if (current != null) return current;
        String key;
        synchronized (scratchInitLock) {
            if (scratchRoot != null) return scratchRoot;
            key = archiveKey;
        }
        if (key == null) return null;
        for (File base : new File[] { safeNoBackupDir(), safeCodeCacheDir(), safeCacheDir() }) {
            if (base == null) continue;
            File candidate = new File(new File(base, "spider-work"), key);
            if (candidate.isDirectory() && !Files.isSymbolicLink(candidate.toPath())) return candidate;
        }
        return null;
    }
    private File safeNoBackupDir() {
        try { return super.getNoBackupFilesDir(); } catch (Throwable ignored) { return null; }
    }
    private File safeCodeCacheDir() {
        try { return super.getCodeCacheDir(); } catch (Throwable ignored) { return null; }
    }
    private File safeCacheDir() {
        try { return super.getCacheDir(); } catch (Throwable ignored) { return null; }
    }
    synchronized void restoreNativeCredentials(String raw) {
        if (isolated || raw == null || raw.isEmpty()) return;
        try {
            org.json.JSONObject root = new org.json.JSONObject(raw);
            org.json.JSONObject prefsObj = root.optJSONObject("prefs");
            int restoredPrefs = 0;
            if (prefsObj != null) {
                java.util.Iterator<String> nsIt = prefsObj.keys();
                while (nsIt.hasNext()) {
                    String ns = nsIt.next();
                    org.json.JSONObject fields = prefsObj.optJSONObject(ns);
                    if (fields == null) continue;
                    Preferences prefs;
                    synchronized (this) { prefs = stores.computeIfAbsent(ns, Preferences::new); }
                    java.util.Iterator<String> kIt = fields.keys();
                    while (kIt.hasNext()) {
                        String key = kIt.next();
                        Object value = fields.opt(key);
                        synchronized (prefs) {
                            boolean before = prefs.data.containsKey(key);
                            DirectoryNativeCredentials.restorePrefEntry(prefs.data, prefs.localOverrides, prefs.locallyCleared, key, value);
                            if (value instanceof String && (before || prefs.data.get(key) != null)) restoredPrefs++;
                        }
                    }
                }
            }
            org.json.JSONObject filesObj = root.optJSONObject("files");
            int restoredFiles = 0;
            // Never delete untracked disk credential files during session init:
            // async QR poll writes or previously uncaptured refreshes may live on disk.
            if (filesObj != null) {
                java.util.Iterator<String> fIt = filesObj.keys();
                while (fIt.hasNext()) {
                    String rel = fIt.next();
                    Object content = filesObj.opt(rel);
                    if (!(content instanceof String)) continue;
                    byte[] bytes = ((String) content).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    if (!DirectoryNativeCredentials.isEligibleFile(rel, bytes)) continue;
                    File target = resolveRelativeScratch(rel);
                    if (target == null || Files.isSymbolicLink(target.toPath())) continue;
                    synchronized (syncCredLock) {
                        String hash = DirectoryNativeCredentials.sha256Hex(bytes);
                        try {
                            byte[] diskBytes = target.isFile() && !Files.isSymbolicLink(target.toPath()) &&
                                target.length() <= DirectoryNativeCredentials.MAX_FILE_BYTES
                                ? Files.readAllBytes(target.toPath()) : null;
                            String diskHash = diskBytes != null ? DirectoryNativeCredentials.sha256Hex(diskBytes) : null;
                            boolean unmodifiedSynced = diskHash != null && syncedCredentialFiles.contains(target) &&
                                diskHash.equals(syncedFileHashes.get(target));
                            String priorHash = restoredNativeFileHashes.get(rel);
                            if (diskHash != null && !hash.equals(diskHash) && priorHash != null &&
                                !priorHash.equals(diskHash) && !unmodifiedSynced) {
                                // Local disk changed after our last sync (e.g. async QR poll) — keep it and push it up.
                                restoredNativeFileHashes.put(rel, diskHash);
                                String localContent = new String(diskBytes, java.nio.charset.StandardCharsets.UTF_8);
                                stageSingleNativeFile(rel, localContent);
                                restoredFiles++;
                                continue;
                            }
                            restoredNativeFileHashes.put(rel, hash);
                            if (unmodifiedSynced || (diskHash != null && hash.equals(diskHash))) continue;
                            if (!target.getParentFile().isDirectory()) target.getParentFile().mkdirs();
                            target.setWritable(true, true);
                            try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                                out.write(bytes);
                            }
                            chmodOwnerOnly(target, false);
                            restoredFiles++;
                        } catch (Throwable e) {
                            DirectoryNativeCredentials.debugLog("restore file failed rel=" + rel + " ex=" + e.getClass().getSimpleName());
                        }
                    }
                }
            }
            if (restoredPrefs > 0 || restoredFiles > 0) {
                DirectoryNativeCredentials.debugLog("restored native prefs=" + restoredPrefs + " files=" + restoredFiles);
            }
        } catch (Throwable e) {
            DirectoryNativeCredentials.debugLog("restoreNativeCredentials parse failed ex=" + e.getClass().getSimpleName());
        }
    }
    private File resolveRelativeScratch(String rel) {
        if (isolated || rel == null) return null;
        String[] parts = rel.split("/");
        if (parts.length < 2 || parts.length > 6) return null;
        File base = scratchDir(parts[0]);
        if (base == null) return null;
        File current = base;
        for (int i = 1; i < parts.length - 1; i++) {
            current = privateDirectory(current, parts[i]);
        }
        return new File(current, parts[parts.length - 1]);
    }
    private final ThreadLocal<IReadPublic> cookieBridge = new ThreadLocal<>();
    private final ThreadLocal<IReadPublic> nativeSink = new ThreadLocal<>();
    private final java.util.concurrent.CopyOnWriteArrayList<IReadPublic> cookieBridgeStack =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.CopyOnWriteArrayList<IReadPublic> nativeSinkStack =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile boolean activeMapped;
    void setNativeSink(IReadPublic sink) {
        if (sink == null || isolated) {
            IReadPublic prev = nativeSink.get();
            nativeSink.remove();
            if (prev != null) nativeSinkStack.remove(prev);
        } else {
            IReadPublic prev = nativeSink.get();
            if (prev != null && prev != sink) nativeSinkStack.remove(prev);
            nativeSink.set(sink);
            nativeSinkStack.remove(sink);
            nativeSinkStack.add(sink);
            sessionNativeSink = sink;
        }
    }
    void requestStoragePermission() {
        if (isolated) return;
        IReadPublic sink = currentNativeSink();
        if (sink != null) {
            try { sink.requestStoragePermission(); } catch (Throwable ignored) {}
        }
    }
    private IReadPublic currentNativeSink() {
        IReadPublic sink = nativeSink.get();
        if (sink != null) return sink;
        sink = DirectoryWindow.currentNativeSink(this);
        if (sink != null) return sink;
        if (isolated) return null;
        int size = nativeSinkStack.size();
        if (size > 0) return nativeSinkStack.get(size - 1);
        if (sessionNativeSink != null) return sessionNativeSink;
        return currentCookieBridge();
    }
    void setCookieBridge(IReadPublic network) {
        if (network == null || isolated) {
            IReadPublic prev = cookieBridge.get();
            cookieBridge.remove();
            if (prev != null) cookieBridgeStack.remove(prev);
            com.github.catvod.utils.Path.setCredentialBridge(null);
        } else {
            IReadPublic prev = cookieBridge.get();
            if (prev != null && prev != network) cookieBridgeStack.remove(prev);
            cookieBridge.set(network);
            cookieBridgeStack.remove(network);
            cookieBridgeStack.add(network);
            com.github.catvod.utils.Path.setCredentialBridge(key -> mapped(key, false, null));
        }
    }
    void setActiveMapped(boolean value) { activeMapped = value; }
    boolean hasCookieBridge() { return cookieBridge.get() != null || (!isolated && !cookieBridgeStack.isEmpty()); }
    private IReadPublic currentCookieBridge() {
        IReadPublic bridge = cookieBridge.get();
        if (bridge != null) return bridge;
        bridge = DirectoryWindow.currentCookieBridge(this);
        if (bridge != null) return bridge;
        if (isolated) return null;
        int size = cookieBridgeStack.size();
        return size > 0 ? cookieBridgeStack.get(size - 1) : null;
    }
    private boolean hasLiveCookieBridge() {
        return currentCookieBridge() != null;
    }
    /** Delete disk credential files matching the given provider when explicitly cleared by the user. */
    void clearNativeProviderFiles(cn.liuguang.cinema.data.LoginSite provider) {
        if (isolated || provider == null) return;
        synchronized (syncCredLock) {
            File root = cachedScratchRoot;
            if (root == null) return;
            for (String relDir : SNAPSHOT_DIRS) {
                clearProviderFilesInDir(new File(root, relDir), relDir, 1, provider);
            }
        }
    }
    private void clearProviderFilesInDir(File dir, String relDir, int depth, cn.liuguang.cinema.data.LoginSite provider) {
        if (depth > 5 || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (Files.isSymbolicLink(f.toPath())) continue;
            String rel = relDir + "/" + f.getName();
            if (f.isDirectory()) {
                clearProviderFilesInDir(f, rel, depth + 1, provider);
            } else if (f.isFile() && !syncedCredentialFiles.contains(f) &&
                DirectoryNativeCredentials.providerForFile(rel) == provider) {
                try { f.setWritable(true, true); f.delete(); } catch (Throwable ignored) {}
            }
        }
    }
    private static final String TRANSIENT_IPC_ERROR = "\u0000TRANSIENT_IPC_ERROR";
    private String mapped(String key, boolean write, String value) {
        String res = mappedStrict(key, write, value);
        return TRANSIENT_IPC_ERROR.equals(res) ? "" : res;
    }
    private String mappedStrict(String key, boolean write, String value) {
        IReadPublic bridge = currentCookieBridge();
        if (bridge == null || key == null || key.length() > 48) return null;
        // Never send oversized writes across Binder. Preserve unrelated
        // private keys even when their names happen to contain "cookie".
        if (value != null && value.length() > 8192) return mapped(key, false, null) == null ? null : "";
        try {
            String result = bridge.cookie(key, write, value == null ? "" : value);
            return "-".equals(result) ? null : (result == null ? "" : result);
        } catch (android.os.RemoteException ex) { return TRANSIENT_IPC_ERROR; }
    }
    private final Object scratchInitLock = new Object();
    private final Object syncCredLock = new Object();
    private volatile File cachedScratchRoot;
    private File scratchRoot;
    private String archiveKey;
    private boolean persistent;
    DirectoryContext(Context base) { this(base, true); }
    DirectoryContext(Context base, boolean isolated) {
        this.isolated = isolated;
        attachBaseContext(base);
        if (!isolated) com.github.catvod.utils.Path.addNativeCredentialHook(nativeFileHook);
    }
    @Override public Context getApplicationContext() { return this; }
    // Some catalog adapters resolve their delegate via context.getClassLoader()
    // instead of their own Class. Never use another repository's loader.
    private volatile ClassLoader archiveLoader;
    void setArchiveLoader(ClassLoader value) { archiveLoader = value; }
    @Override public ClassLoader getClassLoader() {
        ClassLoader loader = archiveLoader;
        return loader == null ? super.getClassLoader() : loader;
    }

    // This Application is a per-archive facade, so Android will not dispatch
    // lifecycle events to it. Forward only the actual window owned by this runtime.
    private final java.util.concurrent.CopyOnWriteArrayList<ActivityLifecycleCallbacks> observers =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile Activity currentWindow;
    @Override public void registerActivityLifecycleCallbacks(ActivityLifecycleCallbacks observer) {
        if (!isolated && observer != null) observers.addIfAbsent(observer);
    }
    @Override public void unregisterActivityLifecycleCallbacks(ActivityLifecycleCallbacks observer) {
        observers.remove(observer);
    }
    private void dispatch(Activity activity, java.util.function.Consumer<ActivityLifecycleCallbacks> call) {
        if (activity != currentWindow) return;
        DirectoryWindow.dispatchNetwork(this, activity, () -> {
            for (ActivityLifecycleCallbacks observer : observers) {
                try { call.accept(observer); }
                catch (RuntimeException | LinkageError ignored) { /* A component cannot abort host cleanup. */ }
            }
        });
    }
    void attachWindow(Activity activity, Bundle state) {
        if (isolated) return;
        currentWindow = activity;
        dispatch(activity, callback -> callback.onActivityCreated(activity, state));
    }
    void windowStarted(Activity activity) { dispatch(activity, callback -> callback.onActivityStarted(activity)); }
    void windowResumed(Activity activity) { dispatch(activity, callback -> callback.onActivityResumed(activity)); }
    void windowPaused(Activity activity) { dispatch(activity, callback -> callback.onActivityPaused(activity)); }
    void windowStopped(Activity activity) { dispatch(activity, callback -> callback.onActivityStopped(activity)); }
    void detachWindow(Activity activity) {
        dispatch(activity, callback -> callback.onActivityDestroyed(activity));
        if (currentWindow == activity) currentWindow = null;
    }

    public String localScopeToken() {
        synchronized (scratchInitLock) {
            return archiveKey != null ? "archive:" + archiveKey : (isolated ? "isolated" : "runtime");
        }
    }

    void setArchiveKey(String key) {
        if (isolated || key == null || key.isEmpty()) return;
        if (!key.matches("[a-f0-9]{64}")) throw new IllegalArgumentException();
        synchronized (scratchInitLock) {
            if (key.equals(archiveKey)) return;
            if (archiveKey != null) throw new IllegalStateException();
            archiveKey = key;
            persistent = true;
            scratchRoot = null;
            cachedScratchRoot = null;
        }
    }

    private static void chmodOwnerOnly(File file, boolean directory) {
        runCatchingSet(file, directory);
    }
    private static void runCatchingSet(File file, boolean directory) {
        try {
            file.setReadable(true, true);
            file.setWritable(true, true);
            if (directory) file.setExecutable(true, true);
            else file.setExecutable(false, false);
        } catch (Throwable ignored) {}
    }
    private static void makeReadOnly(File file) {
        try {
            file.setWritable(false, false);
            file.setReadable(true, true);
            file.setExecutable(false, false);
        } catch (Throwable ignored) {}
    }
    private static boolean archiveFile(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".so") || lower.matches(".*\\.so(?:\\.[0-9]{1,4}){1,3}") ||
                lower.endsWith(".dex") || lower.endsWith(".jar");
    }
    private static void lockdown(File file) {
        if (file == null || Files.isSymbolicLink(file.toPath()) || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) lockdown(child);
            chmodOwnerOnly(file, true);
        } else if (archiveFile(file.getName())) {
            makeReadOnly(file);
        }
    }
    private static void normalizeDirsAndDataFiles(File file) {
        if (file == null || Files.isSymbolicLink(file.toPath()) || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) {
                normalizeDirsAndDataFiles(child);
            }
            chmodOwnerOnly(file, true);
        } else if (!archiveFile(file.getName())) {
            // Keep extracted .so/.dex/.jar read-only for API 34+ DCL safety,
            // but restore write permission on data/config/db/credential files.
            chmodOwnerOnly(file, false);
        }
    }

    int lockdownScratch() {
        if (isolated) return 0;
        File root = cachedScratchRoot;
        if (root == null) return 0;
        lockdown(root);
        return 1;
    }

    void normalizeScratchDirectories() {
        if (isolated) return;
        normalizeDirsAndDataFiles(cachedScratchRoot);
    }

    private static File privateDirectory(File parent, String child) {
        if (child.isEmpty() || child.equals(".") || child.equals("..") ||
                child.indexOf('/') >= 0 || child.indexOf('\\') >= 0 || child.indexOf('\0') >= 0)
            throw new IllegalArgumentException();
        File dir = new File(parent, child);
        if (Files.isSymbolicLink(dir.toPath()))
            throw new SecurityException("Directory storage symlink rejected");
        if (!dir.isDirectory()) {
            if (!parent.isDirectory() && !Files.isSymbolicLink(parent.toPath())) {
                parent.mkdirs();
            }
            if (!dir.mkdirs() && !dir.isDirectory())
                throw new IllegalStateException("Directory storage unavailable");
            chmodOwnerOnly(dir, true);
        }
        return dir;
    }

    private File ensureScratchRoot() {
        File existing = cachedScratchRoot;
        if (existing != null) {
            if (Files.isSymbolicLink(existing.toPath())) throw new SecurityException();
            return existing;
        }
        synchronized (scratchInitLock) {
            if (scratchRoot == null) {
                // Persistent spider scratch belongs in noBackupFilesDir so the OS cannot purge saved QR creds.
                File base = persistent ? safeNoBackupDir() : safeCodeCacheDir();
                if (base == null) base = safeCodeCacheDir();
                if (base == null) base = safeCacheDir();
                if (base == null) throw new SecurityException("Directory storage unavailable");
                File parent = privateDirectory(base, "spider-work");
                String name = archiveKey != null
                    ? archiveKey
                    : UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                scratchRoot = privateDirectory(parent, name);
                if (persistent && archiveKey != null) {
                    File legacyBase = safeCodeCacheDir();
                    if (legacyBase != null && !legacyBase.equals(base)) {
                        File legacyRoot = new File(new File(legacyBase, "spider-work"), archiveKey);
                        if (legacyRoot.isDirectory() && !Files.isSymbolicLink(legacyRoot.toPath())) {
                            migrateTextFiles(legacyRoot, scratchRoot);
                        }
                    }
                }
                cachedScratchRoot = scratchRoot;
            }
            if (Files.isSymbolicLink(scratchRoot.toPath())) throw new SecurityException();
            return scratchRoot;
        }
    }

    private File scratchDir(String child) {
        if (isolated) return null;
        return privateDirectory(ensureScratchRoot(), child);
    }

    private static void migrateTextFiles(File fromRoot, File toRoot) {
        for (String relDir : SNAPSHOT_DIRS) {
            File srcDir = new File(fromRoot, relDir);
            if (!srcDir.isDirectory() || Files.isSymbolicLink(srcDir.toPath())) continue;
            File[] children = srcDir.listFiles();
            if (children == null) continue;
            for (File f : children) {
                if (!f.isFile() || Files.isSymbolicLink(f.toPath()) || f.length() > DirectoryNativeCredentials.MAX_FILE_BYTES) continue;
                String rel = relDir + "/" + f.getName();
                if (!DirectoryNativeCredentials.isEligibleFile(rel, null)) continue;
                File dst = new File(toRoot, rel);
                if (dst.exists() || Files.isSymbolicLink(dst.toPath())) continue;
                try {
                    File parent = dst.getParentFile();
                    if (parent != null && !parent.isDirectory()) parent.mkdirs();
                    byte[] bytes = Files.readAllBytes(f.toPath());
                    if (DirectoryNativeCredentials.isEligibleFile(rel, bytes)) {
                        try (java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) { out.write(bytes); }
                        chmodOwnerOnly(dst, false);
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    private final Set<File> syncedCredentialFiles = new HashSet<>();
    private final Map<File, String> syncedFileProviders = new HashMap<>();
    private final Map<File, String> syncedFileHashes = new HashMap<>();
    private final Map<File, Long> syncedFileLengths = new HashMap<>();
    private final Map<File, Long> syncedFileMtimes = new HashMap<>();
    private static final String[][] SHARED_FILE_MAP = {
        { "quark_cookie", "quark_cookie.txt", "quark.txt", "quark.cookie", "qk.cookie", ".quark", "quark_ck.txt", "quark_cookie", "quarkcookie.txt", "quark_pan_cookie.txt", "quark_token.txt", "quark_token", "qk_cookie.txt", "cookie_quark.txt", "pan_quark.txt", "qk.txt" },
        { "uc_cookie", "uc_cookie.txt", "uc.txt", "uc.cookie", ".uc", "uc_ck.txt", "uc_ck", "uc_cookie", "uccookie.txt", "uc_pan_cookie.txt", "cookie_uc.txt", "pan_uc.txt", "uc_token.txt", "uc_token", "uctvtoken", "uctvtoken.txt" },
        { "baidu_cookie", "baidu_cookie.txt", "baidu.txt", "baidu.cookie", "bd.cookie", ".baidu", "baidu_ck.txt", "baiducookie.txt", "baidu_pan_cookie.txt", "bd_cookie.txt", "bd_ck.txt", "bd_cookie", "baidu_cookie", "cookie_baidu.txt", "pan_baidu.txt" },
        { "baidu_bduss", "bduss.txt", "baidu_bduss.txt", "bduss" },
        { "bili_cookie", "bili_cookie.txt", "bili.cookie", "bilibili_cookie.txt", "bilibili.cookie", "bilicookie.txt", ".bilibili_cookie", "bili.txt", "bilibili.txt", "bili_ck.txt", "bili_cookie", "cookie_bili.txt", "cookie_bilibili.txt" },
        { "ali_access_token", "ali_access_token.txt", "alipan_access_token.txt", "aliyun_access_token.txt", "ali_token.txt", "aliyun_token.txt", "alipan_token.txt", "ali_token", "aliyun_token", "alipan_token", "alipan_access_token", "ali.txt", "aliyun.txt", "ali.cookie", "aliyun.cookie", "alipan.cookie", "ali_tk.txt", "ali_tk", ".ali", ".aliyun" }
    };
    private static final Set<String> STATIC_FILE_SUBDIRS = new HashSet<>(java.util.Arrays.asList(
        "TV", "tv", "TVBox", "tvbox", "sdcard", "aowu", "Pizazz"
    ));

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format(java.util.Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Throwable ignored) { return ""; }
    }

    private File[] credentialDirs() {
        File files = scratchDir("files");
        File cache = scratchDir("cache");
        File extFiles = scratchDir("ext_files");
        File extCache = scratchDir("ext_cache");
        if (files == null || cache == null || extFiles == null || extCache == null) return new File[0];
        File sdcard = privateDirectory(files, "sdcard");
        List<File> list = new ArrayList<>(32);
        Collections.addAll(list,
            files, privateDirectory(files, "TV"), privateDirectory(files, "tv"),
            privateDirectory(files, "TVBox"), privateDirectory(files, "tvbox"),
            privateDirectory(files, "aowu"), privateDirectory(files, "Pizazz"),
            sdcard, privateDirectory(sdcard, "TV"), privateDirectory(sdcard, "tv"),
            privateDirectory(sdcard, "TVBox"), privateDirectory(sdcard, "tvbox"),
            cache, privateDirectory(cache, "TV"), privateDirectory(cache, "tv"),
            privateDirectory(cache, "TVBox"),
            extFiles, privateDirectory(extFiles, "TV"), privateDirectory(extFiles, "tv"),
            extCache, privateDirectory(extCache, "TV"), privateDirectory(extCache, "tv")
        );
        // Project into up to 16 existing non-symlink spider subdirectories under files/
        // (e.g. files/<spider>/quark.cookie) without hardcoding every repository name.
        File[] children = files.listFiles();
        if (children != null) {
            int added = 0;
            for (File child : children) {
                if (added >= 16) break;
                String name = child.getName();
                if (STATIC_FILE_SUBDIRS.contains(name) || !child.isDirectory() || Files.isSymbolicLink(child.toPath())) continue;
                if (name.startsWith(".") || name.equals("cache") || name.equals("tmp")) continue;
                list.add(child);
                added++;
            }
        }
        return list.toArray(new File[0]);
    }

    void ensureStandardDirs() {
        if (isolated) return;
        credentialDirs();
    }

    private void removeSyncedFileIfUnmodified(File target) {
        if (!syncedCredentialFiles.contains(target)) return;
        String recordedHash = syncedFileHashes.get(target);
        boolean delete = true;
        if (target.exists() && !Files.isSymbolicLink(target.toPath())) {
            // Preserve a file that a native QR scan overwrote with different credentials.
            if (recordedHash != null && !recordedHash.isEmpty() && target.isFile() && target.length() <= DirectoryNativeCredentials.MAX_FILE_BYTES) {
                try {
                    String currentHash = sha256Hex(Files.readAllBytes(target.toPath()));
                    if (!currentHash.isEmpty() && !recordedHash.equals(currentHash)) {
                        delete = false;
                    }
                } catch (Throwable ignored) {}
            }
            if (delete) {
                target.setWritable(true, true);
                target.delete();
            }
        }
        syncedCredentialFiles.remove(target);
        syncedFileProviders.remove(target);
        syncedFileHashes.remove(target);
        syncedFileLengths.remove(target);
        syncedFileMtimes.remove(target);
    }

    /** Project explicitly SHARED credentials into ephemeral per-session scratch files so
     * JAR-first spiders bundling their own com.github.catvod.utils.Path can read them.
     * Never projects LINKED markers, never runs in isolated/private mode, and clears on revoke/close. */
    void syncSharedCredentialFiles(boolean enabled) {
        if (isolated) return;
        synchronized (syncCredLock) {
            if (!enabled) {
                clearSharedCredentialFilesLocked();
                return;
            }
            if (currentCookieBridge() == null) {
                // Concurrent teardown may transiently detach the bridge; never wipe active files.
                return;
            }
            File[] dirs = credentialDirs();
            if (dirs.length == 0) return;
            int writes = 0;
            for (String[] row : SHARED_FILE_MAP) {
                String value = mappedStrict(row[0], false, null);
                if (TRANSIENT_IPC_ERROR.equals(value)) continue;
                boolean shareable = value != null && !value.isEmpty() && !value.contains("lg_site=");
                byte[] bytes = shareable ? value.getBytes(java.nio.charset.StandardCharsets.UTF_8) : null;
                String hash = shareable ? sha256Hex(bytes) : "";
                for (int i = 1; i < row.length; i++) {
                    for (File dir : dirs) {
                        File target = new File(dir, row[i]);
                        if (shareable) {
                            try {
                                if (Files.isSymbolicLink(target.toPath())) continue;
                                String rel = relativeScratchPath(target);
                                boolean trackedSynced = syncedCredentialFiles.contains(target);
                                if (target.isFile() && target.length() > 0 && target.length() <= DirectoryNativeCredentials.MAX_FILE_BYTES) {
                                    String diskHash = sha256Hex(Files.readAllBytes(target.toPath()));
                                    if (hash.equals(diskHash)) {
                                        markSyncedFile(target, row[0], hash, bytes.length);
                                        continue;
                                    }
                                    boolean modifiedPlaceholder = trackedSynced && !diskHash.equals(syncedFileHashes.get(target));
                                    if (modifiedPlaceholder || (rel != null && (nativeOwnedRelPaths.contains(rel) ||
                                        restoredNativeFileHashes.containsKey(rel)))) {
                                        // A native scan, Vault restore or Path.write owns this file now.
                                        untrackSyncedFile(target);
                                        if (rel != null) nativeOwnedRelPaths.add(rel);
                                        continue;
                                    }
                                }
                                if (syncedCredentialFiles.contains(target) &&
                                    hash.equals(syncedFileHashes.get(target)) &&
                                    target.isFile() &&
                                    Long.valueOf(bytes.length).equals(syncedFileLengths.get(target)) &&
                                    Long.valueOf(target.lastModified()).equals(syncedFileMtimes.get(target))) {
                                    continue;
                                }
                                try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                                    out.write(bytes);
                                }
                                chmodOwnerOnly(target, false);
                                markSyncedFile(target, row[0], hash, bytes.length);
                                writes++;
                            } catch (Throwable e) {
                                DirectoryNativeCredentials.debugLog("sync placeholder failed file=" + target.getName() + " ex=" + e.getClass().getSimpleName());
                            }
                        } else {
                            // Never delete native-scanned credential files that were NOT synced by the host bridge.
                            removeSyncedFileIfUnmodified(target);
                        }
                    }
                }
            }
            if (writes > 0) DirectoryNativeCredentials.debugLog("synced shared placeholders writes=" + writes);
        }
    }

    private void markSyncedFile(File target, String provider, String hash, int length) {
        syncedCredentialFiles.add(target);
        syncedFileProviders.put(target, provider);
        syncedFileHashes.put(target, hash);
        syncedFileLengths.put(target, (long) length);
        syncedFileMtimes.put(target, target.lastModified());
    }

    private void untrackSyncedFile(File target) {
        syncedCredentialFiles.remove(target);
        syncedFileProviders.remove(target);
        syncedFileHashes.remove(target);
        syncedFileLengths.remove(target);
        syncedFileMtimes.remove(target);
    }

    /** Detect providers whose synced credential file in files/ was explicitly deleted or emptied. */
    void detectClearedSyncedProviders(boolean allowClear) {
        if (!allowClear || isolated || currentCookieBridge() == null) return;
        Set<String> cleared = new HashSet<>();
        synchronized (syncCredLock) {
            if (syncedFileProviders.isEmpty()) return;
            File root = cachedScratchRoot;
            File filesRoot = root == null ? null : new File(root, "files");
            if (filesRoot == null) return;
            String filesPrefix = filesRoot.getPath() + File.separator;
            for (Map.Entry<File, String> entry : syncedFileProviders.entrySet()) {
                File file = entry.getKey();
                if (!file.getPath().startsWith(filesPrefix)) continue;
                if (!file.exists() || file.length() == 0L) cleared.add(entry.getValue());
            }
        }
        for (String key : cleared) {
            mapped(key, true, "");
        }
    }

    private static final String[] SNAPSHOT_DIRS = { "files", "cache", "ext_files", "ext_cache", "no_backup" };

    private String relativeScratchPath(File file) {
        File root = cachedScratchRoot;
        if (root == null || file == null) return null;
        String rr = root.getAbsoluteFile().toPath().normalize().toString();
        String fp = file.getAbsoluteFile().toPath().normalize().toString();
        String prefix = rr.endsWith(File.separator) ? rr : rr + File.separator;
        if (!fp.startsWith(prefix)) return null;
        String rel = fp.substring(prefix.length()).replace(File.separatorChar, '/');
        return DirectoryNativeCredentials.safeRelPath(rel) ? rel : null;
    }

    private File resolveExistingScratch(String rel) {
        if (isolated || rel == null || !DirectoryNativeCredentials.safeRelPath(rel)) return null;
        File root = cachedScratchRoot;
        if (root == null) return null;
        File candidate = new File(root, rel);
        if (Files.isSymbolicLink(candidate.toPath())) return null;
        String normalized = candidate.getAbsoluteFile().toPath().normalize().toString();
        String rr = root.getAbsoluteFile().toPath().normalize().toString();
        String prefix = rr.endsWith(File.separator) ? rr : rr + File.separator;
        return normalized.startsWith(prefix) ? candidate : null;
    }

    private boolean preferLocalNativeFile(File file) {
        if (isolated || file == null || !file.isFile() || Files.isSymbolicLink(file.toPath())) return false;
        long len = file.length();
        if (len <= 0 || len > DirectoryNativeCredentials.MAX_FILE_BYTES) return false;
        String rel = relativeScratchPath(file);
        if (rel == null || !DirectoryNativeCredentials.isEligibleFile(rel, null)) return false;
        synchronized (syncCredLock) {
            try {
                String diskHash = sha256Hex(Files.readAllBytes(file.toPath()));
                if (syncedCredentialFiles.contains(file)) {
                    String syncedHash = syncedFileHashes.get(file);
                    if (syncedHash != null && syncedHash.equals(diskHash)) return false;
                    // Native credentials overwrote a synced placeholder in place.
                    nativeOwnedRelPaths.add(rel);
                    untrackSyncedFile(file);
                    return true;
                }
                boolean owned = nativeOwnedRelPaths.contains(rel) || restoredNativeFileHashes.containsKey(rel);
                if (owned && cn.liuguang.cinema.BuildConfig.DEBUG) {
                    DirectoryNativeCredentials.debugLog("prefer local native file rel=" + rel + " sha=" + diskHash.substring(0, 12));
                }
                return owned;
            } catch (Throwable e) {
                DirectoryNativeCredentials.debugLog("preferLocal check failed rel=" + rel + " ex=" + e.getClass().getSimpleName());
                return false;
            }
        }
    }

    private void stageSingleNativeFile(String rel, String content) {
        DirectoryNativeCredentials.Edits one = new DirectoryNativeCredentials.Edits();
        one.recordFile(rel, content);
        String delta = one.changes();
        IReadPublic sink = currentNativeSink();
        if (delta != null && sink != null) {
            try {
                sink.stageNativeCredentials(delta);
            } catch (Throwable e) {
                DirectoryNativeCredentials.debugLog("stage file failed rel=" + rel + " ex=" + e.getClass().getSimpleName());
            }
        }
    }

    private void captureNativeFileNow(File file, byte[] knownBytes, boolean fromPathWrite) {
        if (isolated || file == null || Files.isSymbolicLink(file.toPath())) return;
        byte[] bytes = knownBytes;
        try {
            if (bytes == null) {
                if (!file.isFile() || file.length() <= 0 || file.length() > DirectoryNativeCredentials.MAX_FILE_BYTES) return;
                bytes = Files.readAllBytes(file.toPath());
            }
            if (bytes.length == 0 || bytes.length > DirectoryNativeCredentials.MAX_FILE_BYTES) return;
            final byte[] finalBytes = bytes;
            String rel;
            synchronized (syncCredLock) {
                rel = relativeScratchPath(file);
                if (rel == null || !DirectoryNativeCredentials.isEligibleFile(rel, finalBytes)) return;
                if (!DirectoryNativeCredentials.isCredentialCacheCandidate(rel) &&
                    DirectoryNativeCredentials.providerForFile(rel) == null &&
                    !restoredNativeFileHashes.containsKey(rel) && !nativeOwnedRelPaths.contains(rel)) return;
                String hash = sha256Hex(finalBytes);
                untrackSyncedFile(file);
                nativeOwnedRelPaths.add(rel);
                restoredNativeFileHashes.put(rel, hash);
            }
            String content = new String(finalBytes, java.nio.charset.StandardCharsets.UTF_8);
            if (content.contains("lg_site=")) return;
            sessionNativeEdits.recordFile(rel, content);
            DirectoryNativeCredentials.Edits active = nativeCreds.get();
            if (active != null && active != sessionNativeEdits) active.recordFile(rel, content);
            stageSingleNativeFile(rel, content);
            if (cn.liuguang.cinema.BuildConfig.DEBUG) {
                DirectoryNativeCredentials.debugLog("captured native write rel=" + rel + " bytes=" + finalBytes.length +
                    " sha=" + sha256Hex(finalBytes).substring(0, 12) + " pathWrite=" + fromPathWrite);
            }
        } catch (Throwable e) {
            DirectoryNativeCredentials.debugLog("capture native write failed file=" + file.getName() + " ex=" + e.getClass().getSimpleName());
        }
    }

    private void recordNativeFileDeleted(File file) {
        if (isolated || file == null) return;
        String rel;
        synchronized (syncCredLock) {
            rel = relativeScratchPath(file);
            if (rel == null) return;
            untrackSyncedFile(file);
            nativeOwnedRelPaths.remove(rel);
            restoredNativeFileHashes.remove(rel);
        }
        if (!DirectoryNativeCredentials.isEligibleFile(rel, null)) return;
        sessionNativeEdits.recordFile(rel, null);
        DirectoryNativeCredentials.Edits active = nativeCreds.get();
        if (active != null && active != sessionNativeEdits) active.recordFile(rel, null);
        stageSingleNativeFile(rel, null);
        DirectoryNativeCredentials.debugLog("recorded native delete rel=" + rel);
    }

    private void collectSnapshotFiles(File dir, String relDir, int depth, Map<String, String> out) {
        if (depth > 5 || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        boolean inCache = relDir.equals("cache") || relDir.startsWith("cache/") ||
            relDir.equals("ext_cache") || relDir.startsWith("ext_cache/");
        for (File f : children) {
            if (Files.isSymbolicLink(f.toPath())) continue;
            String rel = relDir + "/" + f.getName();
            if (f.isDirectory()) {
                if (depth < 5) collectSnapshotFiles(f, rel, depth + 1, out);
                continue;
            }
            if (!f.isFile()) continue;
            if (!DirectoryNativeCredentials.isEligibleFile(rel, null)) continue;
            if (inCache && !DirectoryNativeCredentials.isCredentialCacheCandidate(rel)) continue;
            long len = f.length();
            if (len <= 0 || len > DirectoryNativeCredentials.MAX_FILE_BYTES) continue;
            try {
                byte[] bytes = Files.readAllBytes(f.toPath());
                String hash = sha256Hex(bytes);
                if (hash.isEmpty()) continue;
                if (syncedCredentialFiles.contains(f)) {
                    String syncedHash = syncedFileHashes.get(f);
                    if (syncedHash != null && syncedHash.equals(hash)) continue;
                }
                out.put(rel, hash);
            } catch (Throwable e) {
                DirectoryNativeCredentials.debugLog("snapshot read failed rel=" + rel + " ex=" + e.getClass().getSimpleName());
            }
        }
    }

    Map<String, String> snapshotTextFiles() {
        Map<String, String> out = new HashMap<>();
        if (isolated) return out;
        File root = cachedScratchRoot;
        if (root == null) return out;
        synchronized (syncCredLock) {
            for (String relDir : SNAPSHOT_DIRS) {
                File dir = new File(root, relDir);
                collectSnapshotFiles(dir, relDir, 1, out);
            }
            File[] rootChildren = root.listFiles();
            if (rootChildren != null) {
                for (File child : rootChildren) {
                    String name = child.getName();
                    if (child.isDirectory() && (name.startsWith("app_") || name.startsWith("ext_files_"))) {
                        collectSnapshotFiles(child, name, 1, out);
                    }
                }
            }
        }
        return out;
    }

    void diffNativeCredentialFiles(Map<String, String> before, DirectoryNativeCredentials.Edits target) {
        if (isolated || target == null) return;
        File root = cachedScratchRoot;
        if (root == null) return;
        synchronized (syncCredLock) {
            Map<String, String> beforeMap = before != null ? before : snapshotTextFiles();
            Map<String, String> after = snapshotTextFiles();
            Set<String> unmodifiedSyncedRels = new HashSet<>();
            for (File synced : syncedCredentialFiles) {
                String rel = relativeScratchPath(synced);
                if (rel == null || !synced.isFile() || synced.length() > DirectoryNativeCredentials.MAX_FILE_BYTES) continue;
                try {
                    String diskHash = sha256Hex(Files.readAllBytes(synced.toPath()));
                    if (diskHash.equals(syncedFileHashes.get(synced))) unmodifiedSyncedRels.add(rel);
                    else nativeOwnedRelPaths.add(rel);
                } catch (Throwable e) {
                    DirectoryNativeCredentials.debugLog("synced rel check failed rel=" + rel + " ex=" + e.getClass().getSimpleName());
                }
            }
            Map<String, Boolean> decisions = DirectoryNativeCredentials.fileRelsToPersist(
                beforeMap, after, new HashMap<>(restoredNativeFileHashes), unmodifiedSyncedRels);
            int captured = 0, removed = 0;
            for (Map.Entry<String, Boolean> decision : decisions.entrySet()) {
                String rel = decision.getKey();
                if (!decision.getValue()) {
                    File file = resolveExistingScratch(rel);
                    if (file != null && syncedCredentialFiles.contains(file)) continue;
                    target.recordFile(rel, null);
                    restoredNativeFileHashes.remove(rel);
                    nativeOwnedRelPaths.remove(rel);
                    removed++;
                    continue;
                }
                File file = resolveExistingScratch(rel);
                if (file == null || !file.isFile() || file.length() <= 0 || file.length() > DirectoryNativeCredentials.MAX_FILE_BYTES) continue;
                if (syncedCredentialFiles.contains(file) && unmodifiedSyncedRels.contains(rel)) continue;
                try {
                    byte[] bytes = Files.readAllBytes(file.toPath());
                    String diskHash = sha256Hex(bytes);
                    if (!diskHash.equals(after.get(rel))) continue;
                    if (syncedCredentialFiles.contains(file) && diskHash.equals(syncedFileHashes.get(file))) continue;
                    String content = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                    if (!DirectoryNativeCredentials.isEligibleFile(rel, bytes) || content.contains("lg_site=")) continue;
                    target.recordFile(rel, content);
                    restoredNativeFileHashes.put(rel, diskHash);
                    nativeOwnedRelPaths.add(rel);
                    untrackSyncedFile(file);
                    captured++;
                } catch (Throwable e) {
                    DirectoryNativeCredentials.debugLog("diff read failed rel=" + rel + " ex=" + e.getClass().getSimpleName());
                }
            }
            if (captured > 0 || removed > 0) {
                DirectoryNativeCredentials.debugLog("diff native files captured=" + captured + " removed=" + removed);
            }
        }
    }

    private void clearSharedCredentialFilesLocked() {
        if (syncedCredentialFiles.isEmpty()) return;
        List<File> targets = new ArrayList<>(syncedCredentialFiles);
        for (File file : targets) {
            try {
                removeSyncedFileIfUnmodified(file);
            } catch (Throwable ignored) {}
        }
        syncedCredentialFiles.clear();
        syncedFileProviders.clear();
        syncedFileHashes.clear();
        syncedFileLengths.clear();
        syncedFileMtimes.clear();
    }

    void clearSharedCredentialFiles() {
        synchronized (syncCredLock) {
            clearSharedCredentialFilesLocked();
        }
    }

    void cleanupScratch() {
        clearSharedCredentialFiles();
        com.github.catvod.utils.Path.removeNativeCredentialHook(nativeFileHook);
        sessionNativeSink = null;
        synchronized (syncCredLock) {
            restoredNativeFileHashes.clear();
            nativeOwnedRelPaths.clear();
        }
        cookieBridgeStack.clear();
        nativeSinkStack.clear();
        nativeCredStack.clear();
        activeMapped = false;
        synchronized (this) {
            stores.clear();
        }
        observers.clear();
        currentWindow = null;
        File dir = null;
        synchronized (scratchInitLock) {
            if (persistent) return;
            dir = scratchRoot;
            scratchRoot = null;
            cachedScratchRoot = null;
        }
        if (dir != null) deleteTree(dir);
    }

    private static void deleteTree(File file) {
        if (file == null) return;
        if (Files.isSymbolicLink(file.toPath())) { file.delete(); return; }
        if (!file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteTree(child);
            }
        }
        file.setWritable(true, true);
        file.delete();
    }

    @Override public File getCacheDir() {
        File dir = scratchDir("cache");
        return dir != null ? dir : super.getCacheDir();
    }

    @Override public File getFilesDir() {
        File dir = scratchDir("files");
        return dir != null ? dir : super.getFilesDir();
    }

    @Override public File getCodeCacheDir() {
        File dir = scratchDir("code_cache");
        return dir != null ? dir : super.getCodeCacheDir();
    }

    @Override public File getExternalCacheDir() {
        File dir = scratchDir("ext_cache");
        return dir != null ? dir : super.getExternalCacheDir();
    }

    @Override public File getNoBackupFilesDir() {
        File dir = scratchDir("no_backup");
        return dir != null ? dir : super.getNoBackupFilesDir();
    }

    @Override public File getDir(String name, int mode) {
        if (mode != MODE_PRIVATE || name == null) throw new SecurityException();
        File dir = scratchDir("app_" + name);
        return dir != null ? dir : super.getDir(name, mode);
    }

    @Override public File[] getExternalFilesDirs(String type) {
        return isolated ? super.getExternalFilesDirs(type) : new File[]{getExternalFilesDir(type)};
    }

    @Override public File[] getExternalCacheDirs() {
        return isolated ? super.getExternalCacheDirs() : new File[]{getExternalCacheDir()};
    }

    @Override public File getExternalFilesDir(String type) {
        String safe = (type == null || type.isEmpty() || type.contains("/") || type.contains("\\") || type.contains(".."))
            ? "ext_files" : "ext_files_" + type;
        File dir = scratchDir(safe);
        return dir != null ? dir : super.getExternalFilesDir(type);
    }
    @Override public File getDataDir() {
        if (isolated) return super.getDataDir();
        File files = scratchDir("files");
        return (files != null && scratchRoot != null) ? scratchRoot : super.getDataDir();
    }

    private File safeStreamFile(String name) {
        if (name == null || name.isEmpty() || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 ||
                name.indexOf('\0') >= 0 || name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("File name must not contain path separators");
        }
        return new File(getFilesDir(), name);
    }

    @Override public java.io.FileInputStream openFileInput(String name) throws java.io.FileNotFoundException {
        if (isolated) return super.openFileInput(name);
        return new java.io.FileInputStream(safeStreamFile(name));
    }

    private final class TrackingFileOutputStream extends java.io.FileOutputStream {
        private final File target;
        private boolean closed;
        TrackingFileOutputStream(File target, boolean append) throws java.io.FileNotFoundException {
            super(target, append);
            this.target = target;
        }
        @Override public synchronized void close() throws java.io.IOException {
            if (closed) return;
            closed = true;
            try {
                super.close();
            } finally {
                captureNativeFileNow(target, null, false);
            }
        }
    }

    @Override public java.io.FileOutputStream openFileOutput(String name, int mode) throws java.io.FileNotFoundException {
        if (isolated) return super.openFileOutput(name, mode);
        File target = safeStreamFile(name);
        boolean append = (mode & MODE_APPEND) != 0;
        if (target.exists()) target.setWritable(true, true);
        return new TrackingFileOutputStream(target, append);
    }

    @Override public File getFileStreamPath(String name) {
        return isolated ? super.getFileStreamPath(name) : safeStreamFile(name);
    }

    @Override public String[] fileList() {
        if (isolated) return super.fileList();
        String[] list = getFilesDir().list();
        return list == null ? new String[0] : list;
    }

    @Override public boolean deleteFile(String name) {
        if (isolated) return super.deleteFile(name);
        File target = safeStreamFile(name);
        if (target.exists()) target.setWritable(true, true);
        boolean deleted = target.delete();
        if (deleted) recordNativeFileDeleted(target);
        return deleted;
    }

    @Override public File getDatabasePath(String name) {
        if (isolated) return super.getDatabasePath(name);
        if (name != null && name.indexOf(File.separatorChar) >= 0) return new File(name);
        File dbDir = scratchDir("databases");
        return dbDir != null ? new File(dbDir, name == null ? "" : name) : super.getDatabasePath(name);
    }

    @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String name, int mode, android.database.sqlite.SQLiteDatabase.CursorFactory factory) {
        if (isolated) return super.openOrCreateDatabase(name, mode, factory);
        return android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory);
    }

    @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String name, int mode, android.database.sqlite.SQLiteDatabase.CursorFactory factory, android.database.DatabaseErrorHandler errorHandler) {
        if (isolated) return super.openOrCreateDatabase(name, mode, factory, errorHandler);
        return android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).getPath(), factory, errorHandler);
    }

    @Override public String[] databaseList() {
        if (isolated) return super.databaseList();
        File dbDir = scratchDir("databases");
        String[] list = dbDir == null ? null : dbDir.list();
        return list == null ? new String[0] : list;
    }

    @Override public boolean deleteDatabase(String name) {
        if (isolated) return super.deleteDatabase(name);
        File db = getDatabasePath(name);
        if (db.exists()) db.setWritable(true, true);
        return android.database.sqlite.SQLiteDatabase.deleteDatabase(db);
    }

    @SuppressWarnings("deprecation")
    @Override public synchronized SharedPreferences getSharedPreferences(String name, int mode) {
        int safeMode = (mode == MODE_PRIVATE || mode == MODE_MULTI_PROCESS) ? mode : MODE_PRIVATE;
        if (name == null || name.length() > 256 || (!stores.containsKey(name) && stores.size() >= 128))
            throw new IllegalArgumentException();
        return stores.computeIfAbsent(name, Preferences::new);
    }
    @Override public synchronized boolean deleteSharedPreferences(String name) {
        Preferences prefs = stores.remove(name);
        if (prefs != null) prefs.edit().clear().apply();
        return true;
    }

    private final class Preferences implements SharedPreferences {
        private final String namespace;
        Preferences(String namespace) { this.namespace = namespace; }
        private String mapped(String key, boolean write, String value) {
            return DirectoryContext.this.mapped(SiteAccounts.preferenceKey(namespace,key),write,value);
        }
        private Map<String, Object> data = new HashMap<>();
        private final Set<String> localOverrides = new HashSet<>();
        private final Set<String> locallyCleared = new HashSet<>();
        private final Set<OnSharedPreferenceChangeListener> listeners = Collections.newSetFromMap(new WeakHashMap<>());
        @Override public synchronized Map<String, ?> getAll() {
            Map<String, Object> out = new HashMap<>(data);
            if (currentCookieBridge() != null) {
                Set<String> keys = new HashSet<>(out.keySet());
                Collections.addAll(keys, "quark_cookie", "uc_cookie", "baidu_cookie", "bili_cookie", "bilibili_cookie",
                        "quark_ck", "uc_ck", "baidu_ck", "bili_ck", "bd_cookie", "bd_ck",
                        "quarkcookie", "uccookie", "baiducookie", "bilicookie",
                        "cookie_quark", "cookie_uc", "cookie_baidu", "cookie_bili", "cookie_bilibili",
                        "quark_pan_cookie", "uc_pan_cookie", "baidu_pan_cookie",
                        "pan_quark_cookie", "pan_uc_cookie", "pan_baidu_cookie",
                        "uc_token", "uctvtoken", "quark_token", "baidu_token", "bili_token", "bilibili_token",
                        "ali_access_token", "alipan_access_token", "aliyun_access_token", "ali_tk",
                        "cookie", "access_token", "SESSDATA", "BDUSS", "__puus", "__pus");
                for (String key : keys) {
                    if (localOverrides.contains(key) && data.containsKey(key)) continue;
                    String value = mapped(key, false, null);
                    if (value == null) continue;
                    if (value.isEmpty()) out.remove(key); else out.put(key, value);
                }
            }
            return out;
        }
        @Override public synchronized boolean contains(String key) {
            if (localOverrides.contains(key) && data.containsKey(key)) return true;
            String token = mapped(key,false,null);
            return token != null ? !token.isEmpty() : data.containsKey(key);
        }
        @Override public synchronized boolean getBoolean(String key, boolean empty) {
            Object raw = data.get(key);
            if (raw instanceof Boolean b) return b;
            if (raw instanceof String s) {
                if ("true".equalsIgnoreCase(s)) return true;
                if ("false".equalsIgnoreCase(s)) return false;
            }
            return empty;
        }
        @Override public synchronized int getInt(String key, int empty) {
            Object raw = data.get(key);
            if (raw instanceof Number n) return n.intValue();
            if (raw instanceof String s) {
                try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
            }
            return empty;
        }
        @Override public synchronized long getLong(String key, long empty) {
            Object raw = data.get(key);
            if (raw instanceof Number n) return n.longValue();
            if (raw instanceof String s) {
                try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
            }
            return empty;
        }
        @Override public synchronized float getFloat(String key, float empty) {
            Object raw = data.get(key);
            if (raw instanceof Number n) return n.floatValue();
            if (raw instanceof String s) {
                try { return Float.parseFloat(s.trim()); } catch (NumberFormatException ignored) {}
            }
            return empty;
        }
        @Override public synchronized String getString(String key, String empty) {
            String value = DirectoryNativeCredentials.resolvePrefString(data, localOverrides, key, empty,
                k -> mapped(k, false, null));
            if (cn.liuguang.cinema.BuildConfig.DEBUG &&
                    DirectoryNativeCredentials.shouldPreferLocalPref(localOverrides, data, key)) {
                Object raw = data.get(key);
                String text = raw instanceof String ? (String) raw : "";
                DirectoryNativeCredentials.debugLog("pref local hit key=" + key + " len=" + text.length() +
                    " sha=" + (text.isEmpty() ? "empty" : DirectoryNativeCredentials.sha256Hex(text).substring(0, 12)));
            }
            return value != null ? value : empty;
        }
        @SuppressWarnings("unchecked")
        @Override public synchronized Set<String> getStringSet(String key, Set<String> empty) {
            return (Set<String>) data.getOrDefault(key, empty);
        }
        @Override public synchronized void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { listeners.add(listener); }
        @Override public synchronized void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { listeners.remove(listener); }
        @Override public Editor edit() { return new Changes(); }

        private static boolean fits(Map<String,Object> values) {
            if (values.size() > 512) return false;
            long chars = 0;
            for (Map.Entry<String,Object> item : values.entrySet()) {
                chars += item.getKey().length() + 16;
                Object value = item.getValue();
                if (value instanceof String text) chars += text.length();
                if (value instanceof Set<?> set) {
                    if (set.size() > 1024) return false;
                    for (Object entry : set) if (entry instanceof String s) chars += s.length() + 8L;
                }
                if (chars > 262144) return false;
            }
            return true;
        }
        private final class Changes implements Editor {
            private final Map<String,Object> pending = new HashMap<>();
            private boolean clear;
            private synchronized Editor put(String key, Object value) {
                pending.put(Objects.requireNonNull(key),value);
                return this;
            }
            @Override public Editor putBoolean(String key, boolean value) { return put(key,value); }
            @Override public Editor putInt(String key, int value) { return put(key,value); }
            @Override public Editor putLong(String key, long value) { return put(key,value); }
            @Override public Editor putFloat(String key, float value) { return put(key,value); }
            @Override public Editor putString(String key, String value) { return put(key,value); }
            @Override public Editor putStringSet(String key, Set<String> value) {
                if (value == null) return put(key, null);
                Set<String> clean = new HashSet<>();
                for (String item : value) if (item != null) clean.add(item);
                return put(key, Collections.unmodifiableSet(clean));
            }
            @Override public Editor remove(String key) { return put(key,null); }
            @Override public synchronized Editor clear() { clear = true; return this; }
            @Override public void apply() { commit(); }
            @Override public synchronized boolean commit() {
                List<OnSharedPreferenceChangeListener> callbacks;
                Set<String> changed;
                IReadPublic stageSink = null;
                String stageDelta = null;
                synchronized (Preferences.this) {
                    Map<String,Object> next = clear ? new HashMap<>() : new HashMap<>(data);
                    if (clear) {
                        locallyCleared.addAll(data.keySet());
                        localOverrides.clear();
                    }
                    if (clear && currentCookieBridge() != null) {
                        Set<String> clearKeys = new HashSet<>(data.keySet());
                        Collections.addAll(clearKeys, "quark_cookie", "uc_cookie", "baidu_cookie", "bili_cookie",
                                "ali_access_token", "ali_tk", "quark_ck", "uc_ck", "baidu_ck", "bili_ck", "bd_cookie", "bd_ck",
                                "bilibili_cookie", "quarkcookie", "uccookie", "baiducookie", "bilicookie",
                                "cookie", "access_token");
                        for (String key : clearKeys) {
                            if (mapped(key, false, null) != null) mapped(key, true, "");
                        }
                    }
                    DirectoryNativeCredentials.Edits nativeEdits = isolated ? null : currentNativeCreds();
                    if (clear && nativeEdits != null) nativeEdits.recordPref(namespace, true, null, null);
                    pending.forEach((key,value) -> {
                        if (value == null || value instanceof String) {
                            String strVal = (String) value;
                            String existing = (strVal != null && !strVal.isEmpty()) ? mapped(key, false, null) : null;
                            String token = mapped(key, true, strVal);
                            boolean sameAsBridge = existing != null && !existing.isEmpty() && existing.equals(strVal);
                            boolean opaqueMarker = strVal != null && strVal.contains("lg_site=");
                            // Swallow clears, echoed unified-auth values, and opaque markers.
                            // Never drop a brand-new QR login write when the spider saves fresh credentials!
                            boolean bridgeManaged = token != null && hasLiveCookieBridge() &&
                                (strVal == null || strVal.isEmpty() || sameAsBridge || opaqueMarker);
                            if (bridgeManaged) {
                                next.remove(key);
                                localOverrides.remove(key);
                                if (strVal == null) locallyCleared.add(key);
                                return;
                            }
                            if (nativeEdits != null && !DirectoryOptions.accepts(namespace, key, value) && !opaqueMarker) {
                                nativeEdits.recordPref(namespace, false, key, strVal);
                                if (cn.liuguang.cinema.BuildConfig.DEBUG) {
                                    DirectoryNativeCredentials.debugLog("capture native pref ns=" + namespace + " key=" + key +
                                        " len=" + (strVal == null ? 0 : strVal.length()) + " sha=" +
                                        (strVal == null ? "clear" : DirectoryNativeCredentials.sha256Hex(strVal).substring(0, 12)));
                                }
                            }
                            if (strVal == null) {
                                localOverrides.remove(key);
                                locallyCleared.add(key);
                            } else {
                                localOverrides.add(key);
                                locallyCleared.remove(key);
                            }
                        } else if (nativeEdits != null && !DirectoryOptions.accepts(namespace, key, value)) {
                            nativeEdits.recordTypedPref(namespace, key, value);
                            localOverrides.add(key);
                            locallyCleared.remove(key);
                        } else {
                            if (value == null) localOverrides.remove(key); else localOverrides.add(key);
                        }
                        if (value == null) next.remove(key); else next.put(key,value);
                    });
                    if (!fits(next)) return false;
                    changed = new HashSet<>(data.keySet());
                    changed.addAll(next.keySet());
                    changed.removeIf(key -> Objects.equals(data.get(key),next.get(key)));
                    DirectoryOptions.Edits changes = currentEdits();
                    if (changes != null) changes.record(namespace,clear,pending,changed);
                    data = next;
                    clear = false;
                    pending.clear();
                    callbacks = new ArrayList<>(listeners);
                    if (nativeEdits != null) {
                        IReadPublic sink = currentNativeSink();
                        if (sink != null) {
                            stageDelta = nativeEdits.changes();
                            if (stageDelta != null) stageSink = sink;
                        }
                    }
                }
                // Binder staging must run outside Preferences.this so readers/writers never block on IPC.
                if (stageSink != null && stageDelta != null) {
                    try {
                        stageSink.stageNativeCredentials(stageDelta);
                    } catch (Throwable e) {
                        if (cn.liuguang.cinema.BuildConfig.DEBUG) {
                            DirectoryNativeCredentials.debugLog("stage pref failed ns=" + namespace + " ex=" + e.getClass().getSimpleName());
                        }
                    }
                }
                if (!callbacks.isEmpty() && !changed.isEmpty()) {
                    Runnable notify = () -> changed.forEach(key -> callbacks.forEach(callback ->
                            callback.onSharedPreferenceChanged(Preferences.this,key)));
                    if (Looper.myLooper() == Looper.getMainLooper()) notify.run();
                    else new Handler(Looper.getMainLooper()).post(notify);
                }
                return true;
            }
        }
    }
}
