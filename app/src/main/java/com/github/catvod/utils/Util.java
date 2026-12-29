package com.github.catvod.utils;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Lightweight standard CatVod utility helpers. */
public final class Util {
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    public static final String CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    public static final String WEB_VIEW = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";
    public static final String SAFARI = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15";
    public static final String ANDROID = WEB_VIEW;
    public static final String PC = CHROME;
    public static final String MOBILE = WEB_VIEW;
    private static final Pattern VIDEO = Pattern.compile(
        "(?i)\\.(?:m3u8?|mp4|mkv|webm|flv|avi|mov|wmv|ts|m4v|mpd|rmvb|rm|mpe?g|3gp)(?:$|[?#&])");
    private Util() {}
    private static String digest(String algorithm, String input) {
        try {
            byte[] bytes = MessageDigest.getInstance(algorithm).digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            char[] out = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                int value = bytes[i] & 0xff;
                out[i * 2] = HEX[value >>> 4];
                out[i * 2 + 1] = HEX[value & 15];
            }
            return new String(out);
        } catch (Exception ignored) { return ""; }
    }
    public static String md5(String input) { return digest("MD5", input); }
    public static String md5(byte[] input) {
        try {
            byte[] bytes = MessageDigest.getInstance("MD5").digest(input == null ? new byte[0] : input);
            char[] out = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                int v = bytes[i] & 0xff;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 15];
            }
            return new String(out);
        } catch (Exception ignored) { return ""; }
    }
    public static String md5(String input, String salt) { return md5((input == null ? "" : input) + (salt == null ? "" : salt)); }
    public static String sha1(String input) { return digest("SHA-1", input); }
    public static String sha256(String input) { return digest("SHA-256", input); }
    public static String base64Encode(byte[] input) {
        return Base64.getEncoder().encodeToString(input == null ? new byte[0] : input);
    }
    public static String base64Encode(String input) {
        return base64Encode((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
    }
    public static byte[] base64Decode(byte[] input) {
        try { return Base64.getDecoder().decode(input == null ? new byte[0] : input); }
        catch (Exception ignored) { return new byte[0]; }
    }
    public static String base64Decode(String input) {
        try { return new String(Base64.getDecoder().decode(input == null ? "" : input), StandardCharsets.UTF_8); }
        catch (Exception ignored) { return ""; }
    }
    public static String urlEncode(String input) {
        try { return URLEncoder.encode(input == null ? "" : input, StandardCharsets.UTF_8.name()); }
        catch (Exception ignored) { return input == null ? "" : input; }
    }
    public static String urlDecode(String input) {
        try { return URLDecoder.decode(input == null ? "" : input, StandardCharsets.UTF_8.name()); }
        catch (Exception ignored) { return input == null ? "" : input; }
    }
    public static boolean isEmpty(String value) { return value == null || value.isEmpty(); }
    public static boolean isNotEmpty(String value) { return value != null && !value.isEmpty(); }
    public static boolean isNull(String value) { return isEmpty(value) || "null".equalsIgnoreCase(value); }
    public static int parseInt(String value) { return parseInt(value, 0); }
    public static int parseInt(String value, int fallback) {
        try { return Integer.parseInt(value == null ? "" : value.trim()); } catch (Exception ignored) { return fallback; }
    }
    public static String rand(int length) {
        int size = Math.max(1, Math.min(256, length));
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder out = new StringBuilder(size);
        for (int i = 0; i < size; i++) out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        return out.toString();
    }
    public static String uuid() { return UUID.randomUUID().toString(); }
    public static String getFileName(String url) {
        if (url == null) return "";
        String value = url;
        int query = value.indexOf('?');
        if (query >= 0) value = value.substring(0, query);
        int hash = value.indexOf('#');
        if (hash >= 0) value = value.substring(0, hash);
        return value.substring(value.lastIndexOf('/') + 1);
    }
    public static String findByRegex(String input, String regex) {
        if (input == null || regex == null) return "";
        try {
            Matcher matcher = Pattern.compile(regex).matcher(input);
            if (!matcher.find()) return "";
            return matcher.groupCount() >= 1 ? matcher.group(1) : matcher.group(0);
        } catch (Exception ignored) { return ""; }
    }
    public static String findByRegex(String input, String regex, int group) {
        if (input == null || regex == null || group < 0) return "";
        try {
            Matcher matcher = Pattern.compile(regex).matcher(input);
            if (!matcher.find() || group > matcher.groupCount()) return "";
            return matcher.group(group);
        } catch (Exception ignored) { return ""; }
    }
    public static boolean isVideoFormat(String url) {
        return url != null && VIDEO.matcher(url).find();
    }
    public static String removeExt(String url) {
        if (url == null || url.isEmpty()) return "";
        int pathEnd = url.length();
        int query = url.indexOf('?');
        int hash = url.indexOf('#');
        if (query >= 0) pathEnd = Math.min(pathEnd, query);
        if (hash >= 0) pathEnd = Math.min(pathEnd, hash);
        int slash = url.lastIndexOf('/', pathEnd - 1);
        int dot = url.lastIndexOf('.', pathEnd - 1);
        if (dot > slash && dot + 1 < pathEnd) {
            String ext = url.substring(dot + 1, pathEnd);
            if (ext.matches("[A-Za-z0-9]{1,8}")) return url.substring(0, dot) + url.substring(pathEnd);
        }
        return url;
    }
    public static String fixUrl(String url) {
        if (url == null) return "";
        String value = url.trim();
        if (value.startsWith("//")) return "https:" + value;
        if (value.startsWith("http://") || value.startsWith("https://")) return value;
        if (value.startsWith("www.")) return "http://" + value;
        return value;
    }
    public static String fixUrl(String base, String src) {
        if (src == null || src.trim().isEmpty()) return "";
        String value = src.trim();
        if (value.startsWith("http://") || value.startsWith("https://")) return value;
        if (value.startsWith("//")) return "https:" + value;
        if (base == null || base.trim().isEmpty()) return fixUrl(value);
        try { return new java.net.URI(base.trim()).resolve(value).toString(); }
        catch (Exception ignored) { return fixUrl(value); }
    }
    public static String getHost(String url) {
        if (url == null || url.isEmpty()) return "";
        try { String h = new java.net.URI(url).getHost(); return h == null ? "" : h; }
        catch (Exception ignored) { return ""; }
    }
    public static String getHost(android.net.Uri uri) { return uri == null || uri.getHost() == null ? "" : uri.getHost(); }
    public static String getMimeType(String url) {
        if (url == null) return "application/octet-stream";
        String lower = lower(url.split("[?#]")[0]);
        if (lower.endsWith(".m3u8")) return "application/vnd.apple.mpegurl";
        if (lower.endsWith(".mpd")) return "application/dash+xml";
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".flv")) return "video/x-flv";
        if (lower.endsWith(".ts")) return "video/mp2t";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".srt")) return "application/x-subrip";
        if (lower.endsWith(".vtt")) return "text/vtt";
        return "application/octet-stream";
    }
    public static String getDigit(String text) {
        if (text == null) return "";
        return text.replaceAll("[^0-9]", "");
    }
    public static boolean isMedia(String url) { return isVideoFormat(url); }
    public static boolean isSub(String url) {
        if (url == null) return false;
        String l = lower(url);
        return l.contains(".srt") || l.contains(".ass") || l.contains(".ssa") || l.contains(".vtt");
    }
    public static boolean isVip(String url) {
        if (url == null) return false;
        String l = lower(url);
        return l.contains("v.qq.com") || l.contains("iqiyi.com") || l.contains("youku.com") || l.contains("mgtv.com") || l.contains("le.com") || l.contains("sohu.com");
    }
    public static boolean isBlackVodUrl(String input, String url) { return url == null || url.isEmpty(); }
    public static String unicodeToString(String str) {
        if (str == null || !str.contains("\\u")) return str == null ? "" : str;
        Matcher m = Pattern.compile("\\\\u([0-9a-fA-F]{4})").matcher(str);
        StringBuffer sb = new StringBuffer();
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(String.valueOf((char) Integer.parseInt(m.group(1), 16))));
        m.appendTail(sb);
        return sb.toString();
    }
    public static String substring(String text) { return substring(text, 1); }
    public static String substring(String text, int num) {
        return text == null || text.length() <= num ? "" : text.substring(0, text.length() - num);
    }
    public static java.util.Map<String, String> webHttpHeaders() {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        m.put("User-Agent", CHROME);
        return m;
    }
    public static String safe(String value, String fallback) { return isEmpty(value) ? fallback : value; }
    public static String lower(String value) { return value == null ? "" : value.toLowerCase(Locale.ROOT); }
}
