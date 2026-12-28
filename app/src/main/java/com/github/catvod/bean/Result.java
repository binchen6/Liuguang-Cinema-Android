package com.github.catvod.bean;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal CatVod Result bean shim for spiders marking host beans compileOnly. */
public class Result {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    @SerializedName("class")
    private List<Class> classes;
    @SerializedName("list")
    private List<Vod> list;
    @SerializedName("filters")
    private LinkedHashMap<String, List<Filter>> filters;
    @SerializedName("header")
    private Map<String, String> header;
    @SerializedName("playUrl")
    private String playUrl;
    @SerializedName("jxFrom")
    private String jxFrom;
    @SerializedName("parse")
    private int parse;
    @SerializedName("jx")
    private int jx;
    @SerializedName("page")
    private int page;
    @SerializedName("pagecount")
    private int pagecount;
    @SerializedName("limit")
    private int limit;
    @SerializedName("total")
    private int total;
    @SerializedName("url")
    private Object url;
    @SerializedName(value = "subs", alternate = {"subt"})
    private Object subs;
    public Result subt(Object subt) { this.subs = subt; return this; }
    @SerializedName("msg")
    private String msg;
    @SerializedName("format")
    private String format;
    @SerializedName("danmaku")
    private String danmaku;

    public static Result get() { return new Result(); }
    public static String string(List<Class> classes, List<Vod> list) {
        return get().classes(classes).vod(list).string();
    }
    public static String string(List<Class> classes, List<Vod> list, LinkedHashMap<String, List<Filter>> filters) {
        return get().classes(classes).vod(list).filters(filters).string();
    }
    public static String string(List<Vod> list) { return get().vod(list).string(); }
    public static String string(Vod vod) { return get().vod(vod).string(); }
    public static String error(String msg) { return get().msg(msg).string(); }
    public static Result objectFrom(String str) {
        try { return GSON.fromJson(str, Result.class); }
        catch (Throwable ignored) { return new Result(); }
    }
    public Result classes(List<Class> classes) { this.classes = classes; return this; }
    public Result vod(List<Vod> list) { this.list = list; return this; }
    public Result vod(Vod vod) { this.list = Collections.singletonList(vod); return this; }
    public Result filters(LinkedHashMap<String, List<Filter>> filters) { this.filters = filters; return this; }
    public Result page() { return page(1, 1, 20, 20); }
    public Result page(int page, int count, int limit, int total) {
        this.page = page; this.pagecount = count; this.limit = limit; this.total = total; return this;
    }
    public Result url(String url) { this.url = url; return this; }
    public Result url(List<String> urls) { this.url = urls; return this; }
    public Result parse() { this.parse = 1; return this; }
    public Result parse(int parse) { this.parse = parse; return this; }
    public Result jx() { this.jx = 1; return this; }
    public Result jx(int jx) { this.jx = jx; return this; }
    public Result header(Map<String, String> header) { this.header = header; return this; }
    public Result playUrl(String playUrl) { this.playUrl = playUrl; return this; }
    public Result subs(List<Sub> subs) { this.subs = subs; return this; }
    public Result msg(String msg) { this.msg = msg; return this; }
    public Result format(String format) { this.format = format; return this; }
    public Result danmaku(String danmaku) { this.danmaku = danmaku; return this; }
    public Result jxFrom(String jxFrom) { this.jxFrom = jxFrom; return this; }
    public String string() { return toString(); }
    @Override public String toString() { return GSON.toJson(this); }
}
