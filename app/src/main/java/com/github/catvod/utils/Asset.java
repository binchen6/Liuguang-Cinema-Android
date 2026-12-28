package com.github.catvod.utils;

import android.content.Context;
import com.github.catvod.Init;
import java.io.InputStream;

/** Asset helper shim reading from the active Context or archive classloader. */
public final class Asset {
    private Asset() {}
    public static InputStream open(String fileName) {
        if (fileName == null) return null;
        try {
            Context ctx = Init.context();
            if (ctx != null) {
                InputStream fromLoader = ctx.getClassLoader().getResourceAsStream("assets/" + fileName);
                if (fromLoader != null) return fromLoader;
                return ctx.getAssets().open(fileName);
            }
        } catch (Throwable ignored) {}
        return null;
    }
    public static String read(String fileName) {
        InputStream in = open(fileName);
        return in == null ? "" : Path.read(in);
    }
}
