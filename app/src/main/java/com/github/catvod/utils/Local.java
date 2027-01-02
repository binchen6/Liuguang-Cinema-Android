package com.github.catvod.utils;

import android.content.Context;
import android.content.SharedPreferences;
import cn.liuguang.cinema.catalog.DirectoryNativeCredentials;
import com.github.catvod.Init;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** The native helper process hosts multiple live directory runtimes. Equal site
 * keys may share state only inside the same runtime. Never store the owner in
 * the value of the weak map, or an evicted directory will retain its loader. */
public final class Local {
    private static final int SITES = 64;
    private static final int KEYS = 64;
    private static final int VALUE = 32768;
    private static final Map<Object,Scope> SCOPES = new WeakHashMap<>();
    /** Stand-in for SharedPreferences when no Android context/prefs exist (JVM tests). */
    private static final Map<String,String> FALLBACK_MIRROR = new LinkedHashMap<>();

    static final class Scope {
        final Map<String,String> fallback = new LinkedHashMap<>();
        final Map<String,Map<String,String>> sites =
            new LinkedHashMap<String,Map<String,String>>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String,Map<String,String>> eldest) {
                    return size() > SITES;
                }
            };
        final SharedPreferences mirrorPrefs;
        final String mirrorScopePrefix;

        Scope(Context owner) {
            SharedPreferences prefs = null;
            if (owner != null) {
                try { prefs = owner.getSharedPreferences("catvod", Context.MODE_PRIVATE); }
                catch (Throwable ignored) { }
            }
            if (prefs == null) {
                try { prefs = Prefers.getPrefers(); } catch (Throwable ignored) { }
            }
            mirrorPrefs = prefs;
            mirrorScopePrefix = "local.cookie." + DirectoryNativeCredentials.sha256Hex(scopeToken(owner)) + ".";
        }
    }

    private static String scopeToken(Context owner) {
        if (owner != null) {
            try {
                java.lang.reflect.Method m = owner.getClass().getMethod("localScopeToken");
                m.setAccessible(true);
                Object value = m.invoke(owner);
                if (value instanceof String && !((String) value).isEmpty()) return (String) value;
            } catch (Throwable ignored) { }
            try {
                String pkg = owner.getPackageName();
                if (pkg != null && !pkg.isEmpty()) return pkg;
            } catch (Throwable ignored) { }
        }
        return "default";
    }

    static Scope current() {
        Context ctx = Init.context();
        Object owner = ctx != null ? ctx : Thread.currentThread().getContextClassLoader();
        if (owner == null) owner = Thread.currentThread();
        final Context captured = ctx;
        synchronized (SCOPES) { return SCOPES.computeIfAbsent(owner, ignored -> new Scope(captured)); }
    }
    public static void release(Object owner) {
        if (owner == null) return;
        Scope retired;
        synchronized (SCOPES) { retired = SCOPES.remove(owner); }
        if (retired != null) synchronized (retired) {
            retired.sites.clear();
            retired.fallback.clear();
        }
    }

    private final Scope scope;
    private final String site;
    private final String siteMirrorPrefix;
    public Local(String siteKey) {
        if (siteKey == null || siteKey.isEmpty() || siteKey.length() > 512) throw new IllegalArgumentException();
        scope = current();
        site = siteKey;
        siteMirrorPrefix = scope.mirrorScopePrefix + DirectoryNativeCredentials.sha256Hex(siteKey) + ".";
    }
    private static final java.util.regex.Pattern CRED_LOCAL_KEY = java.util.regex.Pattern.compile(
        "(?i)(cookie|token|(?:^|[._-])ck(?:$|[._-])|auth|session|sessdata|bduss|__puus|__pus|quark|alipan|aliyun|pikpak|tianyi|ctyun|cloud189|xunlei|thunder|(?:115|123)(?:[._-]?(?:ck|cookie|token|auth)|pan)|(?:ck|cookie|token)[_-]?(?:115|123)|(?:^|[._-])(?:115|123)(?:$|[._-])|(?:^|[._-])(?:uc|bd|ali)(?:$|[._-]))");

    private boolean isCredentialKey(String key) {
        return key != null && CRED_LOCAL_KEY.matcher(key).matches();
    }

    private String mirrorKey(String key) {
        if (key == null) return null;
        String mk = siteMirrorPrefix + key;
        return mk.length() <= 256 ? mk : null;
    }

    private static String readMirror(Scope scope, String mk) {
        if (mk == null) return null;
        if (scope.mirrorPrefs != null) {
            try { return scope.mirrorPrefs.getString(mk, null); } catch (Throwable ignored) { }
        }
        synchronized (FALLBACK_MIRROR) { return FALLBACK_MIRROR.get(mk); }
    }

    private static void writeMirror(Scope scope, String mk, String value) {
        if (mk == null) return;
        if (scope.mirrorPrefs != null) {
            try {
                scope.mirrorPrefs.edit().putString(mk, value).apply();
                return;
            } catch (Throwable ignored) { }
        }
        synchronized (FALLBACK_MIRROR) {
            if (FALLBACK_MIRROR.size() >= 512 && !FALLBACK_MIRROR.containsKey(mk)) return;
            FALLBACK_MIRROR.put(mk, value);
        }
    }

    private static void removeMirror(Scope scope, String mk) {
        if (mk == null) return;
        if (scope.mirrorPrefs != null) {
            try {
                scope.mirrorPrefs.edit().remove(mk).apply();
                return;
            } catch (Throwable ignored) { }
        }
        synchronized (FALLBACK_MIRROR) { FALLBACK_MIRROR.remove(mk); }
    }

    private static void removeMirrorPrefix(Scope scope, String prefix) {
        if (scope.mirrorPrefs != null) {
            try {
                SharedPreferences.Editor editor = scope.mirrorPrefs.edit();
                int removed = 0;
                for (String existing : scope.mirrorPrefs.getAll().keySet()) {
                    if (existing != null && existing.startsWith(prefix)) {
                        editor.remove(existing);
                        removed++;
                    }
                }
                if (removed > 0) editor.apply();
            } catch (Throwable ignored) { }
        }
        synchronized (FALLBACK_MIRROR) {
            List<String> toRemove = new ArrayList<>();
            for (String existing : FALLBACK_MIRROR.keySet()) {
                if (existing.startsWith(prefix)) toRemove.add(existing);
            }
            for (String k : toRemove) FALLBACK_MIRROR.remove(k);
        }
    }

    public String get(String key) {
        synchronized (scope) {
            Map<String,String> values = scope.sites.get(site);
            if (values != null && values.containsKey(key)) return values.get(key);
        }
        if (isCredentialKey(key)) {
            try {
                String saved = readMirror(scope, mirrorKey(key));
                if (saved != null && !saved.isEmpty() && !saved.contains("lg_site=")) {
                    synchronized (scope) {
                        scope.sites.computeIfAbsent(site, ignored -> new LinkedHashMap<>()).put(key, saved);
                    }
                    if (cn.liuguang.cinema.BuildConfig.DEBUG)
                        DirectoryNativeCredentials.debugLog("Local credential rehydrated from prefs");
                    return saved;
                }
            } catch (Throwable e) {
                if (cn.liuguang.cinema.BuildConfig.DEBUG)
                    DirectoryNativeCredentials.debugLog("Local read fallback error ex=" + e.getClass().getSimpleName());
            }
        }
        return null;
    }
    public void set(String key, String value) {
        if (key == null || key.length() > 256 || value == null || value.length() > VALUE)
            throw new IllegalArgumentException();
        synchronized (scope) {
            Map<String,String> values = scope.sites.computeIfAbsent(site, ignored -> new LinkedHashMap<>());
            if (values.size() >= KEYS && !values.containsKey(key)) throw new IllegalArgumentException();
            values.put(key, value);
        }
        if (isCredentialKey(key) && !value.isEmpty() && !value.contains("lg_site=")) {
            try {
                writeMirror(scope, mirrorKey(key), value);
            } catch (Throwable e) {
                if (cn.liuguang.cinema.BuildConfig.DEBUG)
                    DirectoryNativeCredentials.debugLog("Local mirror save failed ex=" + e.getClass().getSimpleName());
            }
        }
    }
    public void delete(String key) {
        synchronized (scope) {
            Map<String,String> values = scope.sites.get(site);
            if (values != null) values.remove(key);
        }
        if (isCredentialKey(key)) {
            try {
                removeMirror(scope, mirrorKey(key));
            } catch (Throwable e) {
                if (cn.liuguang.cinema.BuildConfig.DEBUG)
                    DirectoryNativeCredentials.debugLog("Local mirror delete failed ex=" + e.getClass().getSimpleName());
            }
        }
    }
    public void clear() {
        synchronized (scope) {
            scope.sites.remove(site);
        }
        try { removeMirrorPrefix(scope, siteMirrorPrefix); }
        catch (Throwable e) {
            if (cn.liuguang.cinema.BuildConfig.DEBUG)
                DirectoryNativeCredentials.debugLog("Local clear mirror failed ex=" + e.getClass().getSimpleName());
        }
    }

    /** Clears only in-memory state for all live scopes (persistent mirrors survive, as after a cold start). */
    public static void clearInMemory() {
        synchronized (SCOPES) {
            for (Scope s : SCOPES.values()) synchronized (s) { s.sites.clear(); }
        }
    }

    public static void clearAll() {
        Scope current = current();
        synchronized (current) { current.sites.clear(); }
        removeMirrorPrefix(current, current.mirrorScopePrefix);
    }
}
