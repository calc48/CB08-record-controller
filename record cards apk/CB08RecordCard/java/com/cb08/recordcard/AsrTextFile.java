package com.cb08.recordcard;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;

/**
 * 把转写结果保存成 .txt（与录音同名，放在手机「下载/RecordCard」目录）。
 *
 * Android 10+ 走 MediaStore（无需存储权限，自己创建的文件自己可写）；
 * Android 9 及以下走公共下载目录（需要 WRITE_EXTERNAL_STORAGE，已在 Manifest 声明）。
 */
public final class AsrTextFile {

    private AsrTextFile() {
    }

    /** 录音名 → 文本名：`note20261016-143951.wav` → `note20261016-143951.txt` */
    public static String nameForAudio(String audioName) {
        if (audioName == null) {
            return "transcript.txt";
        }
        String n = audioName.trim();
        int dot = n.lastIndexOf('.');
        if (dot >= 0) {
            n = n.substring(0, dot); // ".wav" 这类纯扩展名会得到空串，下面回退为 transcript
        }
        // 去掉文件系统非法字符，避免保存失败
        n = n.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_").trim();
        while (n.startsWith(".")) {
            n = n.substring(1);
        }
        if (n.length() == 0) {
            n = "transcript";
        }
        if (n.length() > 80) {
            n = n.substring(0, 80);
        }
        return n + ".txt";
    }

    /**
     * 保存文本，返回「保存位置」提示文案。
     * 同名文件已存在时系统会自动加 (1)/(2)，不覆盖原文件。
     */
    public static String save(Context ctx, String txtName, String text) throws IOException {
        return save(ctx, txtName, text, "text/plain");
    }

    /**
     * 保存文本 + 同名 `.json` 元数据（三件套：音频 / txt / json）。
     *
     * JSON 记录 sha256、模型、引擎、耗时、语言、字数，把「可追溯」落到文件级；
     * JSON 写入失败不影响 txt 保存（返回的仍是 txt 的位置，便于界面提示）。
     */
    public static String saveWithRecord(Context ctx, String audioName, String text,
                                        String model, String engine, long elapsedMs,
                                        String sha256, String language) throws IOException {
        String txtName = nameForAudio(audioName);
        String where = save(ctx, txtName, text);
        String jsonName = txtName.substring(0, txtName.length() - 4) + ".json";
        try {
            save(ctx, jsonName, recordJson(audioName, text, model, engine,
                    elapsedMs, sha256, language), "application/json");
        } catch (IOException ignored) {
            // txt 已成功；json 失败只影响追溯信息，不向用户报错
        }
        return where;
    }

    /** 生成 record.json 文本（手写序列化，不依赖 org.json）。 */
    static String recordJson(String audioName, String text, String model,
                             String engine, long elapsedMs, String sha256,
                             String language) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\n");
        sb.append("  \"source_name\": ").append(jsonStr(audioName)).append(",\n");
        sb.append("  \"sha256\": ").append(jsonStr(sha256)).append(",\n");
        sb.append("  \"text_length\": ").append(text == null ? 0 : text.length()).append(",\n");
        sb.append("  \"model\": ").append(jsonStr(model)).append(",\n");
        sb.append("  \"engine\": ").append(jsonStr(engine)).append(",\n");
        sb.append("  \"elapsed_ms\": ").append(elapsedMs).append(",\n");
        sb.append("  \"language\": ").append(jsonStr(language)).append(",\n");
        sb.append("  \"status\": \"done\",\n");
        sb.append("  \"created_at\": ").append(jsonStr(isoNow())).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String isoNow() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ",
                Locale.US).format(new java.util.Date());
    }

    static String jsonStr(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String save(Context ctx, String txtName, String text,
                               String mime) throws IOException {
        String name = (txtName == null || txtName.trim().length() == 0)
                ? "transcript.txt" : txtName.trim();
        byte[] data = (text == null ? "" : text).getBytes("UTF-8");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, LocalAudio.RELATIVE_DIR);
            Uri uri;
            try {
                uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            } catch (Exception e) {
                throw new IOException("无法在「下载/RecordCard」创建文件：" + e.getMessage());
            }
            if (uri == null) {
                throw new IOException("无法在「下载/RecordCard」创建文件（系统拒绝写入）");
            }
            OutputStream os = null;
            try {
                os = cr.openOutputStream(uri);
                if (os == null) {
                    throw new IOException("无法写入文件");
                }
                os.write(data);
                os.flush();
            } finally {
                Down.closeQuietly(os);
            }
            return "下载/RecordCard/" + name;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "RecordCard");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建目录：" + dir.getAbsolutePath());
        }
        File f = uniqueFile(dir, name);
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f);
            fos.write(data);
            fos.flush();
        } finally {
            Down.closeQuietly(fos);
        }
        return f.getAbsolutePath();
    }

    /** Android 9-：避免直接覆盖同名文本 */
    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) {
            return f;
        }
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            File cand = new File(dir, base + " (" + i + ")" + ext);
            if (!cand.exists()) {
                return cand;
            }
        }
        return f;
    }

    /** 供界面提示的简短说明 */
    public static String hint() {
        return "文本与录音同名，保存在手机「下载/RecordCard」目录";
    }

    /* 便于测试/日志：当前平台分支 */
    public static String platformBranch() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? "mediastore" : "file";
    }

    static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.US);
    }
}
