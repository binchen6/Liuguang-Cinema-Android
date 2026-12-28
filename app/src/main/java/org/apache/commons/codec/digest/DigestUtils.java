package org.apache.commons.codec.digest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.apache.commons.codec.binary.Hex;

/** Minimal Apache Commons DigestUtils shim. */
public class DigestUtils {
    private static byte[] digest(String algo, byte[] data) {
        try { return MessageDigest.getInstance(algo).digest(data == null ? new byte[0] : data); }
        catch (Exception e) { throw new RuntimeException(e); }
    }
    public static byte[] md5(byte[] data) { return digest("MD5", data); }
    public static byte[] sha1(byte[] data) { return digest("SHA-1", data); }
    public static byte[] sha256(byte[] data) { return digest("SHA-256", data); }
    public static String md5Hex(String data) { return Hex.encodeHexString(md5(data == null ? new byte[0] : data.getBytes(StandardCharsets.UTF_8))); }
    public static String md5Hex(byte[] data) { return Hex.encodeHexString(md5(data)); }
    public static String sha1Hex(String data) { return Hex.encodeHexString(sha1(data == null ? new byte[0] : data.getBytes(StandardCharsets.UTF_8))); }
    public static String sha1Hex(byte[] data) { return Hex.encodeHexString(sha1(data)); }
    public static String sha256Hex(String data) { return Hex.encodeHexString(sha256(data == null ? new byte[0] : data.getBytes(StandardCharsets.UTF_8))); }
    public static String sha256Hex(byte[] data) { return Hex.encodeHexString(sha256(data)); }
}
