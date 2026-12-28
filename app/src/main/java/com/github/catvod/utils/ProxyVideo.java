package com.github.catvod.utils;

import java.util.Map;

/** Minimal ProxyVideo shim returning null (delegating back to spider proxy). */
public final class ProxyVideo {
    private ProxyVideo() {}
    public static Object[] proxy(Map<String, String> params) { return null; }
    public static Object[] proxy(String url, Map<String, String> headers) { return null; }
    public static String buildCommonProxyUrl(String url, Map<String, String> headers) { return url == null ? "" : url; }
}
