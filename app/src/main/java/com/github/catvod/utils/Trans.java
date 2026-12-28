package com.github.catvod.utils;

/** Lightweight pass-through shim for CatVod Trans (s2t/t2s). */
public final class Trans {
    private Trans() {}
    public static String s2t(boolean convert, String text) { return text == null ? "" : text; }
    public static String s2t(String text) { return text == null ? "" : text; }
    public static String t2s(String text) { return text == null ? "" : text; }
}
