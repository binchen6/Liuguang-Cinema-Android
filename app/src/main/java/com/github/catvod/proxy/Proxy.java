package com.github.catvod.proxy;

import java.util.Map;

/** Lightweight compatibility facade for spiders that ask the host proxy endpoint. */
public final class Proxy {
    private Proxy() {}
    private static int port = 0;
    public static int getPort() { return port; }
    public static void set(int p) { port = p; }
    public static void init() {}
    public static void start() {}
    public static void stop() {}
    public static String getUrl() { return "proxy://"; }
    public static String getUrl(boolean local) { return "proxy://"; }
    public static String getUrl(String doName, String param) { return getProxyUrlDo(doName) + (param == null || param.isEmpty() ? "" : "&" + param); }
    public static String getProxyUrl() { return "proxy://"; }

    /** The host maps this URI to its own loopback endpoint and binds the site
     * after playerContent returns. The route is a value, never extra parameters. */
    public static String getProxyUrlDo(String route) {
        try {
            String value = route == null ? "" : route;
            return "proxy://do=" + java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }
    public static String getHost() { return "127.0.0.1"; }
    public static void adjustPort() {}
    public static boolean isRunning() { return false; }
    /** Scoped to the currently verified archive. Never store a static
     * 'last provider' which could handle another repository's request. */
    public interface Relay {
        Object[] invokeProxy(Map<String,String> params);
    }

    public static Object[] proxy(Map<String,String> params) {
        android.content.Context owner = com.github.catvod.Init.context();
        ClassLoader loader = owner == null ? null : owner.getClassLoader();
        return loader instanceof Relay ? ((Relay) loader).invokeProxy(params) : null;
    }
    public static void registerExternalProxy(Class<?> type) {}
}
