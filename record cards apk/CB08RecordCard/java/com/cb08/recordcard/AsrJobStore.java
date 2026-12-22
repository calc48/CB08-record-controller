package com.cb08.recordcard;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 转写任务去重/幂等记录：上传前按音频 sha256 查是否已转写过，避免重复计费。
 *
 * 存储格式为 JSON Lines（每行一个对象）：
 * {"sha256":"...","file":"...","status":"...","model":"...","at":1699999999999}
 *
 * 设计要点：
 * - 手写序列化/解析（不用 org.json，android.jar 里的 org.json 在 JVM 是桩实现）；
 * - 同一 sha256 覆盖为最新并移到末尾（保持时间顺序），超过 {@link #MAX} 丢最旧；
 * - 原子写：先写 file.tmp 再 renameTo，失败时降级直接写；
 * - 构造时容错读取：文件不存在→空、损坏行跳过、单行 >64KB 跳过；
 * - 所有 IO 异常吞掉（不能让转写流程崩溃），用 {@link #lastError()} 取最近一次错误。
 */
public final class AsrJobStore {

    /** 最多保存的任务条数 */
    public static final int MAX = 200;

    /** 单行 JSON 上限（字节），超长行视为损坏跳过 */
    private static final int MAX_LINE_BYTES = 64 * 1024;
    /** 存储文件读取上限（字节），防止损坏文件把内存撑爆 */
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    /** 各字段写入上限，避免单行过长 */
    private static final int MAX_SHA_LEN = 128;
    private static final int MAX_NAME_LEN = 512;
    private static final int MAX_STATUS_LEN = 64;
    private static final int MAX_MODEL_LEN = 128;

    /** 一条转写记录。字段只读。 */
    public static final class Job {
        public final String sha256;
        public final String fileName;
        public final String status;
        public final String model;
        public final long atMs;

        Job(String sha256, String fileName, String status, String model, long atMs) {
            this.sha256 = sha256 == null ? "" : sha256;
            this.fileName = fileName == null ? "" : fileName;
            this.status = status == null ? "" : status;
            this.model = model == null ? "" : model;
            this.atMs = atMs;
        }
    }

    private final File file;
    private final List<Job> jobs = new ArrayList<Job>();
    private String lastError;

    /** @param file 存储文件；为 null 时退化为「仅内存」模式（仍可用，不持久化） */
    public AsrJobStore(File file) {
        this.file = file;
        load();
    }

    /* ---------------- 查询 ---------------- */

    /** 按 sha256 查记录（大小写不敏感、自动 trim）；空 sha 或查不到返回 null。 */
    public synchronized Job find(String sha256) {
        String query = cleanSha(sha256);
        if (query.length() == 0) {
            return null;
        }
        for (int i = jobs.size() - 1; i >= 0; i--) {
            Job j = jobs.get(i);
            if (j.sha256.equalsIgnoreCase(query)) {
                return j;
            }
        }
        return null;
    }

    /** 已记录条数（不会超过 MAX）。 */
    public synchronized int size() {
        return jobs.size();
    }

    /** 最近 N 条，最新在前；limit&lt;=0 返回空列表。 */
    public synchronized List<Job> recent(int limit) {
        List<Job> out = new ArrayList<Job>();
        if (limit <= 0) {
            return out;
        }
        for (int i = jobs.size() - 1; i >= 0 && out.size() < limit; i--) {
            out.add(jobs.get(i));
        }
        return out;
    }

    /** 最近一次错误（读取跳过/保存失败等），没有则 null。 */
    public synchronized String lastError() {
        return lastError;
    }

    /* ---------------- 写入 ---------------- */

    /**
     * 记录一次转写。同一 sha256 覆盖为最新并移到末尾；空 sha 直接忽略。
     * 任何异常都不会抛出，失败信息写入 lastError()。
     */
    public synchronized void record(String sha256, String fileName, String status, String model) {
        try {
            String sha = cleanSha(sha256);
            if (sha.length() == 0) {
                return; // 没有 sha 无法去重，不记录
            }
            Job job = new Job(cut(sha, MAX_SHA_LEN),
                    cut(fileName, MAX_NAME_LEN),
                    cut(status, MAX_STATUS_LEN),
                    cut(model, MAX_MODEL_LEN),
                    System.currentTimeMillis());
            // 覆盖旧记录：全部移除后追加到末尾，保证「最新在最后」
            for (int i = jobs.size() - 1; i >= 0; i--) {
                if (jobs.get(i).sha256.equalsIgnoreCase(sha)) {
                    jobs.remove(i);
                }
            }
            jobs.add(job);
            while (jobs.size() > MAX) {
                jobs.remove(0);
            }
            persist();
        } catch (Throwable t) {
            lastError = "记录失败：" + describe(t);
        }
    }

    /** 清空记录并持久化；异常同样不抛出。 */
    public synchronized void clear() {
        try {
            jobs.clear();
            persist();
        } catch (Throwable t) {
            lastError = "清空失败：" + describe(t);
        }
    }

    /* ---------------- 加载 ---------------- */

    private void load() {
        if (file == null) {
            return;
        }
        try {
            if (!file.exists()) {
                return; // 首次使用：空存储
            }
            if (!file.isFile()) {
                lastError = "存储路径不是普通文件：" + file.getAbsolutePath();
                return;
            }
            long len = file.length();
            if (len <= 0) {
                return; // 空文件
            }
            if (len > MAX_FILE_BYTES) {
                lastError = "存储文件过大（" + len + " 字节），仅读取前 " + MAX_FILE_BYTES + " 字节";
            }
            byte[] data = readCapped(file, MAX_FILE_BYTES);

            int badLines = 0;
            int start = 0;
            for (int i = 0; i <= data.length; i++) {
                if (i != data.length && data[i] != '\n') {
                    continue;
                }
                int end = i;
                if (end > start && data[end - 1] == '\r') {
                    end--;
                }
                if (end > start) {
                    int lineLen = end - start;
                    if (lineLen > MAX_LINE_BYTES) {
                        badLines++; // 超长行截断跳过
                    } else {
                        String line = new String(data, start, lineLen, StandardCharsets.UTF_8);
                        if (line.trim().length() > 0) {
                            Job job = parseLine(line);
                            if (job == null) {
                                badLines++;
                            } else {
                                jobs.add(job);
                            }
                        }
                    }
                }
                start = i + 1;
            }

            dedupe();
            // 文件里可能积累了超过 MAX 条，保留最新的
            while (jobs.size() > MAX) {
                jobs.remove(0);
            }
            if (badLines > 0 && lastError == null) {
                lastError = "读取时跳过 " + badLines + " 行损坏/超长记录";
            }
        } catch (Throwable t) {
            lastError = "读取失败：" + describe(t);
        }
    }

    /** 同一 sha256 只保留一条（文件中出现重复时取较新的那条，位置保留首次出现处）。 */
    private void dedupe() {
        Map<String, Integer> index = new HashMap<String, Integer>();
        List<Job> out = new ArrayList<Job>();
        for (int i = 0; i < jobs.size(); i++) {
            Job j = jobs.get(i);
            String key = j.sha256.toLowerCase(Locale.US);
            Integer at = index.get(key);
            if (at == null) {
                index.put(key, out.size());
                out.add(j);
            } else {
                out.set(at, j);
            }
        }
        jobs.clear();
        jobs.addAll(out);
    }

    private static byte[] readCapped(File f, int cap) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            int initial = (int) Math.min(f.length(), 65536L);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(initial, 256));
            byte[] buf = new byte[8192];
            int total = 0;
            int r;
            while (total < cap && (r = in.read(buf, 0, Math.min(buf.length, cap - total))) > 0) {
                bos.write(buf, 0, r);
                total += r;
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

    /* ---------------- 持久化 ---------------- */

    private void persist() {
        if (file == null) {
            return; // 仅内存模式
        }
        String text = serialize();
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            lastError = "无法创建目录：" + parent.getAbsolutePath();
            return;
        }
        File tmp = new File(file.getPath() + ".tmp");
        boolean written = false;
        try {
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(data);
                fos.flush();
                written = true;
            } finally {
                try {
                    fos.close();
                } catch (IOException ignore) {
                    // 关闭失败不影响写入结果判定
                }
            }
        } catch (Exception e) {
            lastError = "写临时文件失败：" + describe(e);
        }
        if (!written) {
            boolean directOk = writeDirect(data);
            deleteQuietly(tmp);
            lastError = directOk
                    ? "原子写失败（临时文件不可写），已降级为直接写入：" + lastError
                    : "保存失败：无法写入 " + file.getAbsolutePath();
            return;
        }
        boolean renamed = tmp.renameTo(file);
        if (!renamed && file.exists()) {
            // Windows 下目标存在时 renameTo 会失败：先删旧文件再重试
            if (file.delete()) {
                renamed = tmp.renameTo(file);
            }
        }
        if (!renamed) {
            // 原子重命名失败：降级为直接写（仍保证数据落盘）
            boolean directOk = writeDirect(data);
            deleteQuietly(tmp);
            if (!directOk) {
                lastError = "保存失败：无法写入 " + file.getAbsolutePath();
            }
        }
    }

    /** 直接覆盖写文件；成功返回 true，不修改 lastError（由调用方决定如何记录）。 */
    private boolean writeDirect(byte[] data) {
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(file);
            fos.write(data);
            fos.flush();
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignore) {
                    // 关闭失败时数据可能已落盘，不影响返回值的「已写」语义
                }
            }
        }
    }

    private String serialize() {
        StringBuilder sb = new StringBuilder(64 * jobs.size());
        for (int i = 0; i < jobs.size(); i++) {
            Job j = jobs.get(i);
            sb.append("{\"sha256\":").append(json(j.sha256))
                    .append(",\"file\":").append(json(j.fileName))
                    .append(",\"status\":").append(json(j.status))
                    .append(",\"model\":").append(json(j.model))
                    .append(",\"at\":").append(j.atMs)
                    .append("}\n");
        }
        return sb.toString();
    }

    /** 最小 JSON 字符串转义：引号、反斜杠、控制字符。 */
    private static String json(String s) {
        String v = s == null ? "" : s;
        StringBuilder sb = new StringBuilder(v.length() + 2);
        sb.append('"');
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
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

    /* ---------------- 手写 JSON 解析 ---------------- */

    /**
     * 解析一行扁平 JSON 对象。任何结构问题返回 null（该行跳过）。
     * 只关心 sha256/file/status/model/at 五个字段，额外字段忽略。
     */
    private static Job parseLine(String line) {
        int n = line.length();
        int i = skipWs(line, 0);
        if (i >= n || line.charAt(i) != '{') {
            return null;
        }
        i++;
        String sha = null;
        String fileName = null;
        String status = null;
        String model = null;
        String at = null;
        while (true) {
            i = skipWs(line, i);
            if (i >= n) {
                return null;
            }
            char c = line.charAt(i);
            if (c == '}') {
                i++;
                break;
            }
            if (c == ',') {
                i++;
                continue;
            }
            if (c != '"') {
                return null;
            }
            StringBuilder key = new StringBuilder();
            i = readString(line, i, key);
            if (i < 0) {
                return null;
            }
            i = skipWs(line, i);
            if (i >= n || line.charAt(i) != ':') {
                return null;
            }
            i++;
            i = skipWs(line, i);
            if (i >= n) {
                return null;
            }
            String value;
            if (line.charAt(i) == '"') {
                StringBuilder sb = new StringBuilder();
                i = readString(line, i, sb);
                if (i < 0) {
                    return null;
                }
                value = sb.toString();
            } else if (line.startsWith("null", i)) {
                value = null;
                i += 4;
            } else {
                int start = i;
                while (i < n) {
                    char vc = line.charAt(i);
                    if (vc == ',' || vc == '}' || vc == ' ' || vc == '\t') {
                        break;
                    }
                    i++;
                }
                if (i == start) {
                    return null;
                }
                value = line.substring(start, i);
            }
            String k = key.toString();
            if ("sha256".equals(k)) {
                sha = value;
            } else if ("file".equals(k)) {
                fileName = value;
            } else if ("status".equals(k)) {
                status = value;
            } else if ("model".equals(k)) {
                model = value;
            } else if ("at".equals(k)) {
                at = value;
            }
        }
        i = skipWs(line, i);
        if (i != n) {
            return null; // 对象后还有垃圾字符
        }
        if (sha == null || sha.length() == 0) {
            return null; // 没有 sha 的记录无法去重，跳过
        }
        return new Job(cut(sha, MAX_SHA_LEN), cut(fileName, MAX_NAME_LEN),
                cut(status, MAX_STATUS_LEN), cut(model, MAX_MODEL_LEN), parseLong(at, 0L));
    }

    /** 从 i 处的 '"' 开始读一个 JSON 字符串；成功返回结束引号之后的下标，失败返回 -1。 */
    private static int readString(String s, int i, StringBuilder out) {
        int n = s.length();
        if (i >= n || s.charAt(i) != '"') {
            return -1;
        }
        i++;
        while (i < n) {
            char c = s.charAt(i++);
            if (c == '"') {
                return i;
            }
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (i >= n) {
                return -1;
            }
            char e = s.charAt(i++);
            switch (e) {
                case '"':
                    out.append('"');
                    break;
                case '\\':
                    out.append('\\');
                    break;
                case '/':
                    out.append('/');
                    break;
                case 'b':
                    out.append('\b');
                    break;
                case 'f':
                    out.append('\f');
                    break;
                case 'n':
                    out.append('\n');
                    break;
                case 'r':
                    out.append('\r');
                    break;
                case 't':
                    out.append('\t');
                    break;
                case 'u':
                    if (i + 4 > n) {
                        return -1;
                    }
                    int cp = 0;
                    for (int k = 0; k < 4; k++) {
                        int d = Character.digit(s.charAt(i + k), 16);
                        if (d < 0) {
                            return -1;
                        }
                        cp = (cp << 4) | d;
                    }
                    i += 4;
                    out.append((char) cp);
                    break;
                default:
                    return -1;
            }
        }
        return -1;
    }

    private static int skipWs(String s, int i) {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') {
                break;
            }
            i++;
        }
        return i;
    }

    private static long parseLong(String s, long def) {
        if (s == null) {
            return def;
        }
        String t = s.trim();
        if (t.length() == 0) {
            return def;
        }
        try {
            return Long.parseLong(t);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /* ---------------- 小工具 ---------------- */

    private static String cleanSha(String sha) {
        if (sha == null) {
            return "";
        }
        String s = sha.trim();
        return s.length() > MAX_SHA_LEN ? s.substring(0, MAX_SHA_LEN) : s;
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static void deleteQuietly(File f) {
        try {
            if (f != null && f.exists()) {
                f.delete();
            }
        } catch (Exception ignore) {
            // 清理临时文件失败不影响主流程
        }
    }

    private static String describe(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null || m.length() == 0 ? "" : "：" + m);
    }
}
