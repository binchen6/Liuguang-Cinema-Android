package com.github.catvod.utils;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Standard JCA crypto shim for CatVod spiders. */
public final class Crypto {
    private Crypto() {}
    private static String hex(byte[] data) {
        char[] chars = "0123456789abcdef".toCharArray();
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int v = data[i] & 0xFF;
            out[i * 2] = chars[v >>> 4];
            out[i * 2 + 1] = chars[v & 0x0F];
        }
        return new String(out);
    }
    public static String md5(String src) { return md5(src, "UTF-8"); }
    public static String md5(String src, String charset) {
        try { return hex(MessageDigest.getInstance("MD5").digest((src == null ? "" : src).getBytes(charset))); }
        catch (Exception ignored) { return ""; }
    }
    public static String sha1(String src) {
        try { return hex(MessageDigest.getInstance("SHA-1").digest((src == null ? "" : src).getBytes(StandardCharsets.UTF_8))); }
        catch (Exception ignored) { return ""; }
    }
    public static String sha256(String src) {
        try { return hex(MessageDigest.getInstance("SHA-256").digest((src == null ? "" : src).getBytes(StandardCharsets.UTF_8))); }
        catch (Exception ignored) { return ""; }
    }
    public static String hmac(String data, String key, String algo) {
        try {
            Mac mac = Mac.getInstance(algo);
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), algo));
            return hex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ignored) { return ""; }
    }
    public static String aesEncrypt(String data, String key, String iv, String transformation) {
        try {
            Cipher c = Cipher.getInstance(transformation);
            SecretKeySpec ks = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "AES");
            if (transformation.toUpperCase().contains("ECB") || iv == null || iv.isEmpty()) c.init(Cipher.ENCRYPT_MODE, ks);
            else c.init(Cipher.ENCRYPT_MODE, ks, new IvParameterSpec(iv.getBytes(StandardCharsets.UTF_8)));
            return Base64.getEncoder().encodeToString(c.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ignored) { return ""; }
    }
    public static String aesDecrypt(String data, String key, String iv, String transformation) {
        try {
            Cipher c = Cipher.getInstance(transformation);
            SecretKeySpec ks = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "AES");
            if (transformation.toUpperCase().contains("ECB") || iv == null || iv.isEmpty()) c.init(Cipher.DECRYPT_MODE, ks);
            else c.init(Cipher.DECRYPT_MODE, ks, new IvParameterSpec(iv.getBytes(StandardCharsets.UTF_8)));
            return new String(c.doFinal(Base64.getDecoder().decode(data)), StandardCharsets.UTF_8);
        } catch (Exception ignored) { return ""; }
    }
    public static String rsaEncrypt(String data, String publicKeyBase64) {
        try {
            byte[] keyBytes = Base64.getDecoder().decode(publicKeyBase64);
            PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(keyBytes));
            Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            c.init(Cipher.ENCRYPT_MODE, pub);
            return Base64.getEncoder().encodeToString(c.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ignored) { return ""; }
    }
    public static String randomKey(int size) { return Util.rand(size); }
}
