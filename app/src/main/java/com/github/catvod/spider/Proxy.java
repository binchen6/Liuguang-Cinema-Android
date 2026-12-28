package com.github.catvod.spider;

/** Alias for older CatVod spiders that import the proxy facade from the spider package. */
public final class Proxy {
    private Proxy() {}
    public static int getPort() { return com.github.catvod.proxy.Proxy.getPort(); }
    public static void set(int p) { com.github.catvod.proxy.Proxy.set(p); }
    public static void init() { com.github.catvod.proxy.Proxy.init(); }
    public static void start() { com.github.catvod.proxy.Proxy.start(); }
    public static void stop() { com.github.catvod.proxy.Proxy.stop(); }
    public static String getUrl() { return com.github.catvod.proxy.Proxy.getUrl(); }
    public static String getUrl(boolean local) { return com.github.catvod.proxy.Proxy.getUrl(local); }
    public static String getUrl(String doName, String param) { return com.github.catvod.proxy.Proxy.getUrl(doName, param); }
    public static String getProxyUrl() { return com.github.catvod.proxy.Proxy.getProxyUrl(); }
    public static String getProxyUrlDo(String route) {
        return com.github.catvod.proxy.Proxy.getProxyUrlDo(route);
    }
    public static String getHost() { return com.github.catvod.proxy.Proxy.getHost(); }
    public static void adjustPort() { com.github.catvod.proxy.Proxy.adjustPort(); }
    public static boolean isRunning() { return com.github.catvod.proxy.Proxy.isRunning(); }
    public static Object[] proxy(java.util.Map<String,String> params) {
        return com.github.catvod.proxy.Proxy.proxy(params);
    }
    public static void registerExternalProxy(Class<?> type) {
        com.github.catvod.proxy.Proxy.registerExternalProxy(type);
    }
}
