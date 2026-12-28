package com.fongmi.android.tv.utils;

import com.github.catvod.utils.Util;

/** Minimal FongMi UrlUtil shim. */
public final class UrlUtil {
    private UrlUtil() {}
    public static String fixUrl(String url) { return Util.fixUrl(url); }
    public static String fixUrl(String base, String src) { return Util.fixUrl(base, src); }
    public static String host(String url) { return Util.getHost(url); }
    public static String uri(String url) { return url == null ? "" : url; }
}
