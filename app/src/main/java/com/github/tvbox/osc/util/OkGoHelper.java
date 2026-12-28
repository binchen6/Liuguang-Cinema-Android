package com.github.tvbox.osc.util;

import com.github.catvod.crawler.Spider;
import okhttp3.OkHttpClient;

/** Minimal legacy TVBox OSC OkGoHelper shim. */
public final class OkGoHelper {
    private OkGoHelper() {}
    public static OkHttpClient getDefaultClient() { return Spider.client(); }
    public static OkHttpClient getNoRedirectClient() { return com.github.catvod.net.OkHttp.noRedirect(); }
}
