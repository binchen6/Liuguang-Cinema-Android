package com.github.catvod.bean;

import com.google.gson.annotations.SerializedName;

/** Minimal CatVod Sub bean shim. */
public class Sub {
    @SerializedName("url") private String url;
    @SerializedName("name") private String name;
    @SerializedName("lang") private String lang;
    @SerializedName("format") private String format;
    public static Sub create() { return new Sub(); }
    public Sub name(String v) { this.name = v; return this; }
    public Sub url(String v) { this.url = v; return this; }
    public Sub lang(String v) { this.lang = v; return this; }
    public Sub format(String v) { this.format = v; return this; }
    public String getUrl() { return url; }
    public String getName() { return name; }
    public String getLang() { return lang; }
    public String getFormat() { return format; }
}
