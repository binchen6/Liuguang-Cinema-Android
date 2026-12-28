package org.apache.commons.codec.binary;

/** Minimal Apache Commons Hex shim. */
public class Hex {
    private static final char[] DIGITS_LOWER = "0123456789abcdef".toCharArray();
    private static final char[] DIGITS_UPPER = "0123456789ABCDEF".toCharArray();
    public static char[] encodeHex(byte[] data) { return encodeHex(data, true); }
    public static char[] encodeHex(byte[] data, boolean toLowerCase) {
        char[] d = toLowerCase ? DIGITS_LOWER : DIGITS_UPPER;
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int v = data[i] & 0xFF;
            out[i * 2] = d[v >>> 4];
            out[i * 2 + 1] = d[v & 0x0F];
        }
        return out;
    }
    public static String encodeHexString(byte[] data) { return new String(encodeHex(data, true)); }
    public static byte[] decodeHex(String data) { return decodeHex(data.toCharArray()); }
    public static byte[] decodeHex(char[] data) {
        int len = data.length;
        byte[] out = new byte[len >> 1];
        for (int i = 0, j = 0; j < len; i++, j += 2) {
            out[i] = (byte) ((Character.digit(data[j], 16) << 4) | Character.digit(data[j + 1], 16));
        }
        return out;
    }
}
