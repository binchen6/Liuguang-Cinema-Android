package org.apache.commons.io;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/** Minimal Apache Commons IOUtils shim. */
public class IOUtils {
    public static String toString(InputStream in, Charset charset) throws IOException {
        return new String(toByteArray(in), charset == null ? StandardCharsets.UTF_8 : charset);
    }
    public static String toString(InputStream in, String charset) throws IOException {
        return toString(in, charset == null ? StandardCharsets.UTF_8 : Charset.forName(charset));
    }
    public static byte[] toByteArray(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out);
        return out.toByteArray();
    }
    public static long copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        long total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
            total += n;
        }
        return total;
    }
    public static void closeQuietly(Closeable c) {
        if (c != null) try { c.close(); } catch (Throwable ignored) {}
    }
}
