package com.github.catvod.net;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import okhttp3.Headers;

/** Minimal response wrapper used by CatVod compatible spiders. */
public final class OkResult {
    private final String body;
    private final int code;
    private final Headers headers;
    private final String url;
    public OkResult(int code, String body) {
        this(body, code, Headers.of(), "");
    }
    public OkResult(int code, String body, Map<String, List<String>> header) {
        this(body, code, toHeaders(header), "");
    }
    public OkResult(String body, int code, Headers headers, String url) {
        this.body = body == null ? "" : body;
        this.code = code;
        this.headers = headers == null ? Headers.of() : headers;
        this.url = url == null ? "" : url;
    }
    private static Headers toHeaders(Map<String, List<String>> map) {
        if (map == null || map.isEmpty()) return Headers.of();
        Headers.Builder b = new Headers.Builder();
        for (Map.Entry<String, List<String>> e : map.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            for (String v : e.getValue()) if (v != null) b.add(e.getKey(), v);
        }
        return b.build();
    }
    public String getBody() { return body; }
    public int getCode() { return code; }
    public Headers getHeaders() { return headers; }
    public Map<String, List<String>> getHeader() { return headers == null ? Collections.emptyMap() : headers.toMultimap(); }
    public String getUrl() { return url; }
    public String getHeader(String name) { return headers.get(name); }
    public boolean isSuccessful() { return code >= 200 && code < 300; }
}
