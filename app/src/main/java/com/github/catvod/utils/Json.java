package com.github.catvod.utils;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.reflect.Type;
import java.util.Map;

/** Minimal CatVod Json utility shim backed by Gson. */
public final class Json {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private Json() {}
    public static boolean valid(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        try { JsonElement e = JsonParser.parseString(text); return e.isJsonObject() || e.isJsonArray(); }
        catch (Throwable ignored) { return false; }
    }
    public static boolean isObj(String text) {
        try { return text != null && JsonParser.parseString(text).isJsonObject(); }
        catch (Throwable ignored) { return false; }
    }
    public static boolean isArray(String text) {
        try { return text != null && JsonParser.parseString(text).isJsonArray(); }
        catch (Throwable ignored) { return false; }
    }
    public static JsonElement parse(String text) {
        try { return text == null ? new JsonObject() : JsonParser.parseString(text); }
        catch (Throwable ignored) { return new JsonObject(); }
    }
    public static JsonObject safeObject(String text) {
        JsonElement e = parse(text);
        return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
    }
    public static String safeString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return "";
        try { return obj.get(key).getAsString(); } catch (Throwable ignored) { return ""; }
    }
    public static <T> T objectFrom(String text, Class<T> type) {
        return GSON.fromJson(text, type);
    }
    public static <T> T objectFrom(String text, Type type) {
        return GSON.fromJson(text, type);
    }
    public static String toJson(Object value) { return GSON.toJson(value); }
    public static Map<String, String> toMap(String json) {
        try {
            JsonObject obj = safeObject(json);
            java.util.LinkedHashMap<String, String> out = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                out.put(e.getKey(), e.getValue().isJsonNull() ? "" : e.getValue().getAsString());
            }
            return out;
        } catch (Throwable ignored) { return new java.util.LinkedHashMap<>(); }
    }
}
