package com.github.catvod.spider;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import com.github.catvod.crawler.Spider;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Inert local player fixture exercising lazy-window timing and credential projection. */
public final class LazyPlaybackProbe extends Spider {
    private static final AtomicInteger RUNS = new AtomicInteger();

    @Override public String playerContent(String flag, String id, List<String> vip) throws Exception {
        if ("genuine-empty".equals(id)) return "";
        if ("slow-direct".equals(id)) {
            Thread.sleep(1700L);
            return new JSONObject().put("parse", 0).put("url", "https://cdn.example.invalid/slow.m3u8").toString();
        }
        if ("main-qr".equals(id)) {
            com.github.catvod.Init.postDelayed(() -> {
                Activity act = getActivity();
                if (act == null) {
                    SharedPreferences prefs = getContext().getSharedPreferences("lazy-creds", Context.MODE_PRIVATE);
                    prefs.edit().putInt("null_activity", prefs.getInt("null_activity", 0) + 1).apply();
                    com.github.catvod.utils.Notify.show("二维码弹窗打开失败，请重试");
                    return;
                }
                int run = RUNS.incrementAndGet();
                act.getSharedPreferences("lazy-creds", Context.MODE_PRIVATE).edit().putInt("runs", run).apply();
                new AlertDialog.Builder(act)
                    .setTitle("受控原生扫码窗口")
                    .setMessage("本地惰性窗口测试")
                    .setPositiveButton("Lazy保存并关闭", (d, w) -> {
                        act.getSharedPreferences("lazy-creds", Context.MODE_PRIVATE).edit()
                            .putString("uc_cookie", "__puus=localSavedValue123; uc_token=tok1").apply();
                        act.finish();
                    })
                    .setNegativeButton("取消", null)
                    .show();
            }, 1100L);
            return "";
        }
        if ("after-login".equals(id)) {
            SharedPreferences prefs = getContext().getSharedPreferences("lazy-creds", Context.MODE_PRIVATE);
            String saved = prefs.getString("uc_cookie", "");
            return new JSONObject().put("parse", 0)
                .put("url", saved.isEmpty() ? "" : "https://cdn.example.invalid/after-login.m3u8")
                .put("runs", prefs.getInt("runs", 0))
                .put("nullActivity", prefs.getInt("null_activity", 0))
                .put("hasLocal", !saved.isEmpty()).toString();
        }
        return "";
    }
}
