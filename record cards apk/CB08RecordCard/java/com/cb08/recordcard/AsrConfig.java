package com.cb08.recordcard;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * 语音转文字（ASR）服务的配置。
 *
 * 采用「OpenAI 兼容」的转写接口约定（multipart/form-data 上传音频，
 * 响应 JSON 里取 text 字段），这样 OpenAI / Groq / 硅基流动 / 本地 faster-whisper
 * 等一批服务都能直接复用同一套代码，用户只需填 URL、Key、模型名。
 *
 * API Key 用 AndroidKeyStore 里的 AES/GCM 密钥加密后存入私有 SharedPreferences
 * （A-S02）；加密不可用时回退为 "plain:" 前缀的明文并记日志，保证功能不中断。
 */
public class AsrConfig {

    private static final String PREF = "asr_config";
    private static final String K_URL = "url";
    private static final String K_KEY_ENC = "api_key_enc";
    /** 旧版本明文存放的键，读取时迁移后删除 */
    private static final String K_KEY_LEGACY = "api_key";
    private static final String K_MODEL = "model";
    private static final String K_LANG = "language";

    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "cb08_asr_api_key";
    private static final String ENC_PREFIX = "enc1:";
    private static final String PLAIN_PREFIX = "plain:";

    public static final String DEFAULT_URL = "https://api.openai.com/v1/audio/transcriptions";
    public static final String DEFAULT_MODEL = "whisper-1";

    public String url = DEFAULT_URL;
    public String apiKey = "";
    public String model = DEFAULT_MODEL;
    public String language = "zh";

    /* ---------------- 存取 ---------------- */

    public static AsrConfig load(Context ctx) {
        AsrConfig c = new AsrConfig();
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            c.url = sp.getString(K_URL, DEFAULT_URL);
            c.apiKey = decryptKey(sp.getString(K_KEY_ENC, null));
            if (c.apiKey.length() == 0) {
                // 旧版本明文迁移
                String legacy = sp.getString(K_KEY_LEGACY, null);
                if (legacy != null && legacy.length() > 0) {
                    c.apiKey = legacy;
                    sp.edit().putString(K_KEY_ENC, encryptKey(legacy)).remove(K_KEY_LEGACY).apply();
                }
            }
            c.model = sp.getString(K_MODEL, DEFAULT_MODEL);
            c.language = sp.getString(K_LANG, "zh");
        } catch (Exception ignored) {
        }
        return c;
    }

    public void save(Context ctx) {
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                    .putString(K_URL, url)
                    .putString(K_KEY_ENC, encryptKey(apiKey))
                    .remove(K_KEY_LEGACY)
                    .putString(K_MODEL, model)
                    .putString(K_LANG, language)
                    .apply();
        } catch (Exception ignored) {
        }
    }

    /* ---------------- API Key 加密（AndroidKeyStore） ---------------- */

    private static javax.crypto.SecretKey keystoreKey() throws Exception {
        java.security.KeyStore ks = java.security.KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        java.security.KeyStore.Entry e = ks.getEntry(KEY_ALIAS, null);
        if (e instanceof java.security.KeyStore.SecretKeyEntry) {
            return ((java.security.KeyStore.SecretKeyEntry) e).getSecretKey();
        }
        javax.crypto.KeyGenerator kg = javax.crypto.KeyGenerator.getInstance("AES", KEYSTORE);
        kg.init(new android.security.keystore.KeyGenParameterSpec.Builder(KEY_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                        | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    /** 加密后返回 enc1:base64(ivLen|iv|cipher)；失败时回退 plain: 前缀明文 */
    static String encryptKey(String plain) {
        if (plain == null || plain.length() == 0) {
            return "";
        }
        try {
            javax.crypto.SecretKey key = keystoreKey();
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, key);
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(plain.getBytes("UTF-8"));
            byte[] out = new byte[1 + iv.length + ct.length];
            out[0] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
            return ENC_PREFIX + android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            android.util.Log.w("CB08", "API Key 加密不可用，回退为明文存储：" + t);
            return PLAIN_PREFIX + plain;
        }
    }

    static String decryptKey(String stored) {
        if (stored == null || stored.length() == 0) {
            return "";
        }
        if (stored.startsWith(PLAIN_PREFIX)) {
            return stored.substring(PLAIN_PREFIX.length());
        }
        if (!stored.startsWith(ENC_PREFIX)) {
            return stored; // 更早版本的裸明文
        }
        try {
            byte[] all = android.util.Base64.decode(stored.substring(ENC_PREFIX.length()),
                    android.util.Base64.NO_WRAP);
            int ivLen = all[0] & 0xFF;
            byte[] iv = new byte[ivLen];
            byte[] ct = new byte[all.length - 1 - ivLen];
            System.arraycopy(all, 1, iv, 0, ivLen);
            System.arraycopy(all, 1 + ivLen, ct, 0, ct.length);
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, keystoreKey(),
                    new javax.crypto.spec.GCMParameterSpec(128, iv));
            return new String(c.doFinal(ct), "UTF-8");
        } catch (Throwable t) {
            android.util.Log.w("CB08", "API Key 解密失败（已忽略）：" + t);
            return "";
        }
    }

    /* ---------------- 校验 ---------------- */

    /** 配置是否足够发起请求（Key 允许留空，供本地无鉴权的服务使用） */
    public boolean isUsable() {
        return url != null && url.trim().length() > 0
                && model != null && model.trim().length() > 0;
    }

    /** 是否为明文 http（不含是否公网，公网明文由 validate 拒绝） */
    public boolean isInsecure() {
        String u = url == null ? "" : url.trim().toLowerCase(Locale.US);
        return u.startsWith("http://");
    }

    /**
     * 校验并返回中文错误信息；通过返回 null。
     * 公网地址强制 HTTPS —— 否则 API Key 与录音在明文 HTTP 下可被同网段嗅探（A-S02）。
     */
    public static String validate(String raw) {
        String n = normalizeUrl(raw);
        if (n.length() == 0) {
            return "服务地址格式不正确。示例：https://api.openai.com/v1/audio/transcriptions";
        }
        if (n.startsWith("http://")) {
            String host = hostOf(n.substring("http://".length()));
            if (!isLocalTarget(host)) {
                return "公网地址必须使用 HTTPS。当前为 http，API Key 与录音会被明文传输。";
            }
        }
        return null;
    }

    /* ---------------- URL 规范化 ---------------- */

    private static final String[] REJECT_SCHEMES = {
            "ftp", "file", "data", "ws", "wss", "mailto", "content", "javascript", "blob"
    };

    /**
     * 规范化服务地址，容忍常见的粘贴/输入法问题：
     * · 中间夹带的空格（输入法、从文档复制时常见）
     * · 协议名大小写（HTTP:// / Https://）、少写一个斜杠（http:/host）
     * · 只填域名 / IP:端口 → 自动补协议（本地默认 http）与端点路径
     * · 填的是 base URL（…/v1、…/v1/、…/openai/v1）→ 自动补 /audio/transcriptions（A-S01）
     * · 非 http(s) 协议、host/端口非法 → 返回空串（A-N01/A-N02）
     */
    public static String normalizeUrl(String raw) {
        String u = raw == null ? "" : raw.trim();
        if (u.length() == 0) {
            return "";
        }
        // URL 里不可能出现空白字符，直接去掉（"HTTP: / / 1.2.3.4" → "HTTP://1.2.3.4"）
        u = u.replaceAll("\\s+", "");
        String lower = u.toLowerCase(Locale.US);

        for (String bad : REJECT_SCHEMES) {
            if (lower.startsWith(bad + ":")) {
                return ""; // ftp:// file:// 等不支持
            }
        }

        String scheme;
        String rest;
        int sep = lower.indexOf("://");
        if (sep > 0) {
            scheme = lower.substring(0, sep);
            rest = u.substring(sep + 3);
        } else if (lower.startsWith("http:/")) {
            scheme = "http";
            rest = u.substring("http:/".length()).replaceFirst("^/+", "");
        } else if (lower.startsWith("https:/")) {
            scheme = "https";
            rest = u.substring("https:/".length()).replaceFirst("^/+", "");
        } else {
            scheme = null;
            rest = u;
        }
        if (scheme != null && !scheme.equals("http") && !scheme.equals("https")) {
            return "";
        }
        if (rest.contains("://") || rest.length() == 0) {
            return "";
        }
        if (scheme == null) {
            scheme = isLocalTarget(hostOf(rest)) ? "http" : "https";
        }

        java.net.URI uri;
        try {
            uri = new java.net.URI(scheme + "://" + rest);
        } catch (Exception e) {
            return "";
        }
        String host = uri.getHost();
        if (host == null || host.length() == 0) {
            return "";
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            return "";
        }

        String path = uri.getPath() == null ? "" : uri.getPath();
        String p = path.replaceAll("/+$", "");
        if (p.length() == 0) {
            p = "/v1/audio/transcriptions";
        } else if (p.endsWith("/v1")) {
            // 用户填的是 OpenAI 兼容服务的 base URL（…/v1、…/openai/v1）
            p = p + "/audio/transcriptions";
        }

        String authority = uri.getRawAuthority() != null ? uri.getRawAuthority() : uri.getAuthority();
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(authority).append(p);
        if (uri.getRawQuery() != null) {
            sb.append('?').append(uri.getRawQuery());
        }
        return sb.toString();
    }

    /** 从 "host:port/path" 中取出 host（保留 IPv6 的方括号） */
    private static String hostOf(String s) {
        String t = s;
        int slash = t.indexOf('/');
        if (slash >= 0) {
            t = t.substring(0, slash);
        }
        if (t.startsWith("[")) {
            int end = t.indexOf(']');
            return end > 0 ? t.substring(0, end + 1) : t;
        }
        int colon = t.lastIndexOf(':');
        if (colon > 0) {
            t = t.substring(0, colon);
        }
        return t;
    }

    /**
     * 是否本机/局域网地址（这类自建服务通常没有证书，默认走 http）。
     * 严格校验 IPv4 四段数字，避免 "127.0.0.1.evil.com" 被前缀匹配误判（A-N03）；
     * 同时识别 IPv6 回环与 ULA（A-N04）。
     */
    static boolean isLocalTarget(String u) {
        if (u == null) {
            return false;
        }
        String h = u.trim().toLowerCase(Locale.US);
        // 允许传入 "host:port/path" 形式（测试与调用方都可能这样传）
        int slash = h.indexOf('/');
        if (slash >= 0) {
            h = h.substring(0, slash);
        }
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            if (end > 0) {
                h = h.substring(1, end);
            }
        } else {
            int colon = h.lastIndexOf(':');
            if (colon > 0) {
                h = h.substring(0, colon);
            }
        }
        if (h.length() == 0) {
            return false;
        }
        if (h.equals("localhost") || h.endsWith(".localhost") || h.endsWith(".local")) {
            return true;
        }
        if (h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")) {
            return true;
        }
        if (h.contains(":")) {
            // fc00::/7（唯一本地地址）
            return h.startsWith("fc") || h.startsWith("fd");
        }
        String[] p = h.split("\\.");
        if (p.length != 4) {
            return false; // 域名一律不参与本地判定
        }
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) {
            if (p[i].length() == 0 || p[i].length() > 3) {
                return false;
            }
            for (int k = 0; k < p[i].length(); k++) {
                if (p[i].charAt(k) < '0' || p[i].charAt(k) > '9') {
                    return false;
                }
            }
            n[i] = Integer.parseInt(p[i]);
            if (n[i] > 255) {
                return false;
            }
        }
        int a = n[0];
        int b = n[1];
        return a == 127 || a == 10
                || (a == 192 && b == 168)
                || (a == 172 && b >= 16 && b <= 31)
                || (a == 169 && b == 254);
    }
}
