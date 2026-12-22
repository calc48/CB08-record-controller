package com.cb08.recordcard;

import java.util.UUID;

/**
 * CB08 录音笔 BLE 通讯协议常量与工具方法。
 * 依据《录音笔 BLE 通讯协议 V1.0（2026-07-10）》。
 *
 * 帧格式：MAGIC(1B) + SEQ(1B) + CRC(2B LE) + LEN(2B LE) + DATA(LEN)
 * DATA   ：[TYPE(1B)][CMD(1B)][PARAMS...]
 * CRC    ：CRC-16/XMODEM，计算范围 = LEN 原始 2 字节 + DATA
 */
public final class Protocol {

    private Protocol() {
    }

    /* ---------------- GATT ---------------- */

    public static UUID uuid16(int short16) {
        return UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", short16 & 0xFFFF));
    }

    /** 录音笔业务服务 0xAE20 */
    public static final UUID SVC_RECORDER = uuid16(0xAE20);
    /** App → Dev 写特征 0xAE21 */
    public static final UUID CH_WRITE = uuid16(0xAE21);
    /** Dev → App 通知特征 0xAE22（控制应答 / 音频 / 列表 / 文件数据） */
    public static final UUID CH_NOTIFY = uuid16(0xAE22);
    /** Dev → App 通知特征 0xAE23（机身按键、录音状态） */
    public static final UUID CH_NOTIFY_KEY = uuid16(0xAE23);
    /** 客户端特征配置描述符 */
    public static final UUID DESC_CCCD = uuid16(0x2902);

    /* ---------------- 帧 ---------------- */

    public static final int MAGIC = 0x5A;
    public static final int HEADER_LEN = 6;
    public static final int MAX_PAYLOAD = 1024;

    /* ---------------- TYPE ---------------- */

    public static final int TYPE_CTRL = 0;
    public static final int TYPE_AUDIO = 1;
    public static final int TYPE_FILE = 2;
    public static final int TYPE_REC = 3;

    /* ---------------- TYPE=0 控制命令 ---------------- */

    public static final int C_SET_TIME = 0;      // year:2B LE + month/day/hour/minute/second
    public static final int C_GET_CAPACITY = 1;
    public static final int C_CAPACITY_ACK = 2;  // remain:4B LE + total:4B LE（单位 KB）
    public static final int C_GET_BATTERY = 3;
    public static final int C_BATTERY_ACK = 4;   // 1B：0~100，110=充电中
    public static final int C_GET_FIRMWARE = 10;
    public static final int C_FIRMWARE_ACK = 11; // 6B ASCII
    public static final int C_GET_AUTH = 12;
    public static final int C_AUTH_ACK = 13;

    public static final int BATTERY_CHARGING = 110;

    /* ---------------- TYPE=1 实时音频 ---------------- */

    public static final int A_START = 0;
    public static final int A_AUDIO = 1;
    public static final int A_STOP = 2;
    public static final int A_PAUSE_RESUME = 3;
    public static final int A_STATE = 4;

    /* ---------------- TYPE=2 文件命令 ---------------- */

    public static final int F_LIST = 0;            // App → Dev 获取文件列表
    public static final int F_LIST_DATA = 1;       // Dev → App count:4B BE + N×28B
    public static final int F_IMPORT = 2;          // App → Dev offset:4B LE + filename:24B（整帧 36B 单写）
    public static final int F_IMPORT_BEGIN = 3;    // Dev → App 实际导入文件名
    public static final int F_FILE_DATA = 4;       // Dev → App 文件分片
    public static final int F_IMPORT_END = 5;      // Dev → App 1B 状态码
    public static final int F_ABORT = 7;
    public static final int F_DELETE = 8;          // 28B 条目
    public static final int F_DELETE_ALL = 9;
    public static final int F_DELETE_ALL_ACK = 10;
    public static final int F_ABORT_ACK = 11;
    public static final int F_SEG_IMPORT = 12;
    public static final int F_DELETE_ACK = 13;
    public static final int F_LIST_DONE = 18;

    /** 文件条目长度：time(4B BE) + size(4B BE) + name(20B) */
    public static final int ENTRY_LEN = 28;
    /** 导入请求文件名域长度 */
    public static final int FILENAME_24 = 24;
    /** 2-2 请求帧总长（必须一次 GATT 写入） */
    public static final int IMPORT_FRAME_LEN = 36;

    public static final int END_OK = 0;
    public static final int END_NOT_FOUND = 1;
    public static final int END_OFFSET_TOO_LARGE = 2;
    public static final int END_OTHER = 3;

    /* ---------------- TYPE=3 录音控制 ---------------- */

    public static final int R_START = 2;
    public static final int R_SAVE = 4;
    public static final int R_PAUSE = 6;
    public static final int R_RESUME = 8;
    public static final int R_GET_STATE = 20;
    public static final int R_GET_TIME = 22;
    public static final int R_GET_NAME = 24;
    public static final int R_GET_GAIN = 26;
    public static final int R_SET_GAIN = 28;

    /*
     * 查询类命令的「请求码」与「应答码」是两套编号（协议 V1.0：发 3-19 得 3-20）。
     * v1.1.2 之前误把应答码当请求码发送，设备始终不回应，才不得不靠音频流推断状态。
     */
    public static final int R_REQ_STATE = 19;
    public static final int R_REQ_TIME = 21;
    public static final int R_REQ_NAME = 23;
    public static final int R_REQ_GAIN = 25;
    public static final int R_REQ_SET_GAIN = 27;
    /*
     * 动作类：2026-11-25《录音笔BLE通讯协议（修正版）》确认请求码就是 2/4/6/8，
     * 设备若回结果用同一 CMD（结果1B：1成功 2失败）。旧注释写的 1/3/5/7 是误读，
     * 实测发送后设备完全无应答。发送统一走上面的 R_START/R_SAVE/R_PAUSE/R_RESUME。
     */
    public static final int R_REQ_START = R_START;
    public static final int R_REQ_SAVE = R_SAVE;
    public static final int R_REQ_PAUSE = R_PAUSE;
    public static final int R_REQ_RESUME = R_RESUME;

    public static final int REC_STATE_RECORDING = 1;
    public static final int REC_STATE_IDLE = 2;
    public static final int REC_STATE_PAUSED = 3;

    public static final int RESULT_OK = 1;
    public static final int RESULT_FAIL = 2;

    /* ---------------- 业务参数 ---------------- */

    /** 列表完成兜底等待（旧固件不发送 CMD=18） */
    public static final long LIST_IDLE_MS = 1200L;
    /** 文件下载空闲超时 */
    public static final long DOWNLOAD_IDLE_MS = 12000L;
    /** 常规控制请求超时 */
    public static final long CMD_TIMEOUT_MS = 3000L;
    /** 列表请求超时 */
    public static final long LIST_TIMEOUT_MS = 6000L;
    /** WAV 估算码率：16kHz / 16bit / 单声道 */
    public static final long WAV_BYTES_PER_SEC = 32000L;
    public static final long WAV_HEADER_BYTES = 44L;

    /* ---------------- CRC / 字节工具 ---------------- */

    /** CRC-16/XMODEM：poly 0x1021，init 0x0000，RefIn/Out=false，XorOut=0x0000 */
    public static int crc16(byte[] data, int offset, int length) {
        int crc = 0x0000;
        for (int i = offset; i < offset + length; i++) {
            crc ^= ((data[i] & 0xFF) << 8);
            for (int b = 0; b < 8; b++) {
                if ((crc & 0x8000) != 0) {
                    crc = ((crc << 1) ^ 0x1021) & 0xFFFF;
                } else {
                    crc = (crc << 1) & 0xFFFF;
                }
            }
        }
        return crc & 0xFFFF;
    }

    public static int crc16(byte[] data) {
        return crc16(data, 0, data.length);
    }

    /** 组装完整协议帧 */
    public static byte[] buildFrame(int seq, byte[] data) {
        int len = data == null ? 0 : data.length;
        byte[] out = new byte[HEADER_LEN + len];
        out[0] = (byte) MAGIC;
        out[1] = (byte) (seq & 0xFF);
        // CRC 计算范围：LEN 原始两字节 + DATA
        byte[] crcInput = new byte[2 + len];
        crcInput[0] = (byte) (len & 0xFF);
        crcInput[1] = (byte) ((len >> 8) & 0xFF);
        if (len > 0) {
            System.arraycopy(data, 0, crcInput, 2, len);
        }
        int crc = crc16(crcInput, 0, crcInput.length);
        out[2] = (byte) (crc & 0xFF);
        out[3] = (byte) ((crc >> 8) & 0xFF);
        out[4] = crcInput[0];
        out[5] = crcInput[1];
        if (len > 0) {
            System.arraycopy(data, 0, out, HEADER_LEN, len);
        }
        return out;
    }

    /** 组装 DATA 段：[TYPE][CMD][PARAMS] */
    public static byte[] data(int type, int cmd, byte[] params) {
        int n = 2 + (params == null ? 0 : params.length);
        byte[] d = new byte[n];
        d[0] = (byte) (type & 0xFF);
        d[1] = (byte) (cmd & 0xFF);
        if (params != null && params.length > 0) {
            System.arraycopy(params, 0, d, 2, params.length);
        }
        return d;
    }

    public static byte[] buildCmd(int seq, int type, int cmd, byte[] params) {
        return buildFrame(seq, data(type, cmd, params));
    }

    /* ---------------- 端序工具 ---------------- */

    public static int u8(byte[] b, int off) {
        return b[off] & 0xFF;
    }

    /** 小端 16 位 */
    public static int readLE16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    /** 小端 32 位 */
    public static long readLE32(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }

    /** 大端 32 位（文件列表 count/time/size） */
    public static long readBE32(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24)
                | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8)
                | (b[off + 3] & 0xFFL);
    }

    public static void writeLE16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    public static void writeLE32(byte[] b, int off, long v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    public static void writeBE32(byte[] b, int off, long v) {
        b[off] = (byte) ((v >> 24) & 0xFF);
        b[off + 1] = (byte) ((v >> 16) & 0xFF);
        b[off + 2] = (byte) ((v >> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    /* ---------------- 文本 ---------------- */

    public static String ascii(byte[] b, int off, int len) {
        if (b == null) {
            return "";
        }
        int end = Math.min(off + len, b.length);
        StringBuilder sb = new StringBuilder();
        for (int i = off; i < end; i++) {
            int c = b[i] & 0xFF;
            if (c == 0) {
                break;
            }
            if (c >= 32 && c < 127) {
                sb.append((char) c);
            } else {
                sb.append('.');
            }
        }
        return sb.toString().trim();
    }

    /** 以 UTF-8 解码，遇 NUL 截断（用于文件名） */
    public static String utf8(byte[] b, int off, int len) {
        if (b == null) {
            return "";
        }
        int end = Math.min(off + len, b.length);
        int stop = off;
        while (stop < end && b[stop] != 0) {
            stop++;
        }
        if (stop <= off) {
            return "";
        }
        try {
            return new String(b, off, stop - off, "UTF-8").trim();
        } catch (Exception e) {
            return ascii(b, off, stop - off);
        }
    }

    public static String hex(byte[] b, int off, int len) {
        if (b == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int end = Math.min(off + len, b.length);
        for (int i = off; i < end; i++) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(String.format("%02x", b[i] & 0xFF));
        }
        return sb.toString();
    }

    public static String hex(byte[] b) {
        return hex(b, 0, b == null ? 0 : b.length);
    }

    public static String formatDuration(long seconds) {
        if (seconds < 0) {
            seconds = 0;
        }
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        return String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s);
    }

    /**
     * 体积格式化。固定使用 Locale.US（避免德语等环境输出 "1,0 KB"），
     * 并先按目标精度四舍五入再判断进位，避免 1048575B 显示成 "1024.0 KB"。
     */
    public static String formatSize(long bytes) {
        if (bytes < 0) {
            return "--";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        final String[] units = {"KB", "MB", "GB", "TB"};
        double v = bytes / 1024.0;
        for (int u = 0; u < units.length; u++) {
            boolean kb = u == 0;
            double rounded = kb ? Math.round(v * 10) / 10.0 : Math.round(v * 100) / 100.0;
            if (rounded < 1024 || u == units.length - 1) {
                return String.format(java.util.Locale.US, kb ? "%.1f %s" : "%.2f %s", v, units[u]);
            }
            v /= 1024.0;
        }
        return String.format(java.util.Locale.US, "%.2f TB", v);
    }
}
