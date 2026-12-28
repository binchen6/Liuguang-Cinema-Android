package com.alibaba.fastjson;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;

/** Minimal FastJSON JSONArray shim backed by ArrayList. */
public class JSONArray extends JSON implements List<Object> {
    private final ArrayList<Object> list;
    public JSONArray() { this.list = new ArrayList<>(); }
    public JSONArray(int initialCapacity) { this.list = new ArrayList<>(initialCapacity); }
    public JSONArray(List<Object> source) { this.list = new ArrayList<>(source); }

    static JSONArray fromOrg(org.json.JSONArray src) {
        JSONArray out = new JSONArray(src.length());
        for (int i = 0; i < src.length(); i++) out.list.add(JSONObject.wrap(src.opt(i)));
        return out;
    }
    org.json.JSONArray toOrg() {
        org.json.JSONArray out = new org.json.JSONArray();
        for (Object v : list) {
            out.put(JSONObject.unwrapValue(v));
        }
        return out;
    }
    public JSONObject getJSONObject(int index) {
        Object v = list.get(index);
        if (v instanceof JSONObject) return (JSONObject) v;
        if (v instanceof java.util.Map) {
            @SuppressWarnings("unchecked") java.util.Map<String, Object> m = (java.util.Map<String, Object>) v;
            return new JSONObject(m);
        }
        if (v instanceof String) return JSON.parseObject((String) v);
        return null;
    }
    public JSONArray getJSONArray(int index) {
        Object v = list.get(index);
        if (v instanceof JSONArray) return (JSONArray) v;
        if (v instanceof String) return JSON.parseArray((String) v);
        return null;
    }
    public String getString(int index) { Object v = list.get(index); return v == null ? null : String.valueOf(v); }
    public Boolean getBoolean(int index) {
        Object v = list.get(index);
        if (v instanceof Boolean) return (Boolean) v;
        if (v == null) return null;
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }
    public boolean getBooleanValue(int index) { Boolean v = getBoolean(index); return v != null && v; }
    public Integer getInteger(int index) {
        Object v = list.get(index);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v == null) return null;
        try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception ignored) { return null; }
    }
    public Long getLong(int index) {
        Object v = list.get(index);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v == null) return null;
        try { return Long.parseLong(String.valueOf(v).trim()); } catch (Exception ignored) { return null; }
    }
    public Double getDouble(int index) {
        Object v = list.get(index);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v == null) return null;
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception ignored) { return null; }
    }
    public double getDoubleValue(int index) { Double v = getDouble(index); return v == null ? 0d : v; }
    public Float getFloat(int index) {
        Object v = list.get(index);
        if (v instanceof Number) return ((Number) v).floatValue();
        if (v == null) return null;
        try { return Float.parseFloat(String.valueOf(v).trim()); } catch (Exception ignored) { return null; }
    }
    public float getFloatValue(int index) { Float v = getFloat(index); return v == null ? 0f : v; }
    public <T> T getObject(int index, Class<T> clazz) {
        Object v = list.get(index);
        return v == null ? null : JSON.parseObject(JSON.toJSONString(v), clazz);
    }
    public int getIntValue(int index) {
        Object v = list.get(index);
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v)); } catch (Exception ignored) { return 0; }
    }
    public long getLongValue(int index) {
        Object v = list.get(index);
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v)); } catch (Exception ignored) { return 0L; }
    }
    public <T> List<T> toJavaList(Class<T> clazz) {
        List<T> out = new ArrayList<>(list.size());
        for (Object item : list) out.add(JSON.parseObject(JSON.toJSONString(item), clazz));
        return out;
    }
    public JSONArray fluentAdd(Object e) { add(e); return this; }
    @Override public String toJSONString() { return toOrg().toString(); }
    @Override public String toString() { return toJSONString(); }
    @Override public int size() { return list.size(); }
    @Override public boolean isEmpty() { return list.isEmpty(); }
    @Override public boolean contains(Object o) { return list.contains(o); }
    @Override public Iterator<Object> iterator() { return list.iterator(); }
    @Override public Object[] toArray() { return list.toArray(); }
    @Override public <T> T[] toArray(T[] a) { return list.toArray(a); }
    @Override public boolean add(Object e) { return list.add(e); }
    @Override public boolean remove(Object o) { return list.remove(o); }
    @Override public boolean containsAll(Collection<?> c) { return list.containsAll(c); }
    @Override public boolean addAll(Collection<?> c) { return list.addAll(c); }
    @Override public boolean addAll(int index, Collection<?> c) { return list.addAll(index, c); }
    @Override public boolean removeAll(Collection<?> c) { return list.removeAll(c); }
    @Override public boolean retainAll(Collection<?> c) { return list.retainAll(c); }
    @Override public void clear() { list.clear(); }
    @Override public Object get(int index) { return list.get(index); }
    @Override public Object set(int index, Object element) { return list.set(index, element); }
    @Override public void add(int index, Object element) { list.add(index, element); }
    @Override public Object remove(int index) { return list.remove(index); }
    @Override public int indexOf(Object o) { return list.indexOf(o); }
    @Override public int lastIndexOf(Object o) { return list.lastIndexOf(o); }
    @Override public ListIterator<Object> listIterator() { return list.listIterator(); }
    @Override public ListIterator<Object> listIterator(int index) { return list.listIterator(index); }
    @Override public List<Object> subList(int fromIndex, int toIndex) { return list.subList(fromIndex, toIndex); }
}
