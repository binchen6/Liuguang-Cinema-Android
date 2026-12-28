package fi.iki.elonen;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** Minimal NanoHTTPD Response shim for TVBox spiders returning NanoHTTPD.Response directly. */
public abstract class NanoHTTPD {
    public static final String MIME_PLAINTEXT = "text/plain";
    public static final String MIME_HTML = "text/html";
    public static final String MIME_JSON = "application/json";

    public static Response newFixedLengthResponse(String msg) {
        return newFixedLengthResponse(Response.Status.OK, MIME_HTML, msg);
    }
    public static Response newFixedLengthResponse(Response.IStatus status, String mimeType, String txt) {
        byte[] bytes = (txt == null ? "" : txt).getBytes(StandardCharsets.UTF_8);
        return new Response(status, mimeType, new ByteArrayInputStream(bytes), bytes.length);
    }
    public static Response newFixedLengthResponse(Response.IStatus status, String mimeType, InputStream data, long totalBytes) {
        return new Response(status, mimeType, data, totalBytes);
    }
    public static Response newChunkedResponse(Response.IStatus status, String mimeType, InputStream data) {
        return new Response(status, mimeType, data, -1L);
    }

    public static class Response {
        public interface IStatus {
            int getRequestStatus();
            String getDescription();
        }
        public enum Status implements IStatus {
            OK(200, "OK"),
            PARTIAL_CONTENT(206, "Partial Content"),
            REDIRECT(301, "Moved Permanently"),
            FOUND(302, "Found"),
            NOT_MODIFIED(304, "Not Modified"),
            BAD_REQUEST(400, "Bad Request"),
            UNAUTHORIZED(401, "Unauthorized"),
            FORBIDDEN(403, "Forbidden"),
            NOT_FOUND(404, "Not Found"),
            RANGE_NOT_SATISFIABLE(416, "Requested Range Not Satisfiable"),
            INTERNAL_ERROR(500, "Internal Server Error");
            private final int status;
            private final String desc;
            Status(int status, String desc) { this.status = status; this.desc = desc; }
            @Override public int getRequestStatus() { return status; }
            @Override public String getDescription() { return status + " " + desc; }
        }
        private final IStatus status;
        private final String mimeType;
        private final InputStream data;
        private final long contentLength;
        private final Map<String, String> header = new LinkedHashMap<>();
        public Response(IStatus status, String mimeType, InputStream data, long totalBytes) {
            this.status = status == null ? Status.OK : status;
            this.mimeType = mimeType == null ? MIME_PLAINTEXT : mimeType;
            this.data = data;
            this.contentLength = totalBytes;
        }
        public void addHeader(String name, String value) { if (name != null && value != null) header.put(name, value); }
        public IStatus getStatus() { return status; }
        public String getMimeType() { return mimeType; }
        public InputStream getData() { return data; }
        public long getContentLength() { return contentLength; }
        public Map<String, String> getHeaders() { return header; }
        public String getHeader(String name) { return header.get(name); }
    }
}
