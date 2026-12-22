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
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;

/** 下载落盘：先写应用缓存临时文件，完成后发布到手机「下载」目录 */
public final class Down {

    private Down() {
    }

    private static final java.util.concurrent.atomic.AtomicInteger SEQ =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 临时文件名加序号，避免同名文件重复下载时互相覆盖 */
    public static File tempFile(Context ctx, String name) {
        File dir = new File(ctx.getCacheDir(), "downloads");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(dir, safe + "." + SEQ.incrementAndGet() + ".part");
    }

    public static RandomAccessFile openTemp(Context ctx, String name) throws IOException {
        return new RandomAccessFile(tempFile(ctx, name), "rw");
    }

    public static String mimeOf(String name) {
        if (name == null || name.length() == 0) {
            return "application/octet-stream";
        }
        String n = name.toLowerCase();
        if (n.endsWith(".wav")) {
            return "audio/wav";
        }
        if (n.endsWith(".opus")) {
            return "audio/opus";
        }
        if (n.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (n.endsWith(".m4a") || n.endsWith(".mp4")) {
            return "audio/mp4";
        }
        if (n.endsWith(".aac")) {
            return "audio/aac";
        }
        if (n.endsWith(".amr")) {
            return "audio/amr";
        }
        if (n.endsWith(".ogg") || n.endsWith(".oga")) {
            return "audio/ogg";
        }
        if (n.endsWith(".flac")) {
            return "audio/flac";
        }
        return "application/octet-stream";
    }

    /**
     * 清洗发布用的文件名（FIX-7）。
     *
     * 为什么：设备文件名来自固件/用户，可能形如 {@code "../x.wav"}；
     * Android 9- 分支直接 {@code new File(dir, name)} 会写到「下载」目录之外，
     * MediaStore 分支也能塞进带路径分隔符的 DISPLAY_NAME。这里统一：
     * 只取 basename → 把 {@code \ / : * ? " < > |} 与控制字符换成 _ → 拒绝 . / .. 与尾部点号
     * → 空名回退 {@code recording_<时间>.wav}。扩展名原样保留，不改变原有同名自动加 (1) 的逻辑。
     */
    public static String safeDisplayName(String raw) {
        String name = raw == null ? "" : raw;
        // 1) 取 basename：兼容 / 与 \ 两种分隔符，杜绝目录穿越
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        // 2) 非法字符与控制字符统一替换
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        // 3) 去掉首尾空白与尾部点（部分 ROM/文件系统不接受尾部点号）
        name = name.trim();
        while (name.length() > 0 && name.charAt(name.length() - 1) == '.') {
            name = name.substring(0, name.length() - 1);
        }
        // 4) "."/".." 或只剩分隔符替换出来的 "_" 也视为无效，回退成带时间戳的默认名
        if (name.length() == 0 || ".".equals(name) || "..".equals(name)) {
            name = "recording_"
                    + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                    .format(new java.util.Date())
                    + ".wav";
        }
        return name;
    }

    /**
     * 把临时文件发布到手机下载目录。
     *
     * @return 展示用的保存位置
     */
    public static String publish(Context ctx, String displayName, File src) throws IOException {
        // FIX-7：MediaStore 分支与旧文件系统分支共用清洗后的安全文件名
        String safeName = safeDisplayName(displayName);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(safeName));
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/RecordCard");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            ContentResolver cr = ctx.getContentResolver();
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("无法在下载目录创建文件");
            }
            OutputStream os = null;
            InputStream is = null;
            try {
                os = cr.openOutputStream(uri);
                is = new java.io.FileInputStream(src);
                if (os == null) {
                    throw new IOException("无法写入下载目录");
                }
                byte[] buf = new byte[16384];
                int n;
                while ((n = is.read(buf)) > 0) {
                    os.write(buf, 0, n);
                }
                os.flush();
                closeQuietly(is);
                is = null;
                closeQuietly(os);
                os = null;
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(uri, done, null, null);
                return "下载/" + "RecordCard/" + safeName;
            } catch (Throwable t) {
                // 失败时删掉 pending 行，避免下载目录留下不可见但占空间的残留条目（M-06）
                closeQuietly(is);
                closeQuietly(os);
                try {
                    cr.delete(uri, null, null);
                } catch (Exception ignored) {
                }
                if (t instanceof IOException) {
                    throw (IOException) t;
                }
                throw new IOException("写入下载目录失败：" + t, t);
            }
        }

        File dir = new File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "RecordCard");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建下载目录");
        }
        File dst = new File(dir, safeName);
        InputStream is = null;
        OutputStream os = null;
        try {
            is = new java.io.FileInputStream(src);
            os = new FileOutputStream(dst);
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.flush();
        } finally {
            closeQuietly(is);
            closeQuietly(os);
        }
        return dst.getAbsolutePath();
    }

    public static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 校验 WAV 头（RIFF / WAVE） */
    public static boolean isRiffWav(File f) {
        try {
            if (f.length() < 12) {
                return false;
            }
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            byte[] head = new byte[12];
            try {
                raf.readFully(head);
            } finally {
                closeQuietly(raf);
            }
            return head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                    && head[8] == 'W' && head[9] == 'A' && head[10] == 'V' && head[11] == 'E';
        } catch (Exception e) {
            return false;
        }
    }
}
