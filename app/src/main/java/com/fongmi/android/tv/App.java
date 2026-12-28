package com.fongmi.android.tv;

import android.content.Context;
import com.github.catvod.Init;

/** Minimal FongMi host facade delegating to CatVod Init. */
public final class App {
    private App() {}
    public static Context get() { return Init.context(); }
    public static Context getContext() { return Init.context(); }
    public static void execute(Runnable r) { Init.execute(r); }
    public static void post(Runnable r) { Init.post(r); }
    public static void post(Runnable r, long delay) { Init.postDelayed(r, delay); }
    public static android.app.Activity activity() { return Init.getActivity(); }
}
