package com.cb08.recordcard;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 「局域网本地转写服务」的地址推导、探活与同网段扫描。
 *
 * 本地服务契约（与桌面端 local-asr 一致）：
 *   POST http://&lt;PC-IP&gt;:18080/v1/audio/transcriptions   multipart file → {"text": "..."}
 *   GET  http://&lt;PC-IP&gt;:18080/health                     → {"status":"ok","engine":...}
 *
 * 本类只做纯字符串/JSON 推导与 HTTP 探活，方便离线单测；真正的 UI 在 AsrPage。
 */
public final class LocalService {

    public static final int DEFAULT_PORT = 18080;
    /** 本地服务通常不看模型名，但 OpenAI 兼容接口要求必须带一个 */
    public static final String DEFAULT_MODEL = "whisper-1";

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_RESPONSE = 65536;
    private static final int SCAN_THREADS = 40;

    private LocalService() {
    }

    /* ---------------- 地址推导 ---------------- */

    /**
     * 规范化用户填的主机：容忍 `http://`、尾斜杠、路径、`:18080`、前后空格。
     * 非法（空/含空格/非法字符）返回空串。
     */
    public static String normalizeHost(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() == 0) {
            return "";
        }
        String lower = s.toLowerCase(Locale.US);
        if (lower.startsWith("http://")) {
            s = s.substring(7);
        } else if (lower.startsWith("https://")) {
            s = s.substring(8);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        if (s.length() == 0) {
            return "";
        }
        String host;
        String port = "";
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end < 0) {
                return "";
            }
            host = s.substring(0, end + 1);
            if (end + 1 < s.length() && s.charAt(end + 1) == ':') {
                port = s.substring(end + 2);
            }
        } else {
            int colon = s.lastIndexOf(':');
            if (colon > 0) {
                host = s.substring(0, colon);
                port = s.substring(colon + 1);
            } else {
                host = s;
            }
        }
        if (!isValidPort(port)) {
            return "";
        }
        // 主机字符白名单：字母数字 . - _ : [ ]（不接受空格/中文/斜杠等）
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_'
                    || c == ':' || c == '[' || c == ']';
            if (!ok) {
                return "";
            }
        }
        return host;
    }

    private static boolean isValidPort(String port) {
        if (port == null || port.length() == 0) {
            return true; // 允许省略
        }
        if (port.length() > 5) {
            return false;
        }
        for (int i = 0; i < port.length(); i++) {
            if (port.charAt(i) < '0' || port.charAt(i) > '9') {
                return false;
            }
        }
        int p = Integer.parseInt(port);
        return p >= 1 && p <= 65535;
    }

    /** 从用户输入里取端口：`host:18080` → 18080；没有则用默认端口 */
    public static int portOf(String raw) {
        String s = raw == null ? "" : raw.trim();
        String lower = s.toLowerCase(Locale.US);
        if (lower.startsWith("http://")) {
            s = s.substring(7);
        } else if (lower.startsWith("https://")) {
            s = s.substring(8);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end > 0 && end + 1 < s.length() && s.charAt(end + 1) == ':') {
                String p = s.substring(end + 2);
                return isValidPort(p) && p.length() > 0 ? Integer.parseInt(p) : DEFAULT_PORT;
            }
            return DEFAULT_PORT;
        }
        int colon = s.lastIndexOf(':');
        if (colon > 0) {
            String p = s.substring(colon + 1);
            if (isValidPort(p) && p.length() > 0) {
                return Integer.parseInt(p);
            }
        }
        return DEFAULT_PORT;
    }

    /** 由主机（可带端口）生成转写端点 */
    public static String transcriptionUrl(String hostRaw, int port) {
        String host = normalizeHost(hostRaw);
        if (host.length() == 0) {
            return "";
        }
        int p = port > 0 ? port : portOf(hostRaw);
        return "http://" + host + ":" + p + "/v1/audio/transcriptions";
    }

    /** 由任意地址（转写 URL / base URL / host[:port]）推导 /health 地址 */
    public static String healthUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() == 0) {
            return "";
        }
        String host = normalizeHost(s);
        if (host.length() == 0) {
            return "";
        }
        int port = portOf(s);
        return "http://" + host + ":" + port + "/health";
    }

    /* ---------------- /health 解析 ---------------- */

    public static final class Info {
        public boolean online;
        public String engine = "";
        public String model = "";
        public String version = "";
        public String status = "";
        public String raw = "";

        /** 给界面/提示用的一行中文描述 */
        public String describe() {
            if (!online) {
                return status.length() > 0 ? status : "离线";
            }
            StringBuilder sb = new StringBuilder("在线");
            if (engine.length() > 0) {
                sb.append(" · 引擎 ").append(engine);
            }
            if (model.length() > 0) {
                sb.append(" · 模型 ").append(model);
            }
            if (version.length() > 0) {
                sb.append(" · 版本 ").append(version);
            }
            if (status.length() > 0 && !"ok".equalsIgnoreCase(status)
                    && !"healthy".equalsIgnoreCase(status)) {
                sb.append(" · 状态 ").append(status);
            }
            return sb.toString();
        }
    }

    /** 解析 /health 响应；解析失败也返回 online=true + 原始文本（说明服务在，只是格式不认识） */
    public static Info parseHealth(String body) {
        Info info = new Info();
        info.raw = body == null ? "" : body.trim();
        String s = info.raw;
        if (s.length() == 0) {
            info.online = false;
            info.status = "服务无响应内容";
            return info;
        }
        info.online = true;
        Object root = null;
        if (s.startsWith("{")) {
            try {
                root = AsrClient.MiniJson.parse(s);
            } catch (Throwable ignored) {
                root = null;
            }
        }
        if (root instanceof java.util.Map) {
            java.util.Map<?, ?> m = (java.util.Map<?, ?>) root;
            info.engine = firstString(m, "engine", "backend", "provider", "service");
            info.model = firstString(m, "model", "asr_model", "default_model");
            info.version = firstString(m, "version", "ver", "app_version");
            info.status = firstString(m, "status", "state", "health");
            Object ok = m.get("ok");
            if (ok instanceof Boolean && Boolean.FALSE.equals(ok)) {
                info.online = false;
            }
            if (info.status.length() == 0 && info.online) {
                info.status = "ok";
            }
            return info;
        }
        // 非 JSON：多半是 "OK" 之类的健康检查文本
        info.status = s.length() > 60 ? s.substring(0, 60) + "…" : s;
        return info;
    }

    private static String firstString(java.util.Map<?, ?> m, String... keys) {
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

    /* ---------------- 探活 / 扫描 ---------------- */

    /** GET /health，返回响应体；非 2xx 抛 IOException（带可操作提示） */
    public static String probe(String healthUrl, int connectTimeoutMs, int readTimeoutMs) throws java.io.IOException {
        String url = healthUrl(healthUrl);
        if (url.length() == 0) {
            throw new java.io.IOException("服务地址格式不正确，请填 IP 或 IP:端口");
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(connectTimeoutMs);
            c.setReadTimeout(readTimeoutMs);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "CB08RecordCard/1.2 (Android)");
            int code = c.getResponseCode();
            InputStream in = null;
            try {
                in = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
                String body = readAll(in);
                if (code < 200 || code >= 300) {
                    throw new java.io.IOException("HTTP " + code + "：该地址不是本地转写服务的 /health，"
                            + "请确认 PC 端服务已启动并监听 " + DEFAULT_PORT + " 端口");
                }
                return body;
            } finally {
                Down.closeQuietly(in);
            }
        } catch (java.net.SocketTimeoutException e) {
            throw new java.io.IOException("连接超时：请确认手机与电脑在同一 Wi-Fi，且服务已启动");
        } catch (java.net.ConnectException e) {
            throw new java.io.IOException("无法连接：请确认 PC 端服务已启动、端口 " + DEFAULT_PORT + " 未被防火墙拦截");
        } catch (java.net.UnknownHostException e) {
            throw new java.io.IOException("无法解析地址，请检查 IP 是否正确");
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readAll(InputStream in) throws java.io.IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = in.read(buf)) > 0) {
            bos.write(buf, 0, r);
            if (bos.size() > MAX_RESPONSE) {
                break;
            }
        }
        return new String(bos.toByteArray(), UTF8);
    }

    /** 本机在 Wi-Fi 上的 IPv4（优先 192.168/10/172.16-31），取不到返回空串 */
    public static String localIpv4() {
        try {
            List<NetworkInterface> nics = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nic : nics) {
                if (nic.isLoopback() || !nic.isUp()) {
                    continue;
                }
                for (java.net.InetAddress a : Collections.list(nic.getInetAddresses())) {
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        if (ip != null && ip.length() > 0 && !ip.startsWith("169.254.")) {
                            return ip;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 由本机 IPv4 推导同网段候选主机（/24，去掉自己与 .0/.255） */
    public static List<String> candidateHosts(String localIpv4, boolean includeSelf) {
        List<String> out = new ArrayList<>();
        if (localIpv4 == null) {
            return out;
        }
        String ip = localIpv4.trim();
        String[] p = ip.split("\\.");
        if (p.length != 4) {
            return out;
        }
        for (String x : p) {
            if (x.length() == 0 || x.length() > 3) {
                return out;
            }
            for (int i = 0; i < x.length(); i++) {
                if (x.charAt(i) < '0' || x.charAt(i) > '9') {
                    return out;
                }
            }
        }
        String prefix = p[0] + "." + p[1] + "." + p[2] + ".";
        for (int i = 1; i <= 254; i++) {
            String candidate = prefix + i;
            if (!includeSelf && candidate.equals(ip)) {
                continue;
            }
            out.add(candidate);
        }
        return out;
    }

    /**
     * 扫描同网段 18080 端口的本地服务（阻塞，需在后台线程调用）。
     * 返回在线的 host 列表（可能为空）。
     */
    public static List<String> scanLan(String localIpv4, int port, int connectTimeoutMs,
                                       final List<String> found) {
        final List<String> result = found == null ? new ArrayList<String>() : found;
        List<String> candidates = candidateHosts(localIpv4, false);
        if (candidates.isEmpty()) {
            return result;
        }
        final int p = port > 0 ? port : DEFAULT_PORT;
        final Object lock = new Object();
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(SCAN_THREADS);
        try {
            for (final String host : candidates) {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        String url = "http://" + host + ":" + p + "/health";
                        try {
                            String body = probe(url, connectTimeoutMs, 1200);
                            if (body != null) {
                                synchronized (lock) {
                                    if (!result.contains(host)) {
                                        result.add(host);
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        } finally {
            pool.shutdown();
            try {
                pool.awaitTermination(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return result;
    }
}
