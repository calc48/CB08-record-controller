package com.cb08.recordcard;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 上传转写前的「人声门禁」：识别疑似空录音 / 纯静音，避免把无声文件送去计费转写。
 *
 * 只分析 PCM WAV（16bit）：按 20ms 帧算 RMS(dBFS)，与 {@link #SILENCE_DB} 比较得到有声帧占比。
 * 非 WAV、非 16bit、解析失败时一律「不阻断」：readable=false / isWav=false 且 suspicious=false，
 * reason 说明跳过原因。
 *
 * 纯 Java 实现（不 import android.* / org.json），离线 JVM 可单测；所有入口绝不抛异常。
 */
public final class AudioGate {

    /** 20ms 帧 RMS 阈值（dBFS）：高于它算「有声帧」 */
    public static final double SILENCE_DB = -45.0;
    /** 短于该时长视为疑似空录音 */
    public static final double MIN_DURATION_SEC = 1.0;
    /** 有声帧占比低于该值视为疑似静音 */
    public static final double MIN_VOICED_RATIO = 0.01;

    /** dBFS 下限，避免 -Infinity / NaN 进入 UI */
    private static final double FLOOR_DB = -120.0;
    /** 帧长（毫秒） */
    private static final int FRAME_MS = 20;
    /** 16bit PCM 满量程 */
    private static final double FULL_SCALE = 32768.0;

    private AudioGate() {
    }

    /** 门禁结论。readable/isWav 为 false 时 suspicious 必为 false（不阻断正常流程）。 */
    public static final class Result {
        /** 是否成功读到并分析了音频数据 */
        public final boolean readable;
        /** 是否为可识别的 WAV 容器 */
        public final boolean isWav;
        /** 是否疑似空录音/静音（仅在 readable && isWav 时才可能为 true） */
        public final boolean suspicious;
        /** 实测时长（秒） */
        public final double durationSec;
        /** 峰值 dBFS */
        public final double peakDb;
        /** 整体 RMS dBFS */
        public final double rmsDb;
        /** 有声帧占比 0..1 */
        public final double voicedRatio;
        /** 中文短句说明，永不为 null */
        public final String reason;

        private Result(boolean readable, boolean isWav, boolean suspicious, double durationSec,
                       double peakDb, double rmsDb, double voicedRatio, String reason) {
            this.readable = readable;
            this.isWav = isWav;
            this.suspicious = suspicious;
            this.durationSec = durationSec;
            this.peakDb = peakDb;
            this.rmsDb = rmsDb;
            this.voicedRatio = voicedRatio;
            this.reason = reason == null ? "" : reason;
        }
    }

    /* ---------------- 对外入口 ---------------- */

    /** 分析一个本地文件；不存在/读取失败/空文件都返回 Result，不抛异常。 */
    public static Result analyze(File f) {
        try {
            if (f == null) {
                return skip(false, "文件对象为 null（跳过人声检测）");
            }
            if (!f.exists()) {
                return skip(false, "文件不存在：" + f.getAbsolutePath() + "（跳过人声检测）");
            }
            if (!f.isFile()) {
                return skip(false, "不是普通文件：" + f.getAbsolutePath() + "（跳过人声检测）");
            }
            if (f.length() <= 0) {
                return skip(false, "空文件（0 字节，跳过人声检测）");
            }
            byte[] data;
            try {
                data = readAll(f);
            } catch (IOException | OutOfMemoryError e) {
                return skip(false, "读取失败：" + describe(e) + "（跳过人声检测）");
            }
            if (data == null || data.length == 0) {
                return skip(false, "读取结果为空：" + f.getAbsolutePath() + "（跳过人声检测）");
            }
            return analyze(data);
        } catch (Throwable t) {
            return skip(false, "分析异常：" + describe(t) + "（跳过人声检测）");
        }
    }

    /** 分析 WAV 字节；null/空/非 WAV 都返回 Result，不抛异常。 */
    public static Result analyze(byte[] wav) {
        try {
            if (wav == null) {
                return skip(false, "数据为 null（跳过人声检测）");
            }
            if (wav.length == 0) {
                return skip(false, "数据为空（0 字节，跳过人声检测）");
            }
            if (!matches(wav, 0, "RIFF")) {
                return skip(false, "非 WAV 数据（缺少 RIFF 头，跳过人声检测）");
            }
            if (wav.length < 12 || !matches(wav, 8, "WAVE")) {
                return skip(false, "RIFF 头不完整 / 缺少 WAVE 标识（跳过人声检测）");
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
            while (off + 8 <= wav.length) {
                int p = (int) off;
                String id = new String(wav, p, 4, StandardCharsets.US_ASCII);
                long size = le32u(wav, p + 4);
                long body = off + 8L;
                if ("fmt ".equals(id)) {
                    if (size >= 16 && body + 16 <= wav.length) {
                        audioFormat = le16(wav, (int) body);
                        channels = le16(wav, (int) body + 2);
                        sampleRate = le32u(wav, (int) body + 4);
                        bits = le16(wav, (int) body + 14);
                        hasFmt = true;
                    } else {
                        hasFmt = false;
                    }
                } else if ("data".equals(id) && dataStart < 0) {
                    dataSize = size;
                    dataStart = body;
                    hasData = true;
                }
                long next = body + size + (size & 1L);
                if (next <= off) {
                    break;
                }
                off = next;
                if (off + 8 > wav.length) {
                    break;
                }
            }

            if (!hasFmt) {
                return skip(true, "WAV 缺少有效 fmt 块，无法解析采样参数（跳过人声检测）");
            }
            if (!hasData) {
                return skip(true, "WAV 缺少 data 块（跳过人声检测）");
            }
            if (audioFormat != 1) {
                return skip(true, "WAV 非 PCM（audioFormat=" + audioFormat + "，跳过人声检测）");
            }
            if (bits != 16) {
                return skip(true, "WAV 位深 " + bits + "bit，仅支持 16bit PCM（跳过人声检测）");
            }
            if (channels <= 0 || sampleRate <= 0) {
                return skip(true, "WAV fmt 参数非法（channels=" + channels
                        + ", sampleRate=" + sampleRate + "，跳过人声检测）");
            }

            long avail = wav.length - dataStart;
            if (avail <= 0) {
                return skip(true, "WAV data 块为空（跳过人声检测）");
            }
            boolean truncated = dataSize > avail;
            // 声明的 dataSize 才是音频长度；avail 多出来的可能是 RIFF 补齐字节
            long actual = truncated ? avail : dataSize;
            int dataOffset = (int) dataStart;
            int usable = (int) Math.min(actual, Integer.MAX_VALUE);
            int blockAlign = 2 * channels;
            int totalSamples = usable / blockAlign;
            if (totalSamples <= 0) {
                return skip(true, "WAV data 块不足一个采样（跳过人声检测）");
            }

            double duration = totalSamples / (double) sampleRate;
            int frameSamples = (int) Math.min(Math.max(1L, sampleRate / (1000L / FRAME_MS)),
                    (long) totalSamples);
            int totalFrames = totalSamples / frameSamples;

            long voicedFrames = 0L;
            for (int f = 0; f < totalFrames; f++) {
                int start = f * frameSamples;
                int end = start + frameSamples;
                double sum = 0.0;
                for (int s = start; s < end; s++) {
                    int base = dataOffset + s * blockAlign;
                    for (int c = 0; c < channels; c++) {
                        int v = sample16(wav, base + c * 2);
                        sum += (double) v * (double) v;
                    }
                }
                double frameRms = Math.sqrt(sum / (frameSamples * (double) channels));
                if (db(frameRms) > SILENCE_DB) {
                    voicedFrames++;
                }
            }
            double voicedRatio = totalFrames > 0 ? voicedFrames / (double) totalFrames : 0.0;

            double sumAll = 0.0;
            int peak = 0;
            for (int s = 0; s < totalSamples; s++) {
                int base = dataOffset + s * blockAlign;
                for (int c = 0; c < channels; c++) {
                    int v = sample16(wav, base + c * 2);
                    sumAll += (double) v * (double) v;
                    int a = Math.abs(v);
                    if (a > peak) {
                        peak = a;
                    }
                }
            }
            double rmsAll = Math.sqrt(sumAll / (totalSamples * (double) channels));
            double rmsDb = db(rmsAll);
            double peakDb = db(peak);

            boolean suspicious = duration < MIN_DURATION_SEC || voicedRatio < MIN_VOICED_RATIO;
            String reason;
            if (suspicious) {
                if (duration < MIN_DURATION_SEC) {
                    reason = "时长 " + sec(duration) + "s 过短";
                } else {
                    reason = "几乎没有检测到人声（" + percent(voicedRatio) + "）";
                }
            } else {
                reason = "正常：时长 " + sec(duration) + "s，有声帧占比 " + percent(voicedRatio);
            }
            if (truncated) {
                reason += "（WAV data 块被截断：声明 " + dataSize + " 字节，实际 " + avail
                        + " 字节，已按实际分析）";
            }
            return new Result(true, true, suspicious, duration, peakDb, rmsDb, voicedRatio, reason);
        } catch (Throwable t) {
            return skip(false, "解析异常：" + describe(t) + "（跳过人声检测）");
        }
    }

    /* ---------------- 工具 ---------------- */

    /** 不阻断的结论：readable=false，suspicious 必为 false。 */
    private static Result skip(boolean isWav, String reason) {
        return new Result(false, isWav, false, 0.0, FLOOR_DB, FLOOR_DB, 0.0, reason);
    }

    private static int sample16(byte[] b, int o) {
        return (short) ((b[o] & 0xFF) | (b[o + 1] << 8));
    }

    /** 幅度 → dBFS；0 和极小值钳到 FLOOR_DB。 */
    private static double db(double amp) {
        if (amp <= 0.0) {
            return FLOOR_DB;
        }
        double d = 20.0 * Math.log10(amp / FULL_SCALE);
        return d < FLOOR_DB ? FLOOR_DB : d;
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

    /** 秒数展示：去掉多余的 0，如 0.40 → 0.4、2.00 → 2、0.05 → 0.05。 */
    private static String sec(double v) {
        if (v >= 100.0) {
            return String.format(Locale.US, "%.0f", v);
        }
        String s = String.format(Locale.US, "%.2f", v);
        while (s.endsWith("0")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String percent(double ratio) {
        return String.format(Locale.US, "%.1f%%", ratio * 100.0);
    }

    private static String describe(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null || m.length() == 0 ? "" : "：" + m);
    }
}
