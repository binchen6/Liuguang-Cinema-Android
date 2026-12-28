package org.apache.commons.codec.binary;

import java.nio.charset.StandardCharsets;

/** Minimal Apache Commons Base64 shim. */
public class Base64 {
    public static byte[] encodeBase64(byte[] binaryData) { return java.util.Base64.getEncoder().encode(binaryData == null ? new byte[0] : binaryData); }
    public static String encodeBase64String(byte[] binaryData) { return java.util.Base64.getEncoder().encodeToString(binaryData == null ? new byte[0] : binaryData); }
    public static String encodeBase64URLSafeString(byte[] binaryData) { return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(binaryData == null ? new byte[0] : binaryData); }
    public static byte[] decodeBase64(byte[] base64Data) { return decodeBase64(base64Data == null ? "" : new String(base64Data, StandardCharsets.ISO_8859_1)); }
    public static byte[] decodeBase64(String base64String) {
        if (base64String == null) return new byte[0];
        String s = base64String.replaceAll("\\s+", "");
        if (s.indexOf('-') >= 0 || s.indexOf('_') >= 0) return java.util.Base64.getUrlDecoder().decode(s);
        return java.util.Base64.getDecoder().decode(s);
    }
}
