package com.lzy.okgo;

import com.github.catvod.crawler.Spider;
import java.util.LinkedHashMap;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Minimal OkGo shim routing client lookup and simple GET/POST requests to Spider.client(). */
public class OkGo {
    private static final OkGo INSTANCE = new OkGo();
    public static OkGo getInstance() { return INSTANCE; }
    public OkHttpClient getOkHttpClient() { return Spider.client(); }
    public void cancelTag(Object tag) {
        if (tag != null) com.github.catvod.net.OkHttp.cancel(String.valueOf(tag));
    }
    public void cancelAll() { com.github.catvod.net.OkHttp.cancelAll(); }
    public static GetRequest get(String url) { return new GetRequest(url); }
    public static PostRequest post(String url) { return new PostRequest(url); }

    public static class BaseRequest<T extends BaseRequest<T>> {
        protected final String url;
        protected final Map<String, String> headers = new LinkedHashMap<>();
        protected Object tag;
        protected BaseRequest(String url) { this.url = url == null ? "" : url; }
        @SuppressWarnings("unchecked") public T headers(String key, String value) {
            if (key != null && value != null) headers.put(key, value);
            return (T) this;
        }
        @SuppressWarnings("unchecked") public T tag(Object tag) { this.tag = tag; return (T) this; }
        protected Request.Builder builder() {
            Request.Builder b = new Request.Builder().url(url);
            if (tag != null) b.tag(tag);
            for (Map.Entry<String, String> e : headers.entrySet()) b.header(e.getKey(), e.getValue());
            return b;
        }
        public Response execute() throws java.io.IOException {
            return Spider.client().newCall(builder().build()).execute();
        }
    }
    public static class GetRequest extends BaseRequest<GetRequest> {
        public GetRequest(String url) { super(url); }
    }
    public static class PostRequest extends BaseRequest<PostRequest> {
        private RequestBody body = RequestBody.create(new byte[0], null);
        public PostRequest(String url) { super(url); }
        public PostRequest upJson(String json) {
            body = RequestBody.create(json == null ? "{}" : json, MediaType.parse("application/json; charset=utf-8"));
            return this;
        }
        public PostRequest upString(String content, MediaType mediaType) {
            body = RequestBody.create(content == null ? "" : content, mediaType);
            return this;
        }
        @Override protected Request.Builder builder() {
            return super.builder().post(body);
        }
    }
}
