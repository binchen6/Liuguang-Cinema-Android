package org.apache.commons.lang3;

import java.util.Collection;

/** Minimal Apache Commons StringUtils shim. */
public final class StringUtils {
    private StringUtils() {}
    public static final String EMPTY = "";
    public static boolean isEmpty(CharSequence cs) { return cs == null || cs.length() == 0; }
    public static boolean isNotEmpty(CharSequence cs) { return !isEmpty(cs); }
    public static boolean isBlank(CharSequence cs) {
        if (isEmpty(cs)) return true;
        for (int i = 0; i < cs.length(); i++) if (!Character.isWhitespace(cs.charAt(i))) return false;
        return true;
    }
    public static boolean isNotBlank(CharSequence cs) { return !isBlank(cs); }
    public static String trim(String str) { return str == null ? null : str.trim(); }
    public static String defaultString(String str) { return str == null ? EMPTY : str; }
    public static String defaultIfBlank(String str, String def) { return isBlank(str) ? def : str; }
    public static String defaultIfEmpty(String str, String def) { return isEmpty(str) ? def : str; }
    public static boolean equals(CharSequence a, CharSequence b) { return a == b || (a != null && b != null && a.toString().equals(b.toString())); }
    public static boolean equalsIgnoreCase(CharSequence a, CharSequence b) { return a == b || (a != null && b != null && a.toString().equalsIgnoreCase(b.toString())); }
    public static String join(Iterable<?> iterable, String sep) {
        if (iterable == null) return null;
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Object item : iterable) {
            if (!first && sep != null) sb.append(sep);
            first = false;
            if (item != null) sb.append(item);
        }
        return sb.toString();
    }
    public static String join(Object[] array, String sep) {
        if (array == null) return null;
        return join(java.util.Arrays.asList(array), sep);
    }
    public static String join(Collection<?> collection, char sep) { return join(collection, String.valueOf(sep)); }
    public static String substringBetween(String str, String open, String close) {
        if (str == null || open == null || close == null) return null;
        int s = str.indexOf(open);
        if (s < 0) return null;
        int e = str.indexOf(close, s + open.length());
        return e < 0 ? null : str.substring(s + open.length(), e);
    }
    public static String substringAfter(String str, String sep) {
        if (isEmpty(str)) return str;
        if (sep == null) return EMPTY;
        int pos = str.indexOf(sep);
        return pos < 0 ? EMPTY : str.substring(pos + sep.length());
    }
    public static String substringBefore(String str, String sep) {
        if (isEmpty(str) || sep == null) return str;
        if (sep.isEmpty()) return EMPTY;
        int pos = str.indexOf(sep);
        return pos < 0 ? str : str.substring(0, pos);
    }
    public static String removeStart(String str, String remove) {
        if (isEmpty(str) || isEmpty(remove)) return str;
        return str.startsWith(remove) ? str.substring(remove.length()) : str;
    }
    public static String removeEnd(String str, String remove) {
        if (isEmpty(str) || isEmpty(remove)) return str;
        return str.endsWith(remove) ? str.substring(0, str.length() - remove.length()) : str;
    }
    public static boolean contains(CharSequence seq, CharSequence search) {
        return seq != null && search != null && seq.toString().contains(search);
    }
    public static boolean containsIgnoreCase(CharSequence seq, CharSequence search) {
        return seq != null && search != null && seq.toString().toLowerCase().contains(search.toString().toLowerCase());
    }
}
