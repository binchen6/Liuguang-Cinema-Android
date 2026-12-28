package com.github.tvbox.osc.base;

import android.content.Context;
import com.github.catvod.Init;

/** Minimal legacy TVBox OSC App shim. */
public final class App {
    private App() {}
    public static Context getInstance() { return Init.context(); }
    public static Context getContext() { return Init.context(); }
}
