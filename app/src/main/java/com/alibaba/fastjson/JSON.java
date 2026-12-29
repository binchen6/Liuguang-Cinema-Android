package com.alibaba.fastjson;

import com.google.gson.FieldNamingStrategy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.alibaba.fastjson.annotation.JSONField;
import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.util.List;

/** Minimal FastJSON entry-point shim bridging org.json & Gson for unshaded spider JARs. */
public abstract class JSON {
    private static final Gson GSON = new GsonBuilder()
        .disableHtmlEscaping()
        .setFieldNamingStrategy(new FieldNamingStrategy() {
            @Override public String translateName(Field f) {
                JSONField ann = f.getAnnotation(JSONField.class);
                if (ann != null && ann.name() != null && !ann.name().isEmpty()) return ann.name();
                return f.getName();
            }
        })
        .create();
    private static String stripBomAndTrim(String text) {
        if (text == null) return "";
        int start = 0;
        int len = text.length();
        while (start < len && (text.charAt(start) == '\uFEFF' || text.charAt(start) <= ' ')) start++;
        int end = len;
        while (end > start && text.charAt(end - 1) <= ' ') end--;
        return text.substring(start, end);
    }
    private static String unwrapJsonp(String t) {
        if (t.isEmpty() || t.charAt(0) == '{' || t.charAt(0) == '[') return t;
        int paren = t.indexOf('(');
        String end = t;
        while (end.endsWith(";")) end = end.substring(0, end.length() - 1).trim();
        if (paren > 0 && paren <= 96 && end.endsWith(")")) {
            String payload = end.substring(paren + 1, end.length() - 1).trim();
            if ((payload.startsWith("{") && payload.endsWith("}")) || (payload.startsWith("[") && payload.endsWith("]"))) {
                return payload;
            }
        }
        return t;
    }
    private static String normalizeFallback(String text) {
        try {
            return cn.liuguang.cinema.data.RepositoryInput.INSTANCE.normalizeJson(text, true);
        } catch (Throwable ignored) {
            return text;
        }
    }
    public static Object parse(String text) {
        if (text == null) return null;
        String t = unwrapJsonp(stripBomAndTrim(text));
        if (t.isEmpty()) return null;
        if (t.startsWith("{")) return parseObject(t);
        if (t.startsWith("[")) return parseArray(t);
        return t;
    }
    public static JSONObject parseObject(String text) {
        String t = unwrapJsonp(stripBomAndTrim(text));
        if (t.isEmpty()) return null;
        try { return JSONObject.fromOrg(new org.json.JSONObject(t)); }
        catch (org.json.JSONException first) {
            String normalized = normalizeFallback(t);
            if (!normalized.equals(t)) {
                try { return JSONObject.fromOrg(new org.json.JSONObject(normalized)); }
                catch (org.json.JSONException second) { throw new JSONException(second.getMessage(), second); }
            }
            throw new JSONException(first.getMessage(), first);
        }
    }
    public static <T> T parseObject(String text, Class<T> clazz) {
        if (clazz == JSONObject.class) return clazz.cast(parseObject(text));
        String t = unwrapJsonp(stripBomAndTrim(text));
        if (t.isEmpty()) return null;
        return GSON.fromJson(t, clazz);
    }
    public static <T> T parseObject(String text, Type type) {
        String t = unwrapJsonp(stripBomAndTrim(text));
        if (t.isEmpty()) return null;
        return GSON.fromJson(t, type);
    }
    public static <T> T parseObject(String text, TypeReference<T> type) {
        String t = unwrapJsonp(stripBomAndTrim(text));
        if (t.isEmpty()) return null;
        return GSON.fromJson(t, type.getType());
    }
    public static JSONArray parseArray(String text) {
        String t = unwrapJsonp(stripBomAndTrim(text));
        if (t.isEmpty()) return null;
        try { return JSONArray.fromOrg(new org.json.JSONArray(t)); }
        catch (org.json.JSONException first) {
            String normalized = normalizeFallback(t);
            if (!normalized.equals(t)) {
                try { return JSONArray.fromOrg(new org.json.JSONArray(normalized)); }
                catch (org.json.JSONException second) { throw new JSONException(second.getMessage(), second); }
            }
            throw new JSONException(first.getMessage(), first);
        }
    }
    public static <T> List<T> parseArray(String text, Class<T> clazz) {
        JSONArray arr = parseArray(text);
        if (arr == null) return java.util.Collections.emptyList();
        return arr.toJavaList(clazz);
    }
    public static String toJSONString(Object object) {
        if (object == null) return "null";
        if (object instanceof JSONObject || object instanceof JSONArray) return object.toString();
        return GSON.toJson(object);
    }
    public static Object toJSON(Object javaObject) {
        if (javaObject == null || javaObject instanceof JSONObject || javaObject instanceof JSONArray) return javaObject;
        return parse(GSON.toJson(javaObject));
    }
    public String toJSONString() { return toJSONString(this); }
    @Override public String toString() { return toJSONString(); }
}
