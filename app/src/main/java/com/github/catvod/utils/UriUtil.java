package com.github.catvod.utils;

import android.net.Uri;

/** Minimal UriUtil shim for CatVod spiders. */
public final class UriUtil {
    private UriUtil() {}
    public static String resolve(String baseUri, String referenceUri) {
        return Util.fixUrl(baseUri, referenceUri);
    }
    public static String host(String url) { return Util.getHost(url); }
    public static String host(Uri uri) { return Util.getHost(uri); }
}
