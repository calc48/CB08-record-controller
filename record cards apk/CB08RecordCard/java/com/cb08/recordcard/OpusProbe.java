package com.cb08.recordcard;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 录音文件完整性探针：判断从录音卡下载的音频是否「完整、可解码、时长够」。
 *
 * 录音卡只有两种事实格式：
 * 1）裸 Opus：无 Ogg 容器，固定 40 字节/包、每包 20ms；
 * 2）WAV：PCM，按 RIFF chunk 解析 fmt/data。
 *
 * 之所以抽成纯 Java 类：下载完成时要在 Service/UI 线程快速校验，离线 JVM 也要能单测
 * （android.jar 在 JVM 里是桩实现，不能直接测 Android 侧代码）。
 * 本类不 import android.* / org.json，所有入口都不抛异常，失败用 Result.ok=false + note 说明。
 */
public final class OpusProbe {

    /** 实际时长 / 期望时长 低于该比例即判定「太短」 */
    public static final double RATIO_MIN = 0.95;

    /** 录音卡裸 Opus 固定包长（字节） */
    private static final int PACKET = 40;
    /** 每包时长（秒） */
    private static final double PACKET_SEC = 0.02;
    /** 前导垃圾最多容忍的字节数（0..39） */
    private static final int MAX_SKIP = 40;

    private OpusProbe() {
    }

    /** 探针结论。字段全部只读，便于上层直接展示/记录。 */
    public static final class Result {
        /** 是否通过：不截断、时长 > 0、且达到期望时长的 RATIO_MIN */
        public final boolean ok;
        /** 是否截断（WAV data 声明超实际，或裸 Opus 末尾残包不足 40B） */
        public final boolean truncated;
        /** "raw-opus" | "wav" | "unknown" */
        public final String kind;
        /** 参与判断的字节数（文件读取失败时为文件长度） */
        public final long bytes;
        /** 裸 Opus 完整包数（WAV 恒为 0） */
        public final int packets;
        /** 裸 Opus 丢弃的前导垃圾字节数（WAV 恒为 0） */
        public final int skipBytes;
        /** 实测时长（秒） */
        public final double durationSec;
        /** 调用方给的期望时长（秒），&lt;=0 表示不校验 */
        public final double expectedSec;
        /** durationSec / expectedSec；expectedSec&lt;=0 时为 0 */
        public final double ratio;
        /** 人类可读说明（成功时也可带摘要），永不为 null */
        public final String note;

        private Result(boolean ok, boolean truncated, String kind, long bytes, int packets,
                       int skipBytes, double durationSec, double expectedSec, double ratio, String note) {
            this.ok = ok;
            this.truncated = truncated;
            this.kind = kind == null ? "" : kind;
            this.bytes = bytes;
            this.packets = packets;
            this.skipBytes = skipBytes;
            this.durationSec = durationSec;
            this.expectedSec = expectedSec;
            this.ratio = ratio;
            this.note = note == null ? "" : note;
        }
    }

    /* ---------------- 对外入口 ---------------- */

    /** 探针一个本地文件；文件不存在/读取失败/空文件都返回 Result，不抛异常。 */
    public static Result probe(File f, double expectedSec) {
        String expectedProblem = expectedProblem(expectedSec);
        if (expectedProblem != null) {
            return fail("unknown", 0L, expectedSec, expectedProblem);
        }
        try {
            if (f == null) {
                return fail("unknown", 0L, expectedSec, "文件对象为 null，无法探针");
            }
            if (!f.exists()) {
                return fail("unknown", 0L, expectedSec, "文件不存在：" + f.getAbsolutePath());
            }
            if (!f.isFile()) {
                return fail("unknown", 0L, expectedSec, "不是普通文件：" + f.getAbsolutePath());
            }
            long len = f.length();
            if (len <= 0) {
                return fail("unknown", len, expectedSec, "空文件（0 字节）：" + f.getAbsolutePath());
            }
            byte[] data;
            try {
                data = readAll(f);
            } catch (IOException | OutOfMemoryError e) {
                return fail("unknown", len, expectedSec, "读取失败：" + describe(e));
            }
            if (data == null || data.length == 0) {
                return fail("unknown", len, expectedSec, "读取结果为空：" + f.getAbsolutePath());
            }
            return probe(data, expectedSec);
        } catch (Throwable t) {
            return fail("unknown", f == null ? 0L : f.length(), expectedSec, "探针异常：" + describe(t));
        }
    }

    /** 探针一段内存字节；null/空数据同样返回 Result，不抛异常。 */
    public static Result probe(byte[] data, double expectedSec) {
        try {
            String expectedProblem = expectedProblem(expectedSec);
            if (expectedProblem != null) {
                return fail("unknown", data == null ? 0L : data.length, expectedSec, expectedProblem);
            }
            if (data == null) {
                return fail("unknown", 0L, expectedSec, "数据为 null，无法探针");
            }
            if (data.length == 0) {
                return fail("unknown", 0L, expectedSec, "空数据（0 字节），无法探针");
            }
            if (matches(data, 0, "RIFF")) {
                return probeWav(data, expectedSec);
            }
            if (matches(data, 0, "OggS")) {
                return make(false, false, "unknown", data.length, 0, 0, 0.0, expectedSec, 0.0,
                        "Ogg 容器暂不支持探针");
            }
            return probeRawOpus(data, expectedSec);
        } catch (Throwable t) {
            return fail("unknown", data == null ? 0L : data.length, expectedSec, "探针异常：" + describe(t));
        }
    }

    /* ---------------- WAV ---------------- */

    private static Result probeWav(byte[] d, double expectedSec) {
        int n = d.length;
        if (n < 12) {
            return fail("wav", n, expectedSec, "RIFF 头不完整（仅 " + n + " 字节，至少需 12 字节）");
        }
        if (!matches(d, 8, "WAVE")) {
            return fail("wav", n, expectedSec, "RIFF 头缺少 WAVE 标识（不是标准 WAV）");
        }

        boolean hasFmt = false;
        boolean hasData = false;
        int audioFormat = 0;
        int channels = 0;
        int bits = 0;
        long sampleRate = 0L;
        long dataSize = 0L;
        long dataStart = -1L;

        long off = 12L;
        while (off + 8 <= n) {
            int p = (int) off;
            String id = new String(d, p, 4, StandardCharsets.US_ASCII);
            long size = le32u(d, p + 4);
            long body = off + 8L;
            if ("fmt ".equals(id)) {
                if (size >= 16 && body + 16 <= n) {
                    audioFormat = le16(d, (int) body);
                    channels = le16(d, (int) body + 2);
                    sampleRate = le32u(d, (int) body + 4);
                    bits = le16(d, (int) body + 14);
                    hasFmt = true;
                } else {
                    hasFmt = false; // fmt 块存在但长度不够，视为缺失
                }
            } else if ("data".equals(id) && dataStart < 0) {
                dataSize = size;
                dataStart = body;
                hasData = true;
            }
            long next = body + size + (size & 1L); // RIFF 块按偶数字节对齐
            if (next <= off) {
                break; // 0 长度块/溢出保护，避免死循环
            }
            off = next;
            if (off + 8 > n) {
                break;
            }
        }

        if (!hasFmt) {
            return fail("wav", n, expectedSec,
                    hasData ? "WAV 缺少有效 fmt 块（无法解析采样参数）" : "WAV 缺少 fmt 与 data 块");
        }
        if (!hasData) {
            return fail("wav", n, expectedSec, "WAV 缺少 data 块");
        }
        if (audioFormat == 0) {
            return fail("wav", n, expectedSec, "WAV fmt 的 audioFormat 为 0（非法）");
        }
        if (channels <= 0 || sampleRate <= 0 || bits <= 0) {
            return fail("wav", n, expectedSec, "WAV fmt 参数非法（channels=" + channels
                    + ", sampleRate=" + sampleRate + ", bits=" + bits + "）");
        }
        int bytesPerSample = bits / 8;
        if (bytesPerSample <= 0) {
            return fail("wav", n, expectedSec, "WAV 位深非法（bits=" + bits + "）");
        }
        long bytesPerSec = sampleRate * channels * bytesPerSample;
        if (bytesPerSec <= 0) {
            return fail("wav", n, expectedSec, "WAV 每秒字节数非法（采样率/声道/位深组合溢出）");
        }

        long avail = n - dataStart;
        if (avail < 0) {
            avail = 0;
        }
        boolean truncated = dataSize > avail;
        long actual = truncated ? avail : dataSize;
        double duration = actual / (double) bytesPerSec;
        double ratio = expectedSec > 0 ? duration / expectedSec : 0.0;
        boolean ok = !truncated && duration > 0
                && (expectedSec <= 0 || ratio >= RATIO_MIN);

        String note;
        if (truncated) {
            note = "WAV data 块声明 " + dataSize + " 字节，实际仅剩 " + avail + " 字节（截断）";
        } else if (!ok && duration <= 0) {
            note = "WAV data 块为空，无有效音频数据";
        } else if (!ok) {
            note = "WAV 时长 " + fmt(duration) + "s 低于期望 " + fmt(expectedSec) + "s 的 95%";
        } else {
            note = "WAV PCM " + sampleRate + "Hz/" + bits + "bit/" + channels + "ch，时长 "
                    + fmt(duration) + "s";
        }
        return make(ok, truncated, "wav", n, 0, 0, duration, expectedSec, ratio, note);
    }

    /* ---------------- 裸 Opus ---------------- */

    private static Result probeRawOpus(byte[] d, double expectedSec) {
        int n = d.length;

        // 录音卡可能带少量前导垃圾：在 0..39 内找首个「对齐点」，
        // 抽样 offset / offset+40 / offset+80 的首字节是否都像合法 TOC。
        int skip = -1;
        int last = Math.min(MAX_SKIP - 1, n - 1);
        for (int o = 0; o <= last; o++) {
            boolean aligned = true;
            for (int k = 0; k < 3; k++) {
                int idx = o + k * PACKET;
                if (idx >= n) {
                    break; // 越界样本跳过，不参与判定
                }
                if (!tocValid(d[idx])) {
                    aligned = false;
                    break;
                }
            }
            if (aligned) {
                skip = o;
                break;
            }
        }
        boolean hasAlign = skip >= 0;
        if (!hasAlign) {
            skip = 0;
        }

        int body = n - skip;
        int packets = body / PACKET;
        int rest = body % PACKET;
        boolean truncated = rest != 0;
        double duration = packets * PACKET_SEC;
        double ratio = expectedSec > 0 ? duration / expectedSec : 0.0;
        boolean ok = hasAlign && !truncated && duration > 0
                && (expectedSec <= 0 || ratio >= RATIO_MIN);

        String note;
        if (!hasAlign) {
            note = "未找到 Opus 包对齐点（前 40 字节均不符合 TOC 规则）";
        } else if (packets == 0) {
            note = "不足一个 40 字节 Opus 包（有效数据 " + body + " 字节）";
        } else if (truncated) {
            note = "末尾 " + rest + " 字节不足 40 字节（截断），有效 " + packets + " 包";
        } else if (!ok) {
            note = "时长 " + fmt(duration) + "s 低于期望 " + fmt(expectedSec) + "s 的 95%";
        } else {
            note = "裸 Opus " + packets + " 包（" + fmt(duration) + "s"
                    + (skip > 0 ? "，跳过前导 " + skip + " 字节" : "") + "）";
        }
        return make(ok, truncated, "raw-opus", n, packets, skip, duration, expectedSec, ratio, note);
    }

    /**
     * 单个包首字节是否像 Opus TOC：
     * 低 2 位是帧数编码（3 为保留值，非法）；高 5 位是 config（0..31，天然成立）。
     */
    private static boolean tocValid(byte b) {
        int v = b & 0xFF;
        if ((v & 0x03) == 3) {
            return false;
        }
        return (v >> 3) <= 31;
    }

    /* ---------------- 工具 ---------------- */

    private static Result make(boolean ok, boolean truncated, String kind, long bytes, int packets,
                               int skipBytes, double durationSec, double expectedSec, double ratio,
                               String note) {
        return new Result(ok, truncated, kind, bytes, packets, skipBytes, durationSec, expectedSec,
                ratio, note);
    }

    private static Result fail(String kind, long bytes, double expectedSec, String note) {
        return new Result(false, false, kind, bytes, 0, 0, 0.0, expectedSec, 0.0, note);
    }

    /** 参数问题返回说明，正常返回 null。 */
    private static String expectedProblem(double expectedSec) {
        if (Double.isNaN(expectedSec) || Double.isInfinite(expectedSec)) {
            return "期望时长不是有限数值（" + expectedSec + "），参数非法";
        }
        if (expectedSec < 0) {
            return "期望时长为负（" + fmt(expectedSec) + "s），参数非法";
        }
        return null;
    }

    private static byte[] readAll(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(
                    (int) Math.min(f.length(), 1 << 20));
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) {
                bos.write(buf, 0, r);
            }
            return bos.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignore) {
                // 关闭失败不影响已读数据
            }
        }
    }

    private static boolean matches(byte[] d, int off, String tag) {
        if (d == null || off < 0 || off + tag.length() > d.length) {
            return false;
        }
        for (int i = 0; i < tag.length(); i++) {
            if ((d[off + i] & 0xFF) != tag.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static long le32u(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%.2f", v);
    }

    private static String describe(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null || m.length() == 0 ? "" : "：" + m);
    }
}
