package com.cb08.recordcard;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * OpenAI 兼容的语音转写客户端（multipart/form-data 上传音频）。
 *
 * 兼容：OpenAI /audio/transcriptions、Groq、硅基流动、各类网关，
 * 以及本地 faster-whisper / whisper.cpp 的 OpenAI 兼容服务。
 *
 * 请求体：file（音频）+ model + language + response_format=json
 * 响应体：JSON，优先取 text 字段（也兼容 result / transcription / content 与纯文本）。
 *
 * 用法（后台线程）：
 * <pre>
 *   AsrClient.Call call = AsrClient.fileCall(ctx, cfg, audio);
 *   call.execute(progress);        // 阻塞
 *   // 任意线程：call.cancel()  会中断上传与等待响应
 * </pre>
 */
public class AsrClient {

    public interface Progress {
        void onProgress(int percent, String phase);
    }

    public static class Result {
        public String text = "";
        public String raw = "";
        /** 客户端测得的整体耗时（毫秒） */
        public long elapsedMs = 0;
        /** 服务返回里带的模型名（可能为空） */
        public String model = "";
        /** 服务返回里带的引擎名（如 faster-whisper，可能为空） */
        public String engine = "";
        /** 服务自报的识别耗时（毫秒），0 表示服务未提供 */
        public long serverMs = 0;

        /** 结果卡片上展示的附加信息：耗时 / 模型 / 引擎 */
        public String metaText() {
            StringBuilder sb = new StringBuilder();
            long ms = serverMs > 0 ? serverMs : elapsedMs;
            if (ms > 0) {
                sb.append("耗时 ").append(formatMs(ms));
            }
            if (model != null && model.length() > 0) {
                if (sb.length() > 0) {
                    sb.append(" · ");
                }
                sb.append("模型 ").append(model);
            }
            if (engine != null && engine.length() > 0) {
                if (sb.length() > 0) {
                    sb.append(" · ");
                }
                sb.append("引擎 ").append(engine);
            }
            return sb.toString();
        }
    }

    static String formatMs(long ms) {
        if (ms < 1000) {
            return ms + "ms";
        }
        return String.format(Locale.US, "%.1fs", ms / 1000.0);
    }

    /** 待上传的数据源；允许重复调用 writeTo（重定向时复用） */
    public interface Body {
        /** 字节数；<=0 表示未知（改用 chunked 传输） */
        long size();

        void writeTo(OutputStream os) throws IOException;
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int MIN_READ_TIMEOUT_MS = 60000;
    private static final int MAX_READ_TIMEOUT_MS = 300000;
    private static final int MAX_RESPONSE = 262144;
    private static final long MAX_UPLOAD_BYTES = 25L * 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;

    /* ---------------- 可取消的调用 ---------------- */

    public static final class Call {
        private final String url;
        private final String apiKey;
        private final String model;
        private final String language;
        private final String fileName;
        private final String mime;
        private final Body body;

        private volatile HttpURLConnection conn;
        private volatile boolean cancelled;

        private Call(String url, String apiKey, String model, String language,
                     String fileName, String mime, Body body) {
            this.url = url;
            this.apiKey = apiKey;
            this.model = model;
            this.language = language;
            this.fileName = fileName;
            this.mime = mime;
            this.body = body;
        }

        /**
         * 取消：置标志并断开连接，使阻塞中的读写立即抛异常退出（A-S03）。
         * 可在任意线程调用。
         */
        public void cancel() {
            cancelled = true;
            HttpURLConnection c = conn;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public Result execute(Progress p) throws IOException {
            String target = url;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                Result r = attempt(target, p);
                if (r != null) {
                    return r;
                }
                // attempt 内部处理重定向：返回 null 表示需要换地址重试
                target = nextUrl;
                nextUrl = null;
            }
            throw new IOException("重定向次数过多（>" + MAX_REDIRECTS + "），请直接填写最终地址");
        }

        private String nextUrl;

        /** 返回 null 表示收到 307/308，需要按 nextUrl 重新请求 */
        private Result attempt(String target, Progress p) throws IOException {
            checkCancelled();
            final long t0 = System.nanoTime();
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(target).openConnection();
                conn = c;
                c.setRequestMethod("POST");
                c.setConnectTimeout(CONNECT_TIMEOUT_MS);
                c.setReadTimeout(readTimeoutFor(body.size()));
                c.setDoOutput(true);
                c.setUseCaches(false);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", "CB08RecordCard/1.2 (Android)");
                c.setRequestProperty("Accept", "application/json");
                c.setRequestProperty("Accept-Encoding", "identity");
                String key = apiKey == null ? "" : apiKey.trim();
                if (key.length() > 0) {
                    c.setRequestProperty("Authorization", "Bearer " + key);
                }

                String boundary = newBoundary();
                byte[] head = ("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\""
                        + safeToken(fileName, "audio.wav") + "\"\r\n"
                        + "Content-Type: " + (mime == null ? "application/octet-stream" : mime)
                        + "\r\n\r\n").getBytes(UTF8);
                StringBuilder tailSb = new StringBuilder();
                tailSb.append("\r\n").append(part(boundary, "model", safeToken(model, "")));
                String lang = language == null ? "" : language.trim();
                if (lang.length() > 0) {
                    tailSb.append(part(boundary, "language", safeToken(lang, "")));
                }
                tailSb.append(part(boundary, "response_format", "json"));
                tailSb.append("--").append(boundary).append("--\r\n");
                byte[] tail = tailSb.toString().getBytes(UTF8);

                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

                long dataSize = body.size();
                boolean known = dataSize > 0;
                if (known) {
                    c.setFixedLengthStreamingMode(head.length + dataSize + tail.length);
                } else {
                    c.setChunkedStreamingMode(16384);
                }

                if (p != null) {
                    p.onProgress(0, "正在上传音频…");
                }
                OutputStream os = c.getOutputStream();
                try {
                    os.write(head);
                    body.writeTo(new CountingStream(os, dataSize, p, this));
                    os.write(tail);
                    os.flush();
                } catch (IOException e) {
                    if (cancelled) {
                        throw new IOException("已取消");
                    }
                    throw new IOException("上传中断：" + readable(e), e);
                } finally {
                    Down.closeQuietly(os);
                }

                checkCancelled();
                int code = c.getResponseCode();
                String location = c.getHeaderField("Location");

                if (code == 307 || code == 308) {
                    if (location == null || location.length() == 0) {
                        throw new IOException("HTTP " + code + "：服务要求重定向但未提供 Location");
                    }
                    nextUrl = resolve(target, location);
                    if (nextUrl.startsWith("http://") && target.startsWith("https://")) {
                        throw new IOException("服务把 HTTPS 请求重定向到明文 HTTP，已拒绝");
                    }
                    return null;
                }
                if (code == 301 || code == 302 || code == 303) {
                    String to = location == null ? "" : location;
                    throw new IOException("服务返回 " + code + " 重定向"
                            + (to.length() > 0 ? "（" + resolve(target, to) + "）" : "")
                            + "，请直接填写跳转后的地址");
                }

                if (p != null && code >= 200 && code < 300) {
                    p.onProgress(100, "已上传，等待识别结果…");
                }
                String text;
                InputStream in = null;
                try {
                    in = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
                    text = readAll(in, this);
                } finally {
                    Down.closeQuietly(in);
                }

                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code + "：" + explain(code, text));
                }
                Result r = new Result();
                r.raw = text;
                r.text = pickText(text);
                r.elapsedMs = (System.nanoTime() - t0) / 1000000L;
                r.model = metaString(text, "model", "asr_model");
                r.engine = metaString(text, "engine", "backend", "provider", "service");
                r.serverMs = metaMillis(text);
                return r;
            } catch (java.net.SocketTimeoutException e) {
                if (cancelled) {
                    throw new IOException("已取消");
                }
                throw new IOException("请求超时（网络慢或服务端处理时间过长），可稍后重试");
            } catch (javax.net.ssl.SSLException e) {
                if (cancelled) {
                    throw new IOException("已取消");
                }
                throw new IOException("HTTPS 握手失败：若使用自建服务，请用受信任证书，"
                        + "或改用局域网 http（应用会提示明文风险）");
            } catch (java.net.UnknownHostException e) {
                throw new IOException("无法解析域名，请检查网络与地址");
            } catch (java.net.ConnectException e) {
                throw new IOException("无法连接服务，请检查地址与端口、确认服务已启动");
            } catch (IOException e) {
                if (cancelled) {
                    throw new IOException("已取消");
                }
                throw e;
            } finally {
                if (conn == c) {
                    conn = null;
                }
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        private void checkCancelled() throws IOException {
            if (cancelled) {
                throw new IOException("已取消");
            }
        }
    }

    /* ---------------- 对外入口 ---------------- */

    /** 转写一个本地录音文件；URL 非法时直接抛 IOException */
    public static Call fileCall(Context ctx, AsrConfig cfg, final LocalAudio audio) throws IOException {
        String url = requireUrl(cfg);
        long size = audio.size;
        if (size > MAX_UPLOAD_BYTES) {
            throw new IOException("文件过大（" + Protocol.formatSize(size) + "），单次上传上限 25MB");
        }
        Body body = new Body() {
            @Override
            public long size() {
                return audio.size;
            }

            @Override
            public void writeTo(OutputStream os) throws IOException {
                InputStream is = audio.open(ctx);
                try {
                    copy(is, os);
                } finally {
                    Down.closeQuietly(is);
                }
            }
        };
        return new Call(url, cfg.apiKey, cfg.model, cfg.language,
                audio.name, audio.mime(), body);
    }

    /** 用 0.5 秒静音做连通性 / 鉴权自检 */
    public static Call selfTestCall(AsrConfig cfg) throws IOException {
        String url = requireUrl(cfg);
        final byte[] wav = silentWav(500);
        Body body = new Body() {
            @Override
            public long size() {
                return wav.length;
            }

            @Override
            public void writeTo(OutputStream os) throws IOException {
                os.write(wav);
            }
        };
        return new Call(url, cfg.apiKey, cfg.model, cfg.language,
                "selftest.wav", "audio/wav", body);
    }

    private static String requireUrl(AsrConfig cfg) throws IOException {
        String err = AsrConfig.validate(cfg.url);
        if (err != null) {
            throw new IOException(err);
        }
        return AsrConfig.normalizeUrl(cfg.url);
    }

    /* ---------------- 内部工具 ---------------- */

    private static int readTimeoutFor(long size) {
        if (size <= 0) {
            return MIN_READ_TIMEOUT_MS;
        }
        long mb = Math.max(1, size / (1024 * 1024));
        long t = MIN_READ_TIMEOUT_MS + mb * 10000L;
        return (int) Math.min(t, MAX_READ_TIMEOUT_MS);
    }

    private static String newBoundary() {
        byte[] b = new byte[8];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder("----CB08Boundary");
        for (byte x : b) {
            sb.append(String.format(Locale.US, "%02x", x & 0xFF));
        }
        return sb.toString();
    }

    /** 过滤 CR/LF/引号/控制字符，防止 multipart 头注入（A-M01） */
    static String safeToken(String v, String fallback) {
        if (v == null) {
            return fallback;
        }
        String s = v.replaceAll("[\\r\\n\\t\"\\\\]", "_").trim();
        if (s.length() == 0) {
            return fallback;
        }
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    private static String part(String boundary, String name, String value) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name
                + "\"\r\n\r\n" + (value == null ? "" : value) + "\r\n";
    }

    private static String resolve(String base, String location) {
        try {
            java.net.URI b = java.net.URI.create(base);
            java.net.URI l = java.net.URI.create(location);
            return b.resolve(l).toString();
        } catch (Exception e) {
            return location;
        }
    }

    private static String readable(Throwable e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }

    /** HTTP 错误码 → 可执行的中文提示，并隐去疑似凭证（A-M08） */
    static String explain(int code, String bodyText) {
        String body = redact(brief(bodyText));
        switch (code) {
            case 400:
                return "请求被拒绝（模型名或音频格式可能不支持）" + suffix(body);
            case 401:
                return "鉴权失败，请检查 API Key" + suffix(body);
            case 403:
                return "无权限访问该模型或服务" + suffix(body);
            case 404:
                return "接口不存在，请检查服务地址（应指向 /v1/audio/transcriptions）" + suffix(body);
            case 413:
                return "音频过大，服务拒绝接收（请缩短录音或换用支持大文件的服务）" + suffix(body);
            case 429:
                return "请求过于频繁或额度不足，请稍后再试" + suffix(body);
            default:
                if (code >= 500) {
                    return "服务端错误（" + code + "），请稍后重试" + suffix(body);
                }
                return "请求失败" + suffix(body);
        }
    }

    private static String suffix(String body) {
        return body == null || body.length() == 0 ? "" : "：\n" + body;
    }

    /** 隐去响应体里的疑似密钥 */
    static String redact(String s) {
        if (s == null) {
            return null;
        }
        return s.replaceAll("sk-[A-Za-z0-9_\\-]{8,}", "sk-***")
                .replaceAll("(?i)bearer\\s+[A-Za-z0-9._\\-]{8,}", "Bearer ***");
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace("\r", " ").replace("\n", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    /** 统计上传字节数并上报进度；同时负责取消检查 */
    private static class CountingStream extends OutputStream {
        private final OutputStream out;
        private final long total;
        private final Progress p;
        private final Call call;
        private long written = 0;
        private int lastPct = -1;

        CountingStream(OutputStream out, long total, Progress p, Call call) {
            this.out = out;
            this.total = total;
            this.p = p;
            this.call = call;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            tick(1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            tick(len);
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        private void tick(int n) throws IOException {
            written += n;
            if (call != null && call.isCancelled()) {
                throw new IOException("已取消");
            }
            if (p != null && total > 0) {
                int pct = (int) Math.min(99, written * 100 / total);
                if (pct != lastPct) {
                    lastPct = pct;
                    p.onProgress(pct, "正在上传音频 " + pct + "%");
                }
            }
        }
    }

    private static void copy(InputStream is, OutputStream os) throws IOException {
        byte[] buf = new byte[16384];
        int r;
        while ((r = is.read(buf)) > 0) {
            os.write(buf, 0, r);
        }
    }

    /** 读响应体：逐块检查取消与大小上限（A-S03 / A-M03） */
    private static String readAll(InputStream in, Call call) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) {
            if (call != null && call.isCancelled()) {
                throw new IOException("已取消");
            }
            bos.write(buf, 0, r);
            if (bos.size() > MAX_RESPONSE) {
                throw new IOException("服务返回内容过大（>" + (MAX_RESPONSE / 1024)
                        + "KB），该地址可能不是转写接口");
            }
        }
        return new String(bos.toByteArray(), UTF8);
    }

    /* ---------------- 响应解析 ---------------- */

    private static final String[] TEXT_KEYS = {"text", "result", "transcription", "content"};

    /**
     * 从响应体里取识别文本：优先 text，其次 result / transcription / content，
     * 支持嵌套对象/数组；非 JSON 直接当纯文本返回。
     *
     * 用结构化解析而不是字符串扫描，避免「其它字段的值里含有 "text":」被误取（A-M03）；
     * 解析器自带（不依赖 org.json）以便在纯 JVM 环境下单测。
     */
    static String pickText(String body) {
        if (body == null) {
            return "";
        }
        String s = body.trim();
        if (s.length() == 0) {
            return "";
        }
        Object root;
        try {
            root = MiniJson.parse(s);
        } catch (Throwable t) {
            root = null;
        }
        if (root != null) {
            String t = textFrom(root);
            return t == null ? "" : t;
        }
        if (!s.startsWith("{") && !s.startsWith("[")) {
            return s;
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static String textFrom(Object o) {
        if (o instanceof java.util.Map) {
            java.util.Map<String, Object> m = (java.util.Map<String, Object>) o;
            for (String k : TEXT_KEYS) {
                Object v = m.get(k);
                if (v instanceof String) {
                    if (((String) v).trim().length() > 0) {
                        return (String) v;
                    }
                } else if (v instanceof java.util.Map || v instanceof java.util.List) {
                    String inner = textFrom(v);
                    if (inner != null && inner.trim().length() > 0) {
                        return inner;
                    }
                }
            }
            return null;
        }
        if (o instanceof java.util.List) {
            for (Object v : (java.util.List<Object>) o) {
                String t = textFrom(v);
                if (t != null && t.trim().length() > 0) {
                    return t;
                }
            }
        }
        return null;
    }

    /** 从响应 JSON 里取字符串字段（只看顶层对象）；取不到返回空串 */
    static String metaString(String body, String... keys) {
        Object root = parseJsonQuietly(body);
        if (!(root instanceof java.util.Map)) {
            return "";
        }
        java.util.Map<?, ?> m = (java.util.Map<?, ?>) root;
        for (String k : keys) {
            Object v = m.get(k);
            if (v instanceof String) {
                String t = ((String) v).trim();
                if (t.length() > 0) {
                    return t;
                }
            }
        }
        return "";
    }

    /** 服务自报耗时：优先毫秒字段，其次秒字段；都没有返回 0 */
    static long metaMillis(String body) {
        Object root = parseJsonQuietly(body);
        if (!(root instanceof java.util.Map)) {
            return 0;
        }
        java.util.Map<?, ?> m = (java.util.Map<?, ?>) root;
        String[] msKeys = {"duration_ms", "elapsed_ms", "took_ms", "time_ms", "inference_ms", "cost_ms"};
        for (String k : msKeys) {
            long v = asLong(m.get(k));
            if (v > 0) {
                return v;
            }
            double d = asDouble(m.get(k));
            if (d > 0) {
                return Math.round(d);
            }
        }
        String[] secKeys = {"duration", "elapsed", "took", "time", "inference_time"};
        for (String k : secKeys) {
            double sec = asDouble(m.get(k));
            if (sec > 0) {
                // 服务可能直接给秒（0.83）也可能给毫秒（830），后者按秒换算会翻 1000 倍
                return sec < 600 ? Math.round(sec * 1000.0) : Math.round(sec);
            }
        }
        return 0;
    }

    private static Object parseJsonQuietly(String body) {
        if (body == null) {
            return null;
        }
        String s = body.trim();
        if (!s.startsWith("{")) {
            return null;
        }
        try {
            return MiniJson.parse(s);
        } catch (Throwable t) {
            return null;
        }
    }

    private static long asLong(Object v) {
        if (v instanceof Double) {
            return Math.round((Double) v);
        }
        if (v instanceof String) {
            try {
                return Math.round(Double.parseDouble(((String) v).trim()));
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    private static double asDouble(Object v) {
        if (v instanceof Double) {
            return (Double) v;
        }
        if (v instanceof String) {
            try {
                return Double.parseDouble(((String) v).trim());
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    /**
     * 极简 JSON 解析器：只处理标准 JSON（对象/数组/字符串/数字/布尔/null）。
     * 产出的结构是 Map / List / String / Double / Boolean / null。
     */
    static final class MiniJson {        private final String s;
        private int i = 0;
        private int depth = 0;

        private MiniJson(String s) {
            this.s = s;
        }

        static Object parse(String text) {
            MiniJson p = new MiniJson(text);
            Object v = p.value();
            p.ws();
            if (p.i != text.length()) {
                throw new IllegalArgumentException("trailing content");
            }
            return v;
        }

        private void ws() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\uFEFF') {
                    i++;
                } else {
                    break;
                }
            }
        }

        private Object value() {
            ws();
            if (i >= s.length()) {
                throw new IllegalArgumentException("eof");
            }
            char c = s.charAt(i);
            switch (c) {
                case '{':
                    return object();
                case '[':
                    return array();
                case '"':
                    return string();
                case 't':
                    expect("true");
                    return Boolean.TRUE;
                case 'f':
                    expect("false");
                    return Boolean.FALSE;
                case 'n':
                    expect("null");
                    return null;
                default:
                    return number();
            }
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, i)) {
                throw new IllegalArgumentException("expect " + lit);
            }
            i += lit.length();
        }

        private java.util.Map<String, Object> object() {
            if (++depth > 32) {
                throw new IllegalArgumentException("too deep");
            }
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            i++; // '{'
            ws();
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                depth--;
                return m;
            }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') {
                    throw new IllegalArgumentException("key expected");
                }
                String k = string();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') {
                    throw new IllegalArgumentException("colon expected");
                }
                i++;
                m.put(k, value());
                ws();
                if (i >= s.length()) {
                    throw new IllegalArgumentException("eof in object");
                }
                char c = s.charAt(i);
                if (c == ',') {
                    i++;
                    continue;
                }
                if (c == '}') {
                    i++;
                    depth--;
                    return m;
                }
                throw new IllegalArgumentException("bad object");
            }
        }

        private java.util.List<Object> array() {
            if (++depth > 32) {
                throw new IllegalArgumentException("too deep");
            }
            java.util.List<Object> a = new java.util.ArrayList<>();
            i++; // '['
            ws();
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                depth--;
                return a;
            }
            while (true) {
                a.add(value());
                ws();
                if (i >= s.length()) {
                    throw new IllegalArgumentException("eof in array");
                }
                char c = s.charAt(i);
                if (c == ',') {
                    i++;
                    continue;
                }
                if (c == ']') {
                    i++;
                    depth--;
                    return a;
                }
                throw new IllegalArgumentException("bad array");
            }
        }

        private String string() {
            i++; // 开引号
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (i >= s.length()) {
                    throw new IllegalArgumentException("eof in string");
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'b':
                        sb.append('\b');
                        break;
                    case 'f':
                        sb.append('\f');
                        break;
                    case '"':
                    case '\\':
                    case '/':
                        sb.append(e);
                        break;
                    case 'u':
                        if (i + 4 > s.length()) {
                            throw new IllegalArgumentException("bad unicode");
                        }
                        sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                        break;
                    default:
                        throw new IllegalArgumentException("bad escape");
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Double number() {
            int start = i;
            while (i < s.length()) {
                char c = s.charAt(i);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.'
                        || c == 'e' || c == 'E') {
                    i++;
                } else {
                    break;
                }
            }
            if (i == start) {
                throw new IllegalArgumentException("bad number");
            }
            return Double.valueOf(s.substring(start, i));
        }
    }

    /** 取 JSON 中某个 key 的字符串值（支持转义）；保留旧实现供既有测试与诊断使用 */
    static String jsonString(String json, String key) {
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) {
            return null;
        }
        int c = json.indexOf(':', i + needle.length());
        if (c < 0) {
            return null;
        }
        int p = c + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) {
            p++;
        }
        if (p >= json.length() || json.charAt(p) != '"') {
            return null;
        }
        p++;
        StringBuilder sb = new StringBuilder();
        while (p < json.length()) {
            char ch = json.charAt(p);
            if (ch == '\\' && p + 1 < json.length()) {
                char e = json.charAt(p + 1);
                p += 2;
                switch (e) {
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'b':
                        sb.append('\b');
                        break;
                    case 'f':
                        sb.append('\f');
                        break;
                    case '"':
                        sb.append('"');
                        break;
                    case '\\':
                        sb.append('\\');
                        break;
                    case '/':
                        sb.append('/');
                        break;
                    case 'u':
                        if (p + 3 < json.length()) {
                            try {
                                sb.append((char) Integer.parseInt(json.substring(p, p + 4), 16));
                            } catch (Exception ignored) {
                            }
                            p += 4;
                        }
                        break;
                    default:
                        sb.append(e);
                        break;
                }
                continue;
            }
            if (ch == '"') {
                return sb.toString();
            }
            sb.append(ch);
            p++;
        }
        return sb.toString();
    }

    /** 生成一段静音 WAV（16kHz / 16bit / 单声道）用于自检；负数按 0 处理（A-N06） */
    static byte[] silentWav(int millis) {
        int ms = Math.max(0, millis);
        int dataLen = 16000 * 2 * ms / 1000;
        int total = 44 + dataLen;
        byte[] b = new byte[total];
        writeAscii(b, 0, "RIFF");
        writeLE32(b, 4, total - 8);
        writeAscii(b, 8, "WAVE");
        writeAscii(b, 12, "fmt ");
        writeLE32(b, 16, 16);
        writeLE16(b, 20, 1);
        writeLE16(b, 22, 1);
        writeLE32(b, 24, 16000);
        writeLE32(b, 28, 16000 * 2);
        writeLE16(b, 32, 2);
        writeLE16(b, 34, 16);
        writeAscii(b, 36, "data");
        writeLE32(b, 40, dataLen);
        return b;
    }

    private static void writeAscii(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) {
            b[off + i] = (byte) s.charAt(i);
        }
    }

    private static void writeLE16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void writeLE32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }
}
