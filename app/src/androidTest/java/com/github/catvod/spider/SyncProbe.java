package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local fixture site reporting home hits to the loopback MockWebServer in its ext port. */
public class SyncProbe extends Spider {
    private String port = "1";
    private String key = "site";

    @Override public void init(android.content.Context context, String ext) {
        // ext is "<port>|<key>"
        if (ext != null && ext.contains("|")) {
            port = ext.substring(0, ext.indexOf('|'));
            key = ext.substring(ext.indexOf('|') + 1);
        }
    }

    @Override public String homeContent(boolean filters) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/hit/" + key).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        conn.connect();
        int code = conn.getResponseCode();
        BufferedReader reader = new BufferedReader(new InputStreamReader(code >= 400 ? conn.getErrorStream() : conn.getInputStream()));
        StringBuilder text = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) text.append(line);
        reader.close();
        conn.disconnect();
        if (code != 200) throw new java.io.IOException("HTTP " + code);
        return new JSONObject().put("list", new JSONArray().put(new JSONObject()
            .put("vod_id", key + "-1").put("vod_name", key + " 影片"))).toString();
    }

    @Override public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        return homeContent(filter);
    }

    @Override public String detailContent(List<String> ids) {
        return "";
    }

    @Override public String playerContent(String flag, String id, List<String> vip) {
        return "{\"parse\":0,\"url\":\"https://cdn.example.invalid/" + key + ".m3u8\"}";
    }
}
