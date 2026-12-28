package com.alibaba.fastjson;

/** Minimal FastJSON exception shim. */
public class JSONException extends RuntimeException {
    public JSONException(String message) { super(message); }
    public JSONException(String message, Throwable cause) { super(message, cause); }
}
