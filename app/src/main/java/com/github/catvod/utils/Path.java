package com.github.catvod.utils;

import android.content.Context;
import com.github.catvod.Init;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Bounded file helpers rooted in the isolated process's private directories. */
public final class Path {
    private static final long MAX = 8L * 1024 * 1024;
    private static final long DOWNLOAD_MAX = 64L * 1024 * 1024;
    private static final ThreadLocal<Boolean> ALL_FILES_ALLOWED = new ThreadLocal<>();
    public static void setAllFilesAllowed(boolean allowed) {
        if (allowed) ALL_FILES_ALLOWED.set(Boolean.TRUE);
        else ALL_FILES_ALLOWED.remove();
    }
    public static boolean isAllFilesAllowed() { return Boolean.TRUE.equals(ALL_FILES_ALLOWED.get()); }
    private static final java.util.Map<Object, java.util.Map<String, String>> VIRTUAL_SCOPES =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final ThreadLocal<java.util.Map<String, String>> VIRTUAL_THREAD_LOCAL = new ThreadLocal<>();
    private Path() {}

    private static java.util.Map<String, String> virtualMap(Context context, boolean create) {
        if (context == null) {
            java.util.Map<String, String> map = VIRTUAL_THREAD_LOCAL.get();
            if (map == null && create) {
                map = new java.util.concurrent.ConcurrentHashMap<>();
                VIRTUAL_THREAD_LOCAL.set(map);
            }
            return map;
        }
        synchronized (VIRTUAL_SCOPES) {
            java.util.Map<String, String> map = VIRTUAL_SCOPES.get(context);
            if (map == null && create) {
                map = new java.util.concurrent.ConcurrentHashMap<>();
                VIRTUAL_SCOPES.put(context, map);
            }
            return map;
        }
    }

    private static java.util.Map<String, String> currentVirtual(boolean create) {
        return virtualMap(Init.context(), create);
    }

    /** Seeds bounded in-memory virtual files for local-only spider credential reuse. */
    public static void seedVirtual(java.util.Map<String, String> files) {
        java.util.Map<String, String> map = currentVirtual(true);
        if (map == null) return;
        map.clear();
        if (files == null) return;
        for (java.util.Map.Entry<String, String> entry : files.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key != null && !key.isEmpty() && value != null && value.length() <= 32768 && map.size() < 64) {
                map.put(key.replace('\\', '/').toLowerCase(java.util.Locale.ROOT), value);
            }
        }
    }

    public static void clearVirtual() { clearVirtual(Init.context()); }
    public static void clearVirtual(Context context) {
        if (context == null) {
            VIRTUAL_THREAD_LOCAL.remove();
            return;
        }
        VIRTUAL_SCOPES.remove(context);
    }

    public interface CredentialLookup {
        String read(String key);
    }

    /** Session-scoped hook registered by DirectoryContext to distinguish real native
     * credential files from host-synced placeholders and capture writes from any thread. */
    public interface NativeCredentialHook {
        boolean preferLocalFile(File file);
        void onNativeFileWritten(File file, byte[] bytes);
        void onNativeFileDeleted(File file);
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<NativeCredentialHook> NATIVE_HOOKS =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.Map<String, Boolean> NATIVE_WRITTEN =
        java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(128, 0.75f, true) {
            @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                return size() > 512;
            }
        });
    private static final java.util.Set<String> NATIVE_DELETED =
        java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>() {
            @Override public boolean add(String key) {
                boolean added = super.add(key);
                synchronized (this) {
                    if (size() > 512) {
                        java.util.Iterator<String> it = iterator();
                        if (it.hasNext()) { it.next(); it.remove(); }
                    }
                }
                return added;
            }
        });

    public static void addNativeCredentialHook(NativeCredentialHook hook) {
        if (hook != null) NATIVE_HOOKS.addIfAbsent(hook);
    }
    public static void removeNativeCredentialHook(NativeCredentialHook hook) {
        if (hook != null) NATIVE_HOOKS.remove(hook);
    }

    private static String pathKey(File file) {
        return file == null ? "" : file.getAbsoluteFile().toPath().normalize().toString();
    }

    private static boolean preferLocalNativeFile(File file) {
        if (file == null || !file.isFile() || Files.isSymbolicLink(file.toPath()) || file.length() > MAX) return false;
        if (Boolean.TRUE.equals(NATIVE_WRITTEN.get(pathKey(file)))) return true;
        for (NativeCredentialHook hook : NATIVE_HOOKS) {
            try {
                if (hook.preferLocalFile(file)) return true;
            } catch (Throwable ignored) { /* One runtime's failure must not block another. */ }
        }
        return false;
    }

    private static boolean isRecentlyDeletedNativeFile(File file) {
        return file != null && !file.exists() && NATIVE_DELETED.contains(pathKey(file));
    }

    private static void notifyNativeWritten(File file, byte[] bytes) {
        if (file == null || bytes == null) return;
        String key = pathKey(file);
        NATIVE_DELETED.remove(key);
        NATIVE_WRITTEN.put(key, Boolean.TRUE);
        for (NativeCredentialHook hook : NATIVE_HOOKS) {
            try { hook.onNativeFileWritten(file, bytes); }
            catch (Throwable e) {
                cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                    "write hook failed file=" + file.getName() + " ex=" + e.getClass().getSimpleName());
            }
        }
    }

    private static void notifyNativeDeleted(File file) {
        if (file == null) return;
        String key = pathKey(file);
        NATIVE_WRITTEN.remove(key);
        NATIVE_DELETED.add(key);
        for (NativeCredentialHook hook : NATIVE_HOOKS) {
            try { hook.onNativeFileDeleted(file); }
            catch (Throwable e) {
                cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                    "delete hook failed file=" + file.getName() + " ex=" + e.getClass().getSimpleName());
            }
        }
    }

    private static final ThreadLocal<CredentialLookup> CREDENTIAL_BRIDGE = new ThreadLocal<>();

    public static CredentialLookup getCredentialBridge() { return CREDENTIAL_BRIDGE.get(); }
    public static void setCredentialBridge(CredentialLookup bridge) {
        if (bridge == null) CREDENTIAL_BRIDGE.remove();
        else CREDENTIAL_BRIDGE.set(bridge);
    }

    private static String credentialAlias(String fileName) {
        if (fileName == null || fileName.isEmpty()) return null;
        switch (fileName) {
            case "quark.txt":
            case "quark.cookie":
            case "qk.cookie":
            case ".quark":
            case "quark_cookie.txt":
            case "quarkcookie.txt":
            case "quark_ck.txt":
            case "quark_cookie":
            case "pan_quark.txt":
            case "quark_pan_cookie.txt":
            case "quark_token.txt":
            case "quark_token":
            case "qk_cookie.txt":
            case "cookie_quark.txt":
            case "qk.txt":
                return "quark_cookie";
            case "uc.txt":
            case "uc.cookie":
            case ".uc":
            case "uc_cookie.txt":
            case "uccookie.txt":
            case "uc_ck.txt":
            case "uc_ck":
            case "uc_cookie":
            case "pan_uc.txt":
            case "uc_token.txt":
            case "uc_token":
            case "uctvtoken":
            case "uctvtoken.txt":
            case "uc_pan_cookie.txt":
            case "cookie_uc.txt":
                return "uc_cookie";
            case "baidu.txt":
            case "baidu.cookie":
            case "bd.cookie":
            case ".baidu":
            case "baidu_cookie.txt":
            case "baiducookie.txt":
            case "baidu_ck.txt":
            case "baidu_cookie":
            case "baidu_pan_cookie.txt":
            case "bd_cookie.txt":
            case "bd_ck.txt":
            case "bd_cookie":
            case "cookie_baidu.txt":
            case "pan_baidu.txt":
                return "baidu_cookie";
            case "bduss.txt":
            case "baidu_bduss.txt":
            case "bduss":
                return "baidu_bduss";
            case "bili.txt":
            case "bili.cookie":
            case "bili_cookie.txt":
            case "bili_ck.txt":
            case "bili_cookie":
            case "bilibili.txt":
            case "bilibili.cookie":
            case "bilibili_cookie.txt":
            case "bilicookie.txt":
            case ".bilibili_cookie":
            case "cookie_bili.txt":
            case "cookie_bilibili.txt":
                return "bili_cookie";
            case "ali_access_token.txt":
            case "alipan_access_token.txt":
            case "aliyun_access_token.txt":
            case "ali.cookie":
            case "aliyun.cookie":
            case "alipan.cookie":
            case "ali_tk.txt":
            case "ali_tk":
            case "aliyun.txt":
            case "ali.txt":
            case "ali_token.txt":
            case "ali_token":
            case "alipan_token.txt":
            case "alipan_token":
            case "aliyun_token.txt":
            case "aliyun_token":
            case "alipan_access_token":
                return "ali_access_token";
            case ".ali":
            case ".aliyun":
                return "ali_access_token";
            default:
                return null;
        }
    }

    private static String matchBridge(String path) {
        if (path == null || path.isEmpty()) return null;
        CredentialLookup bridge = CREDENTIAL_BRIDGE.get();
        if (bridge == null) return null;
        String norm = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        String alias = credentialAlias(name);
        if (alias == null) return null;
        try {
            String value = bridge.read(alias);
            return (value != null && !value.isEmpty()) ? value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String matchVirtual(String path) {
        if (path == null || path.isEmpty()) return null;
        java.util.Map<String, String> map = currentVirtual(false);
        if (map == null || map.isEmpty()) return null;
        String norm = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String direct = map.get(norm);
        if (direct != null) return direct;
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        return map.get(name);
    }
    private static File base(String kind) {
        Context context = Init.context();
        File root = null;
        if (context != null) {
            try {
                root = "cache".equals(kind) ? context.getCacheDir() : context.getFilesDir();
            } catch (Throwable ignored) { /* Isolated process may not expose app dirs. */ }
        }
        if (root == null) root = new File(System.getProperty("java.io.tmpdir", "/tmp"), "catvod-" + kind);
        if (!root.exists()) root.mkdirs();
        return root;
    }
    public static File root() { return base("files"); }
    public static File root(String name) { return new File(root(), name == null ? "" : name); }
    public static String rootPath() { return root().getAbsolutePath(); }
    public static File files() { return base("files"); }
    public static File cache() { return base("cache"); }
    public static File jar() { return mkdir(new File(cache(), "jar")); }
    public static File jar(String name) { return new File(jar(), Util.md5(name == null ? "" : name) + ".jar"); }
    public static File cache(String name) { return new File(cache(), name); }
    public static File files(String name) { return new File(files(), name); }
    public static File tv() { return files(); }
    public static File tv(String name) { return new File(tv(), name == null ? "" : name); }
    public static File sd() { return files(); }
    public static File sd(String name) { return new File(sd(), name == null ? "" : name); }
    public static File d() { return files(); }
    public static File exo() { return mkdir(new File(cache(), "exo")); }
    public static File thunder() { return mkdir(new File(cache(), "thunder")); }
    public static File doh() { return mkdir(new File(cache(), "doh")); }
    public static File js() { return mkdir(new File(cache(), "js")); }
    public static File py() { return mkdir(new File(cache(), "py")); }
    public static File so() { return mkdir(new File(cache(), "so")); }
    public static java.util.List<File> list(File dir) {
        if (dir == null || !dir.isDirectory()) return java.util.Collections.emptyList();
        File[] children = dir.listFiles();
        return children == null ? java.util.Collections.emptyList() : java.util.Arrays.asList(children);
    }
    public static File create(File file) {
        if (file == null) return null;
        File mapped = redirectExternalTv(file.getAbsolutePath());
        File parent = mapped.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try { if (!mapped.exists()) mapped.createNewFile(); } catch (IOException ignored) {}
        return mapped;
    }
    public static void chmod(File file) {
        if (file == null) return;
        try { file.setReadable(true, true); file.setWritable(true, true); } catch (Throwable ignored) {}
    }
    public static File move(File in, File out) {
        if (in == null || out == null) return out;
        try {
            File parent = out.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            if (in.renameTo(out)) return out;
            copy(in, out);
            in.delete();
        } catch (Throwable ignored) {}
        return out;
    }
    public static File copy(InputStream in, File out) {
        if (in == null || out == null) return out;
        try {
            File mapped = redirectExternalTv(out.getAbsolutePath());
            File parent = mapped.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            if (mapped.exists()) mapped.setWritable(true, true);
            try (InputStream src = in; FileOutputStream dst = new FileOutputStream(mapped)) {
                byte[] buf = new byte[16384];
                int n;
                long total = 0;
                while ((n = src.read(buf)) >= 0) {
                    total += n;
                    if (total > MAX) break;
                    dst.write(buf, 0, n);
                }
            }
            return mapped;
        } catch (IOException ignored) { return out; }
    }
    public static File copy(File in, File out) {
        if (in == null || out == null) return out;
        File src = in.isFile() ? in : redirectExternalTv(in.getAbsolutePath());
        if (!src.isFile()) return out;
        try { return copy(new java.io.FileInputStream(src), out); }
        catch (IOException ignored) { return out; }
    }
    public static byte[] readByte(File file) {
        if (file == null) return new byte[0];
        String path = file.getAbsolutePath();
        File redirected = redirectExternalTv(path);
        if (preferLocalNativeFile(redirected) || preferLocalNativeFile(file)) {
            File local = preferLocalNativeFile(redirected) ? redirected : file;
            try {
                byte[] bytes = Files.readAllBytes(local.toPath());
                if (bytes.length > 0) {
                    if (cn.liuguang.cinema.BuildConfig.DEBUG) {
                        cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                            "readByte local hit file=" + local.getName() + " bytes=" + bytes.length);
                    }
                    return bytes;
                }
            } catch (IOException e) {
                if (cn.liuguang.cinema.BuildConfig.DEBUG) {
                    cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                        "readByte local error file=" + local.getName() + " ex=" + e.getClass().getSimpleName());
                }
            }
        }
        if (isRecentlyDeletedNativeFile(redirected) || isRecentlyDeletedNativeFile(file)) {
            String cleared = matchVirtual(path);
            return cleared != null ? cleared.getBytes(StandardCharsets.UTF_8) : new byte[0];
        }
        String bridged = matchBridge(path);
        if (bridged != null) {
            return bridged.getBytes(StandardCharsets.UTF_8);
        }
        File target = file.isFile() ? file : redirected;
        if (target != null && target.isFile() && target.length() <= MAX) {
            try {
                byte[] bytes = Files.readAllBytes(target.toPath());
                if (bytes.length > 0) {
                    return bytes;
                }
            } catch (IOException ignored) {}
        }
        String seeded = matchVirtual(path);
        return seeded != null ? seeded.getBytes(StandardCharsets.UTF_8) : new byte[0];
    }
    public static String read(InputStream in) {
        if (in == null) return "";
        try (InputStream src = in; java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = src.read(buf)) >= 0) {
                total += n;
                if (total > MAX) break;
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException ignored) { return ""; }
    }
    public static File write(File file, byte[] data) {
        if (file == null || data == null || data.length > MAX) return file;
        try {
            File mapped = redirectExternalTv(file.getAbsolutePath());
            File parent = mapped.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            if (mapped.exists()) mapped.setWritable(true, true);
            Files.write(mapped.toPath(), data);
            if (data.length > 0) notifyNativeWritten(mapped, data);
            else notifyNativeDeleted(mapped);
            return mapped;
        } catch (IOException e) {
            cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                "write(File,byte[]) failed file=" + file.getName() + " ex=" + e.getClass().getSimpleName());
            return file;
        }
    }
    private static File redirectExternalTv(String path) {
        if (path == null) return null;
        String norm = path.replace('\\', '/');
        String lower = norm.toLowerCase(java.util.Locale.ROOT);
        String[] tvPrefixes = { "/sdcard/tv/", "/storage/emulated/0/tv/" };
        for (String prefix : tvPrefixes) {
            if (lower.startsWith(prefix) && norm.length() > prefix.length()) {
                String rel = norm.substring(prefix.length());
                if (!rel.contains("..") && !rel.startsWith("/") && rel.indexOf('\0') < 0) {
                    File ext = new File(base("files"), "TV");
                    mkdir(ext);
                    return new File(ext, rel);
                }
            }
        }
        String[] extRoots = { "/sdcard/", "/storage/emulated/0/" };
        for (String root : extRoots) {
            if (lower.startsWith(root) && norm.length() > root.length()) {
                String rel = norm.substring(root.length());
                if (!rel.contains("..") && !rel.startsWith("/") && rel.indexOf('\0') < 0) {
                    File ext = new File(base("files"), "sdcard");
                    mkdir(ext);
                    return new File(ext, rel);
                }
            }
        }
        return new File(path);
    }
    public static File mkdir(File file) {
        if (file == null) return null;
        File mapped = redirectExternalTv(file.getAbsolutePath());
        if (!mapped.exists()) mapped.mkdirs();
        return mapped;
    }
    public static File mkdir(String path) { return path == null ? null : mkdir(new File(path)); }
    private static String localPath(String path) {
        if (path == null) return null;
        if (path.regionMatches(true, 0, "file://", 0, 7)) {
            try {
                java.net.URI uri = new java.net.URI(path);
                if ("file".equalsIgnoreCase(uri.getScheme()) &&
                    (uri.getRawAuthority() == null || uri.getRawAuthority().isEmpty() ||
                     "localhost".equalsIgnoreCase(uri.getRawAuthority()))) {
                    return new File(uri).getAbsolutePath();
                }
            } catch (Exception ignored) { /* keep original string */ }
        }
        return path;
    }
    private static boolean isExternalPublicPath(String path) {
        return path != null && (path.regionMatches(true, 0, "/sdcard/", 0, 8) ||
            path.regionMatches(true, 0, "/storage/emulated/0/", 0, 20));
    }
    private static File resolveDiskFile(String resolved) {
        if (resolved == null) return null;
        try {
            File file = redirectExternalTv(resolved);
            if ((file == null || !file.isFile()) && canReadPublicExternal(resolved)) {
                File pub = new File(resolved);
                if (pub.isFile()) file = pub;
            }
            if ((file == null || !file.isFile()) && !isExternalPublicPath(resolved)) {
                File direct = new File(resolved);
                if (direct.isFile()) file = direct;
            }
            if (file == null || !file.isFile()) {
                String name = new File(resolved).getName();
                if (!name.isEmpty() && name.indexOf('/') < 0 && name.indexOf('\\') < 0) {
                    File tvFallback = new File(new File(base("files"), "TV"), name);
                    if (tvFallback.isFile()) file = tvFallback;
                    else {
                        File rootFallback = new File(base("files"), name);
                        if (rootFallback.isFile()) file = rootFallback;
                    }
                }
            }
            return file;
        } catch (Exception e) {
            return null;
        }
    }
    public static boolean exists(String path) {
        if (path == null) return false;
        String resolved = localPath(path);
        File disk = resolveDiskFile(resolved);
        if (preferLocalNativeFile(disk)) return true;
        if (isRecentlyDeletedNativeFile(disk) || isRecentlyDeletedNativeFile(redirectExternalTv(resolved)))
            return matchVirtual(path) != null;
        String bridged = matchBridge(path);
        if (bridged != null) {
            return true;
        }
        boolean found = resolved != null && ((disk != null && disk.exists()) ||
            redirectExternalTv(resolved).exists() ||
            (canReadPublicExternal(resolved) && new File(resolved).exists()) ||
            (new File(resolved).exists() && !isExternalPublicPath(resolved))) || matchVirtual(path) != null;
        return found;
    }
    public static String read(File file) {
        return file == null ? "" : read(file.getAbsolutePath());
    }
    public static String read(String path) {
        if (path == null) return "";
        String resolved = localPath(path);
        File local = resolveDiskFile(resolved);
        if (preferLocalNativeFile(local)) {
            try {
                byte[] bytes = Files.readAllBytes(local.toPath());
                String disk = new String(bytes, StandardCharsets.UTF_8);
                if (!disk.trim().isEmpty()) {
                    if (cn.liuguang.cinema.BuildConfig.DEBUG) {
                        cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                            "read local preferred file=" + local.getName() + " bytes=" + bytes.length +
                            " sha=" + cn.liuguang.cinema.catalog.DirectoryNativeCredentials.sha256Hex(bytes).substring(0, 12));
                    }
                    return disk;
                }
            } catch (Exception e) {
                if (cn.liuguang.cinema.BuildConfig.DEBUG) {
                    cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                        "read local error file=" + local.getName() + " ex=" + e.getClass().getSimpleName());
                }
            }
        }
        if (isRecentlyDeletedNativeFile(local) || isRecentlyDeletedNativeFile(redirectExternalTv(resolved))) {
            String seeded = matchVirtual(path);
            return seeded != null ? seeded : "";
        }
        String bridged = matchBridge(path);
        if (bridged != null) {
            return bridged;
        }
        try {
            File file = resolveDiskFile(resolved);
            if (file != null && file.isFile() && file.length() <= MAX) {
                String disk = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                if (!disk.trim().isEmpty()) {
                    return disk;
                }
            }
        } catch (Exception ignored) { /* fall through to virtual */ }
        String seeded = matchVirtual(path);
        return seeded != null ? seeded : "";
    }
    public static File write(File file, String content) {
        return file == null ? null : write(file.getAbsolutePath(), content);
    }
    public static File write(String path, String content) {
        if (path == null) return null;
        String safe = content == null ? "" : content;
        String norm = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        java.util.Map<String, String> vmap = currentVirtual(safe.length() > 0 && safe.length() <= 32768);
        if (safe.isEmpty()) {
            if (vmap != null) { vmap.remove(norm); vmap.remove(name); }
            try {
                File file = redirectExternalTv(path);
                if (file.exists()) { file.setWritable(true, true); file.delete(); }
                File raw = new File(path);
                if (!raw.equals(file) && raw.exists()) { raw.setWritable(true, true); raw.delete(); }
                notifyNativeDeleted(file);
                notifyNativeDeleted(raw);
                return file;
            } catch (Exception e) {
                cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                    "write(empty) failed file=" + name + " ex=" + e.getClass().getSimpleName());
                return null;
            }
        }
        if (safe.length() <= 32768 && vmap != null) {
            if (vmap.size() < 64 || vmap.containsKey(name)) vmap.put(name, safe);
        }
        try {
            File file = redirectExternalTv(path);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            if (file.exists()) file.setWritable(true, true);
            byte[] bytes = safe.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX) return null;
            Files.write(file.toPath(), bytes);
            notifyNativeWritten(file, bytes);
            return file;
        } catch (IOException e) {
            cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                "write(String,String) failed file=" + name + " ex=" + e.getClass().getSimpleName());
            return null;
        }
    }
    public static void clear(File file) {
        if (file == null) return;
        String norm = file.getAbsolutePath().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        String name = norm.substring(norm.lastIndexOf('/') + 1);
        java.util.Map<String, String> vmap = currentVirtual(false);
        if (vmap != null) { vmap.remove(norm); vmap.remove(name); }
        if (!file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) clear(child);
            return;
        }
        file.setWritable(true, true);
        file.delete();
        notifyNativeDeleted(file);
        File raw = new File(file.getAbsolutePath());
        if (!raw.equals(file)) notifyNativeDeleted(raw);
    }
    public static File download(String url) {
        if (url == null || url.trim().isEmpty()) return null;
        String name = Util.getFileName(url.trim());
        if (name.isEmpty()) name = "download-" + Integer.toHexString(url.hashCode());
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() > 120) name = name.substring(0, 120);
        return download(url.trim(), new File(jar(), name));
    }
    private static boolean canReadPublicExternal(String path) {
        if (!isAllFilesAllowed() || path == null || CREDENTIAL_BRIDGE.get() != null) return false;
        String lower = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        return (lower.startsWith("/sdcard/tvbox/") || lower.startsWith("/storage/emulated/0/tvbox/") ||
                lower.startsWith("/sdcard/tv/") || lower.startsWith("/storage/emulated/0/tv/")) &&
                !lower.contains("..") && lower.indexOf('\0') < 0;
    }
    private static boolean isCodeArchive(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".so") || lower.endsWith(".jar") || lower.endsWith(".dex") ||
            lower.matches(".*\\.so(?:\\.[0-9]{1,4}){1,3}");
    }
    public static File download(String url, File file) {
        if (url == null || url.trim().isEmpty() || file == null) return null;
        try {
            File target = redirectExternalTv(file.getAbsolutePath());
            if (target.isDirectory()) {
                String name = Util.getFileName(url.trim());
                if (name.isEmpty()) name = "download-" + Integer.toHexString(url.hashCode());
                name = name.replaceAll("[^A-Za-z0-9._-]", "_");
                if (name.length() > 120) name = name.substring(0, 120);
                target = new File(target, name);
            }
            if (target.isFile() && target.length() > 0) return target;
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            okhttp3.Request req = new okhttp3.Request.Builder()
                .url(url.trim())
                .header("User-Agent", Util.CHROME)
                .build();
            okhttp3.OkHttpClient client = cn.liuguang.cinema.catalog.DirectoryTransport.downloadClient();
            try (okhttp3.Response response = client.newCall(req).execute()) {
                if (!response.isSuccessful() || response.body() == null) return null;
                File temp = new File(target.getParentFile(), target.getName() + ".part");
                long total = 0;
                try (InputStream input = response.body().byteStream(); FileOutputStream output = new FileOutputStream(temp)) {
                    byte[] buffer = new byte[16384];
                    int read;
                    while ((read = input.read(buffer)) >= 0) {
                        total += read;
                        if (total > DOWNLOAD_MAX) { temp.delete(); return null; }
                        output.write(buffer, 0, read);
                    }
                }
                if (total == 0L) { temp.delete(); return null; }
                if (target.exists()) {
                    try { target.setWritable(true, true); } catch (Throwable ignored) {}
                    target.delete();
                }
                if (!temp.renameTo(target)) {
                    try {
                        Files.copy(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        temp.delete();
                    } catch (IOException ignored) {
                        temp.delete();
                        return null;
                    }
                }
                if (android.os.Build.VERSION.SDK_INT >= 34 && isCodeArchive(target.getName())) {
                    try { target.setReadOnly(); } catch (Throwable ignored) {}
                }
                return target;
            }
        } catch (Exception ignored) { return null; }
    }
    public static File download(String url, String name) {
        if (url == null || url.trim().isEmpty()) return null;
        String safe = (name == null ? "" : name).replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty()) return download(url);
        if (safe.length() > 120) safe = safe.substring(0, 120);
        return download(url.trim(), new File(jar(), safe));
    }
}
