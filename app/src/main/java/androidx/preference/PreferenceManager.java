package androidx.preference;

import android.content.Context;
import android.content.SharedPreferences;

/** Lightweight PreferenceManager shim delegating to context's default private preferences. */
public class PreferenceManager {
    public static SharedPreferences getDefaultSharedPreferences(Context context) {
        return context.getSharedPreferences(context.getPackageName() + "_preferences", Context.MODE_PRIVATE);
    }
    public static String getDefaultSharedPreferencesName(Context context) {
        return context.getPackageName() + "_preferences";
    }
}
