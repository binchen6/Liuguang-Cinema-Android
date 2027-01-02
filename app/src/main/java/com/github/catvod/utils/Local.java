package com.github.catvod.utils;

import com.github.catvod.Init;
import java.util.LinkedHashMap;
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
    static final class Scope {
        final Map<String,String> fallback = new LinkedHashMap<>();
        final Map<String,Map<String,String>> sites =
            new LinkedHashMap<String,Map<String,String>>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String,Map<String,String>> eldest) {
                    return size() > SITES;
                }
            };
    }
    static Scope current() {
        Object owner = Init.context();
        if (owner == null) owner = Thread.currentThread().getContextClassLoader();
        if (owner == null) owner = Thread.currentThread();
        synchronized (SCOPES) { return SCOPES.computeIfAbsent(owner, ignored -> new Scope()); }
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
    public Local(String siteKey) {
        if (siteKey == null || siteKey.isEmpty() || siteKey.length() > 512) throw new IllegalArgumentException();
        scope = current();
        site = siteKey;
    }
    private static final java.util.regex.Pattern CRED_LOCAL_KEY = java.util.regex.Pattern.compile(
        "(?i)(cookie|token|(?:^|[._-])ck(?:$|[._-])|auth|session|sessdata|bduss|__puus|__pus|quark|alipan|aliyun|pikpak|tianyi|ctyun|cloud189|xunlei|thunder|115|123|(?:^|[._-])(?:uc|bd|ali)(?:$|[._-]))");

    private String mirrorKey(String key) {
        String tag = site.replaceAll("[^A-Za-z0-9._-]", "");
        if (tag.isEmpty()) tag = Integer.toHexString(site.hashCode());
        if (tag.length() > 24) tag = tag.substring(0, 16) + Integer.toHexString(site.hashCode()).substring(0, 8);
        return "local.cookie." + tag + "." + key;
    }

    public String get(String key) {
        synchronized (scope) {
            Map<String,String> values = scope.sites.get(site);
            if (values != null && values.containsKey(key)) return values.get(key);
        }
        if (key != null && CRED_LOCAL_KEY.matcher(key).matches()) {
            try {
                String saved = Prefers.get(mirrorKey(key), null);
                if (saved != null && !saved.isEmpty() && !saved.contains("lg_site=")) {
                    synchronized (scope) {
                        scope.sites.computeIfAbsent(site, ignored -> new LinkedHashMap<>()).put(key, saved);
                    }
                    cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog("Local credential rehydrated from prefs");
                    return saved;
                }
            } catch (Throwable e) {
                cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog("Local read fallback error ex=" + e.getClass().getSimpleName());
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
        if (CRED_LOCAL_KEY.matcher(key).matches() && key.length() <= 180 && !value.isEmpty() && !value.contains("lg_site=")) {
            try {
                Prefers.put(mirrorKey(key), value);
            } catch (Throwable e) {
                cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog("Local mirror save failed ex=" + e.getClass().getSimpleName());
            }
        }
    }
    public void delete(String key) {
        synchronized (scope) {
            Map<String,String> values = scope.sites.get(site);
            if (values != null) values.remove(key);
        }
        if (key != null && CRED_LOCAL_KEY.matcher(key).matches() && key.length() <= 180) {
            try {
                Prefers.put(mirrorKey(key), "");
            } catch (Throwable e) {
                cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog("Local mirror delete failed ex=" + e.getClass().getSimpleName());
            }
        }
    }
    public void clear() {
        java.util.List<String> keys = new java.util.ArrayList<>();
        synchronized (scope) {
            Map<String,String> values = scope.sites.remove(site);
            if (values != null) keys.addAll(values.keySet());
        }
        for (String key : keys) {
            if (key != null && CRED_LOCAL_KEY.matcher(key).matches() && key.length() <= 180) {
                try { Prefers.put(mirrorKey(key), ""); }
                catch (Throwable e) {
                    cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog("Local clear mirror failed ex=" + e.getClass().getSimpleName());
                }
            }
        }
    }
    public static void clearAll() {
        Scope current = current();
        synchronized (current) { current.sites.clear(); }
    }
}
