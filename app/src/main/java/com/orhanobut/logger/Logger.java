package com.orhanobut.logger;

/** No-op Logger shim keeping spider logs out of host logcat. */
public final class Logger {
    private Logger() {}
    public static void d(Object obj) {}
    public static void d(String message, Object... args) {}
    public static void e(String message, Object... args) {}
    public static void e(Throwable throwable, String message, Object... args) {}
    public static void w(String message, Object... args) {}
    public static void i(String message, Object... args) {}
    public static void v(String message, Object... args) {}
    public static void json(String json) {}
    public static void xml(String xml) {}
    public static Logger t(String tag) { return new Logger(); }
}
