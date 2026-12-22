package com.cb08.recordcard;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 手机「下载/RecordCard」目录里的录音文件。
 *
 * Android 10+ 用 MediaStore 查询，并且**合并两个集合**（FIX-2）：
 * · Downloads：应用对自己创建的文件有访问权，不需要存储权限，保证本 App 下载的录音一定可见；
 * · Audio：READ_MEDIA_AUDIO（Android 13+，由 MainActivity.optionalPermissions 申请）授权后，
 *   才能枚举 owner 是其它应用、由电脑/文件管理器放进该目录的历史录音——Android 11+ 的媒体权限
 *   不覆盖 Downloads 集合，所以重装后想看到历史录音必须查 Audio 集合并按 RELATIVE_PATH 过滤。
 * Android 9 及以下走文件系统（配合 maxSdkVersion=28 的写权限）。
 */
public class LocalAudio {

    public String name = "";
    public long size = 0;
    public long modified = 0;
    /** Android 10+ 使用 */
    public Uri uri;
    /** Android 9 及以下使用 */
    public File file;

    public static final String RELATIVE_DIR = Environment.DIRECTORY_DOWNLOADS + "/RecordCard";

    public InputStream open(Context ctx) throws IOException {
        if (uri != null) {
            InputStream is = ctx.getContentResolver().openInputStream(uri);
            if (is == null) {
                throw new IOException("无法读取文件");
            }
            return is;
        }
        if (file != null) {
            return new FileInputStream(file);
        }
        throw new IOException("文件不存在");
    }

    public String mime() {
        return Down.mimeOf(name);
    }

    /** 列表查询结果：区分「查询失败」与「确实没有文件」（A-M10） */
    public static class Result {
        public final List<LocalAudio> items;
        public final boolean ok;

        Result(List<LocalAudio> items, boolean ok) {
            this.items = items;
            this.ok = ok;
        }
    }

    /** 供 AsrPage 使用：带成功标志，便于空列表时给出不同提示 */
    public static Result query(Context ctx) {
        try {
            List<LocalAudio> list = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? listFromMediaStore(ctx) : listFromFiles();
            return new Result(list, true);
        } catch (Throwable t) {
            return new Result(new ArrayList<LocalAudio>(), false);
        }
    }

    public boolean isWav() {
        return name != null && name.toLowerCase().endsWith(".wav");
    }

    public static List<LocalAudio> list(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return listFromMediaStore(ctx);
        }
        return listFromFiles();
    }

    private static List<LocalAudio> listFromMediaStore(Context ctx) {
        // 1) Downloads 集合：本应用创建的文件，必须始终可见
        List<LocalAudio> out = new ArrayList<>(listFromDownloads(ctx));
        // 2) Audio 集合：授权 READ_MEDIA_AUDIO 后可枚举「谁放进来的」历史录音（FIX-2）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                mergeUnique(out, listFromAudioCollection(ctx));
            } catch (Throwable ignored) {
                // 未授权 / 厂商 ROM 查询异常时只丢弃 Audio 分支：
                // 不能让整个列表失败，否则 query() 会返回 ok=false，界面提示"读取失败"。
            }
        }
        sortByModifiedDesc(out);
        return out;
    }

    /**
     * 原有 Downloads 集合查询（保持原逻辑不变：保证本应用下载的文件一定能看到）。
     * 查询失败仍向上抛，由 query() 转成 ok=false 供界面提示「读取失败」。
     */
    private static List<LocalAudio> listFromDownloads(Context ctx) {
        List<LocalAudio> out = new ArrayList<>();
        ContentResolver cr = ctx.getContentResolver();
        Cursor c = null;
        try {
            c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{
                            MediaStore.Downloads._ID,
                            MediaStore.Downloads.DISPLAY_NAME,
                            MediaStore.Downloads.SIZE,
                            MediaStore.Downloads.DATE_MODIFIED
                    },
                    MediaStore.Downloads.RELATIVE_PATH + " IN (?,?)",
                    new String[]{RELATIVE_DIR + "/", RELATIVE_DIR},
                    MediaStore.Downloads.DATE_MODIFIED + " DESC");
            if (c == null) {
                return out;
            }
            while (c.moveToNext()) {
                LocalAudio a = new LocalAudio();
                long id = c.getLong(0);
                a.name = c.getString(1);
                a.size = c.getLong(2);
                a.modified = c.getLong(3) * 1000L;
                a.uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                if (a.name != null && isAudio(a.name)) {
                    out.add(a);
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    /**
     * Audio 集合查询（FIX-2）：按 RELATIVE_PATH 过滤「下载/RecordCard」，投影只取
     * _ID / DISPLAY_NAME / SIZE / DATE_MODIFIED，URI 用 Audio.Media.EXTERNAL_CONTENT_URI。
     *
     * 为什么查这里：Android 11+ 媒体权限不覆盖 Downloads 集合，Downloads 查询只返回
     * 本应用创建的记录；用电脑/文件管理器 push 进来的 wav（owner=shell 等）只能从 Audio
     * 集合里看到。未授权时该查询会抛 SecurityException，由调用方吞掉并保留 Downloads 结果。
     */
    private static List<LocalAudio> listFromAudioCollection(Context ctx) {
        List<LocalAudio> out = new ArrayList<>();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[]{
                            MediaStore.Audio.Media._ID,
                            MediaStore.Audio.Media.DISPLAY_NAME,
                            MediaStore.Audio.Media.SIZE,
                            MediaStore.Audio.Media.DATE_MODIFIED
                    },
                    MediaStore.Audio.Media.RELATIVE_PATH + " IN (?,?)",
                    new String[]{RELATIVE_DIR + "/", RELATIVE_DIR},
                    MediaStore.Audio.Media.DATE_MODIFIED + " DESC");
            if (c == null) {
                return out;
            }
            while (c.moveToNext()) {
                String name = c.getString(1);
                if (name == null || !isAudio(name)) {
                    continue;
                }
                LocalAudio a = new LocalAudio();
                long id = c.getLong(0);
                a.name = name;
                a.size = c.getLong(2);
                a.modified = c.getLong(3) * 1000L;
                a.uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                out.add(a);
            }
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    /** 合并去重：把 src 中 dst 还没有的条目追加进去 */
    private static void mergeUnique(List<LocalAudio> dst, List<LocalAudio> src) {
        if (src == null || src.isEmpty()) {
            return;
        }
        for (LocalAudio a : src) {
            if (!containsAudio(dst, a)) {
                dst.add(a);
            }
        }
    }

    private static boolean containsAudio(List<LocalAudio> list, LocalAudio a) {
        for (LocalAudio x : list) {
            if (sameAudio(x, a)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判重：与 AsrPage.sameAudio 等价的「同一 uri 或 文件名 + 体积相同」，
     * 这里自己实现，避免 LocalAudio 反向依赖页面类（FIX-2）。
     */
    private static boolean sameAudio(LocalAudio a, LocalAudio b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.uri != null && a.uri.equals(b.uri)) {
            return true;
        }
        String an = a.name == null ? "" : a.name;
        String bn = b.name == null ? "" : b.name;
        return an.length() > 0 && an.equals(bn) && a.size > 0 && a.size == b.size;
    }

    private static void sortByModifiedDesc(List<LocalAudio> out) {
        Collections.sort(out, new Comparator<LocalAudio>() {
            @Override
            public int compare(LocalAudio x, LocalAudio y) {
                return Long.compare(y.modified, x.modified);
            }
        });
    }

    private static List<LocalAudio> listFromFiles() {
        List<LocalAudio> out = new ArrayList<>();
        try {
            File dir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "RecordCard");
            File[] fs = dir.listFiles();
            if (fs == null) {
                return out;
            }
            for (File f : fs) {
                if (!f.isFile() || !isAudio(f.getName())) {
                    continue;
                }
                LocalAudio a = new LocalAudio();
                a.name = f.getName();
                a.size = f.length();
                a.modified = f.lastModified();
                a.file = f;
                out.add(a);
            }
            Collections.sort(out, new Comparator<LocalAudio>() {
                @Override
                public int compare(LocalAudio x, LocalAudio y) {
                    return Long.compare(y.modified, x.modified);
                }
            });
        } catch (Exception ignored) {
        }
        return out;
    }

    /* ---------------- SAF 目录扫描（重装后仍能看到历史录音） ---------------- */

    /**
     * 用系统文件选择器（ACTION_OPEN_DOCUMENT_TREE）授权的目录枚举录音。
     *
     * 为什么需要：重装应用/清数据后，MediaStore 里属于旧安装的媒体记录对当前应用不可见，
     * 而这些文件其实还在「下载/RecordCard」。用户一次性授权该目录后，应用就能长期枚举，
     * 不依赖 READ_MEDIA_AUDIO（Downloads 集合在 Android 11+ 的媒体权限覆盖不到）。
     */
    public static Result queryTree(Context ctx, Uri treeUri) {
        if (treeUri == null) {
            return new Result(new ArrayList<LocalAudio>(), true);
        }
        try {
            return new Result(listFromTree(ctx, treeUri), true);
        } catch (Throwable t) {
            return new Result(new ArrayList<LocalAudio>(), false);
        }
    }

    public static List<LocalAudio> listFromTree(Context ctx, Uri treeUri) {
        List<LocalAudio> out = new ArrayList<>();
        if (treeUri == null) {
            return out;
        }
        android.database.Cursor c = null;
        try {
            String treeId = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
            Uri children = android.provider.DocumentsContract
                    .buildChildDocumentsUriUsingTree(treeUri, treeId);
            c = ctx.getContentResolver().query(children, new String[]{
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_SIZE,
                    android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED
            }, null, null, null);
            if (c == null) {
                return out;
            }
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.getString(1);
                if (docId == null || name == null || !isAudio(name)) {
                    continue;
                }
                LocalAudio a = new LocalAudio();
                a.name = name;
                a.size = c.isNull(2) ? 0 : c.getLong(2);
                a.modified = c.isNull(3) ? 0 : c.getLong(3);
                a.uri = android.provider.DocumentsContract
                        .buildDocumentUriUsingTree(treeUri, docId);
                out.add(a);
            }
        } catch (Throwable t) {
            throw new RuntimeException(t);
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        Collections.sort(out, new Comparator<LocalAudio>() {
            @Override
            public int compare(LocalAudio x, LocalAudio y) {
                return Long.compare(y.modified, x.modified);
            }
        });
        return out;
    }

    private static boolean isAudio(String name) {        if (name == null) {
            return false;
        }
        String n = name.toLowerCase();
        return n.endsWith(".wav") || n.endsWith(".opus") || n.endsWith(".mp3")
                || n.endsWith(".m4a") || n.endsWith(".amr") || n.endsWith(".ogg");
    }

    /**
     * 用系统文件选择器（SAF）返回的 uri 构造条目。
     * 用于兜底：应用只能看到自己当前安装写入的媒体记录，
     * 重装/清数据后、或文件由其它应用放入时，需要用户手动选。
     */
    public static LocalAudio fromUri(Context ctx, Uri uri) {
        LocalAudio a = new LocalAudio();
        a.uri = uri;
        a.name = "";
        a.size = 0;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri,
                    new String[]{android.provider.OpenableColumns.DISPLAY_NAME,
                            android.provider.OpenableColumns.SIZE},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                a.name = c.getString(0);
                a.size = c.getLong(1);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        if (a.name == null || a.name.length() == 0) {
            String p = uri.getLastPathSegment();
            a.name = p == null ? "audio" : p;
        }
        if (a.size < 0) {
            a.size = 0;
        }
        a.modified = System.currentTimeMillis();
        return a;
    }
}
