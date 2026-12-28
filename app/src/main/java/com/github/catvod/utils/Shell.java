package com.github.catvod.utils;

/** No-op security-safe shim for Shell utility references in third-party spiders. */
public final class Shell {
    private Shell() {}
    public static String exec(String command) { return ""; }
    public static String exec(String[] command) { return ""; }
}
