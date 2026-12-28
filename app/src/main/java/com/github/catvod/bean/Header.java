package com.github.catvod.bean;

import java.util.LinkedHashMap;
import java.util.Map;

/** Minimal CatVod Header helper shim. */
public class Header {
    private final Map<String, String> map = new LinkedHashMap<>();
    public static Header create() { return new Header(); }
    public Header add(String k, String v) { if (k != null && v != null) map.put(k, v); return this; }
    public Map<String, String> get() { return map; }
}
