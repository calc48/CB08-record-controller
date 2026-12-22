package com.cb08.recordcard;

import java.util.ArrayList;
import java.util.List;

/**
 * 设备内的一条录音文件记录（28B 条目：time 4B BE + size 4B BE + name 20B）。
 * raw 保留原始 28 字节，删除命令 CMD=8 要求原样回传该条目。
 */
public class FileEntry {
    /** 原始 28B 条目 */
    public byte[] raw;
    /** 录音时长（秒） */
    public long time;
    /** 设备内压缩体积（Byte） */
    public long size;
    /** 列表返回的原始名称（20B，可能被截断掉扩展名） */
    public String rawName = "";
    /** 去掉尾部 '.' 与已知扩展名后的基名 */
    public String base = "";

    private static final String[] KNOWN_EXT = {".wav", ".opus", ".mp3", ".amr", ".ogg", ".aac"};

    /** 从 28B 原始条目解析 */
    public static FileEntry parse(byte[] p, int off) {
        FileEntry e = new FileEntry();
        e.raw = new byte[Protocol.ENTRY_LEN];
        System.arraycopy(p, off, e.raw, 0, Protocol.ENTRY_LEN);
        e.time = Protocol.readBE32(p, off);
        e.size = Protocol.readBE32(p, off + 4);
        e.rawName = Protocol.utf8(p, off + 8, 20);
        e.base = baseOf(e.rawName);
        return e;
    }

    private static String baseOf(String name) {
        String n = name;
        while (n.length() > 0 && (n.charAt(n.length() - 1) == '.' || n.charAt(n.length() - 1) == ' ')) {
            n = n.substring(0, n.length() - 1);
        }
        String low = n.toLowerCase();
        for (String ext : KNOWN_EXT) {
            if (low.endsWith(ext) && n.length() > ext.length()) {
                return n.substring(0, n.length() - ext.length());
            }
        }
        return n;
    }

    private static boolean hasKnownExt(String name) {
        String low = name.toLowerCase();
        for (String ext : KNOWN_EXT) {
            if (low.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    public String displayName() {
        if (base.length() > 0) {
            return base;
        }
        return rawName;
    }

    /**
     * 候选请求名。优先 base.wav 让设备转码输出标准 WAV，
     * 失败时再尝试 base.opus 与列表原始截断名。
     */
    public List<String> candidates() {
        List<String> out = new ArrayList<>();
        if (hasKnownExt(rawName)) {
            add(out, rawName);
            add(out, base + ".wav");
            add(out, base + ".opus");
        } else {
            add(out, base + ".wav");
            add(out, base + ".opus");
            add(out, rawName);
        }
        if (out.isEmpty()) {
            add(out, rawName);
        }
        return out;
    }

    private static void add(List<String> list, String v) {
        if (v == null || v.length() == 0) {
            return;
        }
        v = truncateUtf8(v, Protocol.FILENAME_24);
        if (v.length() == 0) {
            return;
        }
        if (!list.contains(v)) {
            list.add(v);
        }
    }

    /**
     * 按 UTF-8 <b>字节数</b>截断（协议文件名域是 24 字节，不是 24 字符），
     * 并回退到字符边界，避免把多字节字符切成半个（M-08）。
     */
    static String truncateUtf8(String s, int maxBytes) {
        byte[] b;
        try {
            b = s.getBytes("UTF-8");
        } catch (Exception e) {
            b = s.getBytes();
        }
        if (b.length <= maxBytes) {
            return s;
        }
        int end = maxBytes;
        while (end > 0 && (b[end] & 0xC0) == 0x80) {
            end--; // 往回退到字符起始字节
        }
        try {
            return new String(b, 0, end, "UTF-8");
        } catch (Exception e) {
            return s.substring(0, Math.min(s.length(), maxBytes));
        }
    }

    /** 列表 size 是压缩体积，不代表转码后的 WAV 体积 */
    public long estimatedWavSize() {
        if (time > 0) {
            return time * Protocol.WAV_BYTES_PER_SEC + Protocol.WAV_HEADER_BYTES;
        }
        return Math.max(size, 1);
    }

    public String metaText() {
        return Protocol.formatDuration(time) + " · 设备内 " + Protocol.formatSize(size);
    }
}
