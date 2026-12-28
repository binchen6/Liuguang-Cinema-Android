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
    public static Object parse(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.startsWith("{")) return parseObject(t);
        if (t.startsWith("[")) return parseArray(t);
        return t;
    }
    public static JSONObject parseObject(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        try { return JSONObject.fromOrg(new org.json.JSONObject(text)); }
        catch (org.json.JSONException e) { throw new JSONException(e.getMessage(), e); }
    }
    public static <T> T parseObject(String text, Class<T> clazz) {
        if (clazz == JSONObject.class) return clazz.cast(parseObject(text));
        return GSON.fromJson(text, clazz);
    }
    public static <T> T parseObject(String text, Type type) {
        return GSON.fromJson(text, type);
    }
    public static <T> T parseObject(String text, TypeReference<T> type) {
        return GSON.fromJson(text, type.getType());
    }
    public static JSONArray parseArray(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        try { return JSONArray.fromOrg(new org.json.JSONArray(text)); }
        catch (org.json.JSONException e) { throw new JSONException(e.getMessage(), e); }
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
