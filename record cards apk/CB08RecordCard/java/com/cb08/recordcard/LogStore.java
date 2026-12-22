package com.cb08.recordcard;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 崩溃/异常日志存取。
 *
 * 位置：`Android/data/com.cb08.recordcard/files/cb08-crash.log`
 * （外部私有目录，用「复制日志」或 USB 连电脑都能拿到；取不到时退回内部目录）。
 * 只保留一份、超过 256KB 自动轮转，避免无限增长。
 */
public final class LogStore {

    private static final String FILE_NAME = "cb08-crash.log";
    private static final int MAX_BYTES = 256 * 1024;

    private LogStore() {
    }

    public static File file(Context ctx) {
        File dir = null;
        try {
            dir = ctx.getExternalFilesDir(null);
        } catch (Throwable ignored) {
        }
        if (dir == null) {
            dir = ctx.getFilesDir();
        }
        return dir == null ? null : new File(dir, FILE_NAME);
    }

    /** 追加一条崩溃记录（含时间、线程、设备信息与完整堆栈） */
    public static synchronized void append(Context ctx, String title, Throwable t) {
        File f = file(ctx);
        if (f == null) {
            return;
        }
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            if (f.exists() && f.length() > MAX_BYTES) {
                File old = new File(f.getParentFile(), FILE_NAME + ".old");
                if (old.exists()) {
                    old.delete();
                }
                f.renameTo(old);
            }
            FileOutputStream fos = new FileOutputStream(f, true);
            PrintWriter w = new PrintWriter(new java.io.OutputStreamWriter(fos, "UTF-8"));
            String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
            w.println("===== " + now + " =====");
            if (title != null) {
                w.println(title);
            }
            w.println("android=" + android.os.Build.VERSION.RELEASE
                    + " sdk=" + android.os.Build.VERSION.SDK_INT
                    + " model=" + android.os.Build.MODEL);
            StringWriter sw = new StringWriter();
            if (t != null) {
                t.printStackTrace(new PrintWriter(sw));
            }
            w.println(sw.toString());
            w.println();
            w.flush();
            w.close();
        } catch (Throwable ignored) {
        }
    }

    public static boolean hasContent(Context ctx) {
        File f = file(ctx);
        return f != null && f.exists() && f.length() > 0;
    }

    /** 读取日志尾部（最多 maxChars 字） */
    public static String tail(Context ctx, int maxChars) {
        File f = file(ctx);
        if (f == null || !f.exists()) {
            return "";
        }
        java.io.RandomAccessFile raf = null;
        try {
            raf = new java.io.RandomAccessFile(f, "r");
            long len = raf.length();
            long start = Math.max(0, len - maxChars * 3L);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String s = new String(buf, "UTF-8");
            if (s.length() > maxChars) {
                s = s.substring(s.length() - maxChars);
            }
            return s;
        } catch (Throwable t) {
            return "";
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static boolean clear(Context ctx) {
        File f = file(ctx);
        return f == null || !f.exists() || f.delete();
    }

    public static String location(Context ctx) {
        File f = file(ctx);
        return f == null ? "(不可用)" : f.getAbsolutePath();
    }
}
