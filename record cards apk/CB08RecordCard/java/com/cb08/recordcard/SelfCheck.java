package com.cb08.recordcard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 「一键体检」的纯逻辑聚合与报告格式化：真正的权限/BLE/网络探针由调用方注入结果。
 *
 * 把「怎么汇总、怎么排版」单独抽出来，是为了让报告格式在 JVM 里可回归测试，
 * 同时保证任何 null 输入都不会让体检页崩溃（NPE 只会让用户看到白屏）。
 */
public final class SelfCheck {

    /** 报告标题（首行） */
    public static final String TITLE = "CB08 录音卡 App 一键体检报告";

    private SelfCheck() {
    }

    /** 单项检查结果。 */
    public static final class Check {
        public final String name;
        public final boolean ok;
        public final String detail;

        public Check(String name, boolean ok, String detail) {
            this.name = name;
            this.ok = ok;
            this.detail = detail;
        }
    }

    /** 聚合后的体检报告。字段只读，toText() 可直接复制给用户/客服。 */
    public static final class Report {
        /** 实际参与统计的检查项（已过滤 null 项） */
        public final List<Check> checks;
        public final int pass;
        public final int fail;
        /** 失败数为 0 即全部通过（空报告也视为全部通过） */
        public final boolean allOk;

        private Report(List<Check> list) {
            this.checks = Collections.unmodifiableList(list);
            int p = 0;
            int f = 0;
            for (int i = 0; i < list.size(); i++) {
                Check c = list.get(i);
                if (c.ok) {
                    p++;
                } else {
                    f++;
                }
            }
            this.pass = p;
            this.fail = f;
            this.allOk = f == 0;
        }

        /**
         * 多行报告文本：
         * 标题 + 每项「✅/❌ 名称：详情」+ 结尾「共 N 项，通过 X，失败 Y」。
         */
        public String toText() {
            StringBuilder sb = new StringBuilder(64 + checks.size() * 48);
            sb.append(TITLE).append('\n');
            for (int i = 0; i < checks.size(); i++) {
                Check c = checks.get(i);
                sb.append(c.ok ? "✅ " : "❌ ").append(safeName(c.name));
                String d = c.detail;
                if (d != null && d.length() > 0) {
                    sb.append('：').append(d);
                }
                sb.append('\n');
            }
            sb.append("共 ").append(checks.size())
                    .append(" 项，通过 ").append(pass)
                    .append("，失败 ").append(fail);
            return sb.toString();
        }
    }

    /**
     * 聚合检查项。null / 空列表安全；列表中的 null 项直接跳过（无法判定，不参与统计）。
     */
    public static Report of(List<Check> checks) {
        List<Check> copy = new ArrayList<Check>();
        if (checks != null) {
            for (int i = 0; i < checks.size(); i++) {
                Check c = checks.get(i);
                if (c != null) {
                    copy.add(c);
                }
            }
        }
        return new Report(copy);
    }

    private static String safeName(String name) {
        return name == null || name.length() == 0 ? "(未命名)" : name;
    }
}
