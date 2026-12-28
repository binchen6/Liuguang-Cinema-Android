package com.github.tvbox.osc.util;

/** Minimal legacy TVBox OSC LOG shim. */
public final class LOG {
    private LOG() {}
    public static void i(String msg) {}
    public static void d(String msg) {}
    public static void e(String msg) {}
    public static void e(String msg, Throwable t) {}
}
