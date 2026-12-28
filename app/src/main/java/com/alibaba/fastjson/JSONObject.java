package com.alibaba.fastjson;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Minimal FastJSON JSONObject shim backed by LinkedHashMap. */
public class JSONObject extends JSON implements Map<String, Object> {
    private final LinkedHashMap<String, Object> map;
    public JSONObject() { this.map = new LinkedHashMap<>(); }
    public JSONObject(int initialCapacity) { this.map = new LinkedHashMap<>(initialCapacity); }
    public JSONObject(boolean ordered) { this.map = new LinkedHashMap<>(); }
    public JSONObject(Map<String, Object> source) { this.map = new LinkedHashMap<>(source); }

    static JSONObject fromOrg(org.json.JSONObject src) {
        JSONObject out = new JSONObject();
        Iterator<String> keys = src.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            Object v = src.opt(k);
            out.map.put(k, wrap(v));
        }
        return out;
    }
    static Object wrap(Object v) {
        if (v == null || v == org.json.JSONObject.NULL) return null;
        if (v instanceof org.json.JSONObject) return fromOrg((org.json.JSONObject) v);
        if (v instanceof org.json.JSONArray) return JSONArray.fromOrg((org.json.JSONArray) v);
        return v;
    }
    org.json.JSONObject toOrg() {
        org.json.JSONObject out = new org.json.JSONObject();
        for (Entry<String, Object> e : map.entrySet()) {
            try {
                out.put(e.getKey(), unwrapValue(e.getValue()));
            } catch (org.json.JSONException ignored) {}
        }
        return out;
    }
    static Object unwrapValue(Object v) {
        if (v == null) return org.json.JSONObject.NULL;
        if (v instanceof JSONObject) return ((JSONObject) v).toOrg();
        if (v instanceof JSONArray) return ((JSONArray) v).toOrg();
        if (v instanceof Map<?, ?>) {
            org.json.JSONObject nested = new org.json.JSONObject();
            for (Entry<?, ?> entry : ((Map<?, ?>) v).entrySet()) {
                if (entry.getKey() != null) {
                    try { nested.put(String.valueOf(entry.getKey()), unwrapValue(entry.getValue())); }
                    catch (org.json.JSONException ignored) {}
                }
            }
            return nested;
        }
        if (v instanceof Collection<?>) {
            org.json.JSONArray nested = new org.json.JSONArray();
            for (Object item : (Collection<?>) v) nested.put(unwrapValue(item));
            return nested;
        }
        return v;
    }
    public JSONObject fluentPut(String key, Object value) { put(key, value); return this; }
    public JSONObject fluentRemove(Object key) { remove(key); return this; }
    public JSONObject getJSONObject(String key) {
        Object v = map.get(key);
        if (v instanceof JSONObject) return (JSONObject) v;
        if (v instanceof String) return JSON.parseObject((String) v);
        if (v instanceof Map) {
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) v;
            return new JSONObject(m);
        }
        return null;
    }
    public JSONArray getJSONArray(String key) {
        Object v = map.get(key);
        if (v instanceof JSONArray) return (JSONArray) v;
        if (v instanceof String) return JSON.parseArray((String) v);
        return null;
    }
    public String getString(String key) { Object v = map.get(key); return v == null ? null : String.valueOf(v); }
    public int getIntValue(String key) { Integer v = getInteger(key); return v == null ? 0 : v; }
    public Integer getInteger(String key) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try { return Integer.parseInt(s); } catch (Exception ignored) { return null; }
    }
    public long getLongValue(String key) { Long v = getLong(key); return v == null ? 0L : v; }
    public Long getLong(String key) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try { return Long.parseLong(s); } catch (Exception ignored) { return null; }
    }
    public boolean getBooleanValue(String key) { Boolean v = getBoolean(key); return v != null && v; }
    public Boolean getBoolean(String key) {
        Object v = map.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v == null) return null;
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }
    public double getDoubleValue(String key) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return v == null ? 0d : Double.parseDouble(String.valueOf(v)); } catch (Exception ignored) { return 0d; }
    }
    public BigDecimal getBigDecimal(String key) {
        Object v = map.get(key);
        try { return v == null ? null : new BigDecimal(String.valueOf(v)); } catch (Exception ignored) { return null; }
    }
    public <T> T getObject(String key, Class<T> clazz) {
        Object v = map.get(key);
        return v == null ? null : JSON.parseObject(JSON.toJSONString(v), clazz);
    }
    public <T> T toJavaObject(Class<T> clazz) { return JSON.parseObject(toJSONString(), clazz); }
    public Map<String, Object> getInnerMap() { return map; }
    @Override public String toJSONString() { return toOrg().toString(); }
    @Override public String toString() { return toJSONString(); }
    @Override public int size() { return map.size(); }
    @Override public boolean isEmpty() { return map.isEmpty(); }
    @Override public boolean containsKey(Object key) { return map.containsKey(key); }
    @Override public boolean containsValue(Object value) { return map.containsValue(value); }
    @Override public Object get(Object key) { return map.get(key); }
    @Override public Object put(String key, Object value) { return map.put(key, value); }
    @Override public Object remove(Object key) { return map.remove(key); }
    @Override public void putAll(Map<? extends String, ?> m) { map.putAll(m); }
    @Override public void clear() { map.clear(); }
    @Override public Set<String> keySet() { return map.keySet(); }
    @Override public Collection<Object> values() { return map.values(); }
    @Override public Set<Entry<String, Object>> entrySet() { return map.entrySet(); }
}
