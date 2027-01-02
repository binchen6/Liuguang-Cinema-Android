package com.github.catvod.net;

import com.github.catvod.utils.Prefers;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;

/** In-memory OkCookieJar shim merging cookies by (name, domain, path) with domain/expiry matching.
 * Cookies for provider domains are also persisted through scoped Prefers so directory
 * QR cookies survive OkHttp client rebuilds, episode switches and cold starts. */
public final class OkCookieJar implements CookieJar {
    private static final String PREF_PREFIX = "cookie_jar.";
    private static final int MAX_PER_DOMAIN = 32;
    private static final int MAX_STORED_CHARS = 8192;
    private final ConcurrentHashMap<String, Cookie> store = new ConcurrentHashMap<>();
    private final android.content.Context ownerContext;
    public OkCookieJar() { this(com.github.catvod.Init.context()); }
    public OkCookieJar(android.content.Context context) { this.ownerContext = context; }

    private static android.content.SharedPreferences prefs(android.content.Context context) {
        if (context != null) {
            try { return context.getSharedPreferences("catvod", android.content.Context.MODE_PRIVATE); }
            catch (Throwable ignored) { /* fall back to Prefers */ }
        }
        try { return Prefers.getPrefers(); } catch (Throwable ignored) { return null; }
    }
    private static String key(Cookie c) {
        return c.name() + "\u0000" + c.domain() + "\u0000" + c.path();
    }
    private static String b64(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
    private static String unb64(String value) {
        return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }
    private static String encode(Cookie c) {
        return b64(c.name()) + "\t" + b64(c.value()) + "\t" + b64(c.path()) + "\t" +
            c.expiresAt() + "\t" + (c.secure() ? 1 : 0) + "\t" + (c.hostOnly() ? 1 : 0);
    }
    private static Cookie decode(String domain, String row) {
        try {
            String[] parts = row.split("\t", -1);
            if (parts.length != 6) return null;
            long expiresAt = Long.parseLong(parts[3]);
            Cookie.Builder b = new Cookie.Builder()
                .name(unb64(parts[0])).value(unb64(parts[1]))
                .path(unb64(parts[2]));
            if (parts[4].equals("1")) b.secure();
            if (parts[5].equals("1")) b.hostOnlyDomain(domain); else b.domain(domain);
            if (expiresAt > 0 && expiresAt < Long.MAX_VALUE) b.expiresAt(expiresAt);
            Cookie c = b.build();
            if (c.name().isEmpty() || c.value().isEmpty()) return null;
            return c;
        } catch (Throwable e) {
            cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog("cookie decode skip ex=" + e.getClass().getSimpleName());
            return null;
        }
    }
    private static String readPersisted(android.content.Context context, String key) {
        android.content.SharedPreferences prefs = prefs(context);
        if (prefs != null) {
            try { return prefs.getString(key, ""); } catch (Throwable ignored) {}
        }
        return Prefers.get(key, "");
    }
    private static void writePersisted(android.content.Context context, String key, String value) {
        android.content.SharedPreferences prefs = prefs(context);
        if (prefs != null) {
            try {
                prefs.edit().putString(key, value).apply();
                return;
            } catch (Throwable ignored) { /* fall back to Prefers */ }
        }
        Prefers.put(key, value);
    }
    private static void removePersisted(android.content.Context context, String key) {
        android.content.SharedPreferences prefs = prefs(context);
        if (prefs != null) {
            try {
                prefs.edit().remove(key).apply();
                return;
            } catch (Throwable ignored) { /* fall back to Prefers */ }
        }
        Prefers.put(key, "");
    }

    private void persistDomains(Set<String> domains, ConcurrentHashMap<String, Cookie> store) {
        long now = System.currentTimeMillis();
        for (String domain : domains) {
            if (domain == null || domain.isEmpty() || domain.length() > 120) continue;
            List<Cookie> list = new ArrayList<>();
            for (Cookie c : store.values()) {
                if (c.domain().equalsIgnoreCase(domain) && c.expiresAt() > now && !c.value().isEmpty()) list.add(c);
            }
            String prefKey = PREF_PREFIX + domain.toLowerCase(java.util.Locale.ROOT);
            if (list.isEmpty()) {
                removePersisted(ownerContext, prefKey);
                continue;
            }
            StringBuilder sb = new StringBuilder();
            int count = 0;
            for (Cookie c : list) {
                String row = encode(c);
                if (sb.length() + row.length() + 1 > MAX_STORED_CHARS) break;
                if (sb.length() > 0) sb.append('\n');
                sb.append(row);
                if (++count >= MAX_PER_DOMAIN) break;
            }
            writePersisted(ownerContext, prefKey, sb.toString());
        }
    }
    private static Set<String> candidateDomains(String host) {
        Set<String> out = new LinkedHashSet<>();
        if (host == null) return out;
        String lower = host.toLowerCase(java.util.Locale.ROOT);
        out.add(lower);
        int idx = 0;
        int guard = 0;
        while (guard++ < 5) {
            idx = lower.indexOf('.', idx);
            if (idx < 0) break;
            String suffix = lower.substring(idx + 1);
            idx++;
            if (suffix.length() < 4 || !suffix.contains(".")) continue;
            out.add(suffix);
        }
        return out;
    }

    @Override public void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
        if (url == null || cookies == null) return;
        long now = System.currentTimeMillis();
        Set<String> touched = new HashSet<>();
        touched.add(url.host().toLowerCase(java.util.Locale.ROOT));
        for (Cookie c : cookies) {
            if (c == null) continue;
            String k = key(c);
            if (c.expiresAt() <= now || c.value().isEmpty()) store.remove(k);
            else store.put(k, c);
            if (c.domain() != null) touched.add(c.domain().toLowerCase(java.util.Locale.ROOT));
        }
        try { persistDomains(touched, store); }
        catch (Throwable e) {
            cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog("cookie save failed ex=" + e.getClass().getSimpleName());
        }
    }
    @Override public List<Cookie> loadForRequest(HttpUrl url) {
        if (url == null) return Collections.emptyList();
        long now = System.currentTimeMillis();
        Map<String, Cookie> matched = new LinkedHashMap<>();
        store.entrySet().removeIf(entry -> {
            Cookie c = entry.getValue();
            if (c.expiresAt() <= now) return true;
            if (c.matches(url)) matched.put(key(c), c);
            return false;
        });
        int restored = 0;
        try {
            for (String domain : candidateDomains(url.host())) {
                String saved = readPersisted(ownerContext, PREF_PREFIX + domain);
                if (saved == null || saved.isEmpty()) continue;
                for (String row : saved.split("\n")) {
                    Cookie c = decode(domain, row);
                    if (c == null || c.expiresAt() <= now || !c.matches(url)) continue;
                    String k = key(c);
                    if (!matched.containsKey(k)) {
                        matched.put(k, c);
                        store.put(k, c);
                        restored++;
                    }
                }
            }
        } catch (Throwable e) {
            cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog("cookie restore failed ex=" + e.getClass().getSimpleName());
        }
        if (restored > 0) {
            cn.liuguang.cinema.catalog.DirectoryNativeCredentials.debugLog(
                "cookie restored from prefs host=" + url.host() + " count=" + restored);
        }
        List<Cookie> result = new ArrayList<>(matched.values());
        return result.size() > 128 ? result.subList(0, 128) : result;
    }
}
