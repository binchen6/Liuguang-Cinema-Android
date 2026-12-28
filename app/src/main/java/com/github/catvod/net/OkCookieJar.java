package com.github.catvod.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;

/** In-memory OkCookieJar shim merging cookies by (name, domain, path) with domain/expiry matching. */
public final class OkCookieJar implements CookieJar {
    private final ConcurrentHashMap<String, Cookie> store = new ConcurrentHashMap<>();
    private static String key(Cookie c) {
        return c.name() + "\u0000" + c.domain() + "\u0000" + c.path();
    }
    @Override public void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
        if (url == null || cookies == null) return;
        long now = System.currentTimeMillis();
        for (Cookie c : cookies) {
            if (c == null) continue;
            String k = key(c);
            if (c.expiresAt() <= now || c.value().isEmpty()) store.remove(k);
            else store.put(k, c);
        }
    }
    @Override public List<Cookie> loadForRequest(HttpUrl url) {
        if (url == null) return Collections.emptyList();
        long now = System.currentTimeMillis();
        List<Cookie> matched = new ArrayList<>();
        store.entrySet().removeIf(entry -> {
            Cookie c = entry.getValue();
            if (c.expiresAt() <= now) return true;
            if (c.matches(url)) matched.add(c);
            return false;
        });
        return matched;
    }
}
