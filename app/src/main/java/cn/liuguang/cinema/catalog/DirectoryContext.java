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
    private final java.util.concurrent.atomic.AtomicReference<DirectoryNativeCredentials.Edits> activeNativeCreds =
        new java.util.concurrent.atomic.AtomicReference<>();
    void editSettings(DirectoryOptions.Edits changes) {
        if (changes == null || isolated) edits.remove();
        else edits.set(changes);
    }
    void editNativeCredentials(DirectoryNativeCredentials.Edits changes) {
        if (changes == null || isolated) {
            DirectoryNativeCredentials.Edits prev = nativeCreds.get();
            nativeCreds.remove();
            if (prev != null) activeNativeCreds.compareAndSet(prev, null);
        } else {
            nativeCreds.set(changes);
            activeNativeCreds.set(changes);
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
        return changes != null ? changes : (isolated ? null : activeNativeCreds.get());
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
        if (scratchRoot != null) return scratchRoot;
        if (archiveKey == null) return null;
        for (File base : new File[] { safeNoBackupDir(), safeCodeCacheDir(), safeCacheDir() }) {
            if (base == null) continue;
            File candidate = new File(new File(base, "spider-work"), archiveKey);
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
            if (prefsObj != null) {
                java.util.Iterator<String> nsIt = prefsObj.keys();
                while (nsIt.hasNext()) {
                    String ns = nsIt.next();
                    org.json.JSONObject fields = prefsObj.optJSONObject(ns);
                    if (fields == null) continue;
                    Preferences prefs = stores.computeIfAbsent(ns, Preferences::new);
                    java.util.Iterator<String> kIt = fields.keys();
                    while (kIt.hasNext()) {
                        String key = kIt.next();
                        Object value = fields.opt(key);
                        if (value instanceof String) prefs.data.put(key, value);
                    }
                }
            }
            org.json.JSONObject filesObj = root.optJSONObject("files");
            File existingRoot = existingScratchRoot();
            if (existingRoot != null) {
                for (String relDir : SNAPSHOT_DIRS) {
                    File dir = new File(existingRoot, relDir);
                    if (!dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) continue;
                    File[] children = dir.listFiles();
                    if (children == null) continue;
                    for (File file : children) {
                        if (!file.isFile() || Files.isSymbolicLink(file.toPath()) || syncedCredentialFiles.contains(file)) continue;
                        String rel = relDir + "/" + file.getName();
                        if (DirectoryNativeCredentials.providerForFile(rel) != null &&
                            DirectoryNativeCredentials.isEligibleFile(rel, null) &&
                            (filesObj == null || !(filesObj.opt(rel) instanceof String))) {
                            try {
                                file.setWritable(true, true);
                                file.delete();
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            }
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
                    try {
                        try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                            out.write(bytes);
                        }
                        chmodOwnerOnly(target, false);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }
    private File resolveRelativeScratch(String rel) {
        if (isolated || rel == null) return null;
        String[] parts = rel.split("/");
        if (parts.length < 2 || parts.length > 4) return null;
        File base = scratchDir(parts[0]);
        if (base == null) return null;
        File current = base;
        for (int i = 1; i < parts.length - 1; i++) {
            current = privateDirectory(current, parts[i]);
        }
        return new File(current, parts[parts.length - 1]);
    }
    private final ThreadLocal<IReadPublic> cookieBridge = new ThreadLocal<>();
    private final ThreadLocal<Map<String, String>> cookieReadCache = new ThreadLocal<>();
    private final java.util.concurrent.atomic.AtomicInteger bridgeRefs = new java.util.concurrent.atomic.AtomicInteger();
    private volatile IReadPublic activeCookieBridge;
    void setCookieBridge(IReadPublic network) {
        if (network == null || isolated) {
            IReadPublic prev = cookieBridge.get();
            cookieBridge.remove();
            cookieReadCache.remove();
            if (prev != null && bridgeRefs.decrementAndGet() <= 0) {
                bridgeRefs.set(0);
                activeCookieBridge = null;
            }
            com.github.catvod.utils.Path.setCredentialBridge(null);
        } else {
            if (cookieBridge.get() == null) bridgeRefs.incrementAndGet();
            cookieBridge.set(network);
            cookieReadCache.set(new HashMap<>());
            activeCookieBridge = network;
            com.github.catvod.utils.Path.setCredentialBridge(key -> mapped(key, false, null));
        }
    }
    boolean hasCookieBridge() { return cookieBridge.get() != null || (!isolated && activeCookieBridge != null); }
    private IReadPublic currentCookieBridge() {
        IReadPublic bridge = cookieBridge.get();
        if (bridge != null) return bridge;
        bridge = DirectoryWindow.currentCookieBridge(this);
        return bridge != null ? bridge : (isolated ? null : activeCookieBridge);
    }
    private String mapped(String key, boolean write, String value) {
        IReadPublic bridge = currentCookieBridge();
        if (bridge == null || key == null || key.length() > 48) return null;
        // Never send oversized writes across Binder. Preserve unrelated
        // private keys even when their names happen to contain "cookie".
        if (value != null && value.length() > 8192) return mapped(key, false, null) == null ? null : "";
        Map<String, String> cache = cookieReadCache.get();
        if (!write && cache != null && cache.containsKey(key)) return cache.get(key);
        try {
            String result = bridge.cookie(key, write, value == null ? "" : value);
            String normalized = "-".equals(result) ? null : (result == null ? "" : result);
            if (cache != null) {
                if (write) cache.remove(key);
                else if (cache.size() < 256) cache.put(key, normalized);
            }
            return normalized;
        } catch (android.os.RemoteException ex) { return ""; }
    }
    private File scratchRoot;
    private String archiveKey;
    private boolean persistent;
    DirectoryContext(Context base) { this(base, true); }
    DirectoryContext(Context base, boolean isolated) {
        this.isolated = isolated;
        attachBaseContext(base);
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

    synchronized void setArchiveKey(String key) {
        if (isolated || key == null || key.isEmpty()) return;
        if (!key.matches("[a-f0-9]{64}")) throw new IllegalArgumentException();
        if (key.equals(archiveKey)) return;
        if (archiveKey != null) throw new IllegalStateException();
        archiveKey = key;
        persistent = true;
        scratchRoot = null;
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
    private static void normalizeDirs(File file) {
        if (file == null || Files.isSymbolicLink(file.toPath()) || !file.isDirectory()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) {
            if (child.isDirectory()) normalizeDirs(child);
        }
        chmodOwnerOnly(file, true);
    }

    synchronized int lockdownScratch() {
        if (isolated) return 0;
        File root = scratchRoot;
        if (root == null) return 0;
        lockdown(root);
        return 1;
    }

    synchronized void normalizeScratchDirectories() {
        if (isolated) return;
        normalizeDirs(scratchRoot);
    }

    private static File privateDirectory(File parent, String child) {
        if (child.isEmpty() || child.equals(".") || child.equals("..") ||
                child.indexOf('/') >= 0 || child.indexOf('\\') >= 0 || child.indexOf('\0') >= 0)
            throw new IllegalArgumentException();
        File dir = new File(parent,child);
        if (Files.isSymbolicLink(dir.toPath()) || (!dir.isDirectory() && !dir.mkdir() && !dir.isDirectory()))
            throw new SecurityException("Directory storage unavailable");
        chmodOwnerOnly(dir, true);
        return dir;
    }

    private synchronized File scratchDir(String child) {
        if (isolated) return null;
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
        }
        if (Files.isSymbolicLink(scratchRoot.toPath())) throw new SecurityException();
        return privateDirectory(scratchRoot,child);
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
    private static final String[][] SHARED_FILE_MAP = {
        { "quark_cookie", "quark_cookie.txt", "quark.txt", "quark_ck.txt", "quark_cookie", "cookie_quark.txt", "pan_quark.txt" },
        { "uc_cookie", "uc_cookie.txt", "uc.txt", "uc_ck.txt", "uc_cookie", "cookie_uc.txt", "pan_uc.txt", "uc_token.txt" },
        { "baidu_cookie", "baidu_cookie.txt", "baidu.txt", "baidu_ck.txt", "bd_cookie.txt", "baidu_cookie", "cookie_baidu.txt" },
        { "baidu_bduss", "bduss.txt", "baidu_bduss.txt" },
        { "bili_cookie", "bili_cookie.txt", "bilibili_cookie.txt", "bili.txt", "bilibili.txt", "bili_ck.txt", "bili_cookie" },
        { "ali_access_token", "ali_access_token.txt" }
    };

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
        if (files == null || cache == null || extFiles == null) return new File[0];
        return new File[] {
            files, privateDirectory(files, "TV"),
            cache, privateDirectory(cache, "TV"),
            extFiles, privateDirectory(extFiles, "TV")
        };
    }

    /** Project explicitly SHARED credentials into ephemeral per-session scratch files so
     * JAR-first spiders bundling their own com.github.catvod.utils.Path can read them.
     * Never projects LINKED markers, never runs in isolated/private mode, and clears on revoke/close. */
    synchronized void syncSharedCredentialFiles(boolean enabled) {
        if (isolated) return;
        if (!enabled || currentCookieBridge() == null) {
            clearSharedCredentialFiles();
            return;
        }
        File[] dirs = credentialDirs();
        if (dirs.length == 0) return;
        for (String[] row : SHARED_FILE_MAP) {
            String value = mapped(row[0], false, null);
            boolean shareable = value != null && !value.isEmpty() && !value.contains("lg_site=");
            for (int i = 1; i < row.length; i++) {
                for (File dir : dirs) {
                    File target = new File(dir, row[i]);
                    if (shareable) {
                        try {
                            if (Files.isSymbolicLink(target.toPath())) continue;
                            byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                                out.write(bytes);
                            }
                            chmodOwnerOnly(target, false);
                            syncedCredentialFiles.add(target);
                            syncedFileProviders.put(target, row[0]);
                            syncedFileHashes.put(target, sha256Hex(bytes));
                        } catch (Throwable ignored) {}
                    } else {
                        // Never delete native-scanned credential files that were NOT synced by the host bridge.
                        if (syncedCredentialFiles.contains(target)) {
                            if (target.exists() && !Files.isSymbolicLink(target.toPath())) {
                                target.setWritable(true, true);
                                target.delete();
                            }
                            syncedCredentialFiles.remove(target);
                            syncedFileProviders.remove(target);
                            syncedFileHashes.remove(target);
                        }
                    }
                }
            }
        }
    }

    /** Detect providers whose synced credential file in files/ was explicitly deleted or emptied. */
    synchronized void detectClearedSyncedProviders(boolean allowClear) {
        if (!allowClear || isolated || syncedFileProviders.isEmpty() || currentCookieBridge() == null) return;
        File filesRoot = scratchRoot == null ? null : new File(scratchRoot, "files");
        if (filesRoot == null) return;
        String filesPrefix = filesRoot.getPath() + File.separator;
        Set<String> cleared = new HashSet<>();
        for (Map.Entry<File, String> entry : syncedFileProviders.entrySet()) {
            File file = entry.getKey();
            if (!file.getPath().startsWith(filesPrefix)) continue;
            if (!file.exists() || file.length() == 0L) cleared.add(entry.getValue());
        }
        for (String key : cleared) {
            mapped(key, true, "");
        }
    }

    private static final String[] SNAPSHOT_DIRS = { "files", "files/TV", "files/tv", "cache", "cache/TV", "cache/tv", "ext_files", "ext_files/TV", "ext_files/tv", "ext_cache", "ext_cache/TV" };

    private void collectSnapshotFiles(File dir, String relDir, int depth, Map<String, String> out) {
        if (depth > 3 || !dir.isDirectory() || Files.isSymbolicLink(dir.toPath())) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (Files.isSymbolicLink(f.toPath())) continue;
            String rel = relDir + "/" + f.getName();
            if (f.isDirectory()) {
                if (depth < 3) collectSnapshotFiles(f, rel, depth + 1, out);
                continue;
            }
            if (!f.isFile()) continue;
            if (!DirectoryNativeCredentials.isEligibleFile(rel, null)) continue;
            if (f.length() > DirectoryNativeCredentials.MAX_FILE_BYTES) continue;
            try {
                byte[] bytes = Files.readAllBytes(f.toPath());
                String hash = sha256Hex(bytes);
                String syncedHash = syncedFileHashes.get(f);
                // Only skip synced files whose content still matches what the host projected.
                if (syncedHash != null && syncedHash.equals(hash)) continue;
                out.put(rel, hash);
            } catch (Throwable ignored) {}
        }
    }

    synchronized Map<String, String> snapshotTextFiles() {
        Map<String, String> out = new HashMap<>();
        if (isolated || scratchRoot == null) return out;
        for (String relDir : SNAPSHOT_DIRS) {
            File dir = new File(scratchRoot, relDir);
            int baseDepth = relDir.indexOf('/') >= 0 ? 2 : 1;
            collectSnapshotFiles(dir, relDir, baseDepth, out);
        }
        return out;
    }

    synchronized void diffNativeCredentialFiles(Map<String, String> before, DirectoryNativeCredentials.Edits target) {
        if (isolated || target == null || scratchRoot == null) return;
        Map<String, String> after = snapshotTextFiles();
        for (String removed : before.keySet()) {
            if (!after.containsKey(removed)) target.recordFile(removed, null);
        }
        for (Map.Entry<String, String> entry : after.entrySet()) {
            String rel = entry.getKey();
            String prev = before.get(rel);
            String curr = entry.getValue();
            if (prev != null && prev.equals(curr)) continue;
            File file = resolveRelativeScratch(rel);
            if (file == null || !file.isFile() || file.length() > DirectoryNativeCredentials.MAX_FILE_BYTES) continue;
            try {
                byte[] bytes = Files.readAllBytes(file.toPath());
                if (DirectoryNativeCredentials.isEligibleFile(rel, bytes)) {
                    target.recordFile(rel, new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {}
        }
    }

    synchronized void clearSharedCredentialFiles() {
        if (syncedCredentialFiles.isEmpty()) return;
        for (File file : syncedCredentialFiles) {
            try {
                if (file != null && file.exists() && !Files.isSymbolicLink(file.toPath())) {
                    file.setWritable(true, true);
                    file.delete();
                }
            } catch (Throwable ignored) {}
        }
        syncedCredentialFiles.clear();
        syncedFileProviders.clear();
        syncedFileHashes.clear();
    }

    synchronized void cleanupScratch() {
        clearSharedCredentialFiles();
        activeCookieBridge = null;
        activeNativeCreds.set(null);
        bridgeRefs.set(0);
        stores.clear();
        observers.clear();
        currentWindow = null;
        if (persistent) return;
        File dir = scratchRoot;
        scratchRoot = null;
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
    @SuppressWarnings("deprecation")
    @Override public synchronized SharedPreferences getSharedPreferences(String name, int mode) {
        if (mode != MODE_PRIVATE && mode != MODE_MULTI_PROCESS) throw new SecurityException();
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
        private final Set<OnSharedPreferenceChangeListener> listeners = Collections.newSetFromMap(new WeakHashMap<>());
        @Override public synchronized Map<String, ?> getAll() {
            Map<String, Object> out = new HashMap<>(data);
            if (currentCookieBridge() != null) {
                Set<String> keys = new HashSet<>(out.keySet());
                Collections.addAll(keys, "quark_cookie", "uc_cookie", "baidu_cookie", "bili_cookie", "bilibili_cookie",
                        "quark_ck", "uc_ck", "baidu_ck", "bili_ck", "bd_cookie",
                        "quark_pan_cookie", "uc_pan_cookie", "baidu_pan_cookie",
                        "ali_access_token", "cookie", "access_token", "SESSDATA", "BDUSS", "__puus", "__pus");
                for (String key : keys) {
                    String value = mapped(key, false, null);
                    if (value == null) continue;
                    if (value.isEmpty()) out.remove(key); else out.put(key, value);
                }
            }
            return out;
        }
        @Override public synchronized boolean contains(String key) {
            String token = mapped(key,false,null);
            return token == null ? data.containsKey(key) : !token.isEmpty();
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
            String token = mapped(key,false,null);
            return token == null ? (String) data.getOrDefault(key,empty) : token.isEmpty() ? empty : token;
        }
        @SuppressWarnings("unchecked")
        @Override public synchronized Set<String> getStringSet(String key, Set<String> empty) {
            return (Set<String>) data.getOrDefault(key, empty);
        }
        @Override public synchronized void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { listeners.add(listener); }
        @Override public synchronized void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { listeners.remove(listener); }
        @Override public Editor edit() { return new Changes(); }

        private static boolean fits(Map<String,Object> values) {
            if (values.size() > 256) return false;
            long chars = 0;
            for (Map.Entry<String,Object> item : values.entrySet()) {
                chars += item.getKey().length() + 16;
                Object value = item.getValue();
                if (value instanceof String text) chars += text.length();
                if (value instanceof Set<?> set) {
                    if (set.size() > 512) return false;
                    for (Object entry : set) chars += ((String) entry).length() + 8L;
                }
                if (chars > 131072) return false;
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
                return put(key,value == null ? null : Collections.unmodifiableSet(new HashSet<>(value)));
            }
            @Override public Editor remove(String key) { return put(key,null); }
            @Override public synchronized Editor clear() { clear = true; return this; }
            @Override public void apply() { if (!commit()) throw new IllegalStateException("Directory settings limit"); }
            @Override public synchronized boolean commit() {
                List<OnSharedPreferenceChangeListener> callbacks;
                Set<String> changed;
                synchronized (Preferences.this) {
                    Map<String,Object> next = clear ? new HashMap<>() : new HashMap<>(data);
                    if (clear && currentCookieBridge() != null) {
                        Set<String> clearKeys = new HashSet<>(data.keySet());
                        Collections.addAll(clearKeys, "quark_cookie", "uc_cookie", "baidu_cookie", "bili_cookie",
                                "ali_access_token", "quark_ck", "uc_ck", "baidu_ck", "bili_ck", "bd_cookie",
                                "bilibili_cookie", "cookie", "access_token");
                        for (String key : clearKeys) {
                            if (mapped(key, false, null) != null) mapped(key, true, "");
                        }
                    }
                    DirectoryNativeCredentials.Edits nativeEdits = isolated ? null : currentNativeCreds();
                    if (clear && nativeEdits != null) nativeEdits.recordPref(namespace, true, null, null);
                    pending.forEach((key,value) -> {
                        if (value == null || value instanceof String) {
                            String token = mapped(key,true,(String)value);
                            if (token != null) { next.remove(key); return; }
                            if (nativeEdits != null && !DirectoryOptions.accepts(namespace, key, value)) {
                                nativeEdits.recordPref(namespace, false, key, (String) value);
                            }
                        } else if (nativeEdits != null && !DirectoryOptions.accepts(namespace, key, value)) {
                            nativeEdits.recordTypedPref(namespace, key, value);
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
