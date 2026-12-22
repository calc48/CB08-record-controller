package com.cb08.recordcard;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 友好错误页：应用发生未捕获异常时由 {@link CrashHandler} 拉起。
 *
 * 跑在独立进程 `:crash`（Manifest 里 android:process=":crash"），
 * 主进程 UI 线程即使已崩溃，这里依然能正常显示，不会白屏或直接闪退。
 */
public class CrashActivity extends Activity {

    public static final String EXTRA_MESSAGE = "message";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final String msg = getIntent() == null ? "" : getIntent().getStringExtra(EXTRA_MESSAGE);

        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ScrollView sc = new ScrollView(this);
        sc.setBackgroundColor(Color.parseColor("#F5F6F8"));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("应用遇到了问题");
        title.setTextSize(20);
        title.setTextColor(Color.parseColor("#1F2937"));
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        box.addView(title);

        TextView sub = new TextView(this);
        sub.setText("已记录崩溃日志，录音卡与已下载文件不受影响。"
                + "你可以复制日志发给开发者，或重启应用继续使用。");
        sub.setTextSize(13);
        sub.setTextColor(Color.parseColor("#6B7280"));
        sub.setPadding(0, pad / 2, 0, pad / 2);
        box.addView(sub);

        TextView detail = new TextView(this);
        detail.setText(msg == null || msg.length() == 0 ? "未知错误" : msg);
        detail.setTextSize(12);
        detail.setTextColor(Color.parseColor("#B91C1C"));
        detail.setPadding(0, pad / 2, 0, pad / 2);
        box.addView(detail);

        Button copy = new Button(this);
        copy.setText("复制日志");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyLog();
            }
        });
        box.addView(copy, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button restart = new Button(this);
        restart.setText("重启应用");
        restart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(CrashActivity.this, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    startActivity(i);
                } catch (Throwable ignored) {
                }
                finish();
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });
        box.addView(restart, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button close = new Button(this);
        close.setText("关闭");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });
        box.addView(close, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView where = new TextView(this);
        where.setText(footer());
        where.setTextSize(11);
        where.setTextColor(Color.parseColor("#9CA3AF"));
        where.setPadding(0, pad, 0, 0);
        box.addView(where);

        sc.addView(box);
        setContentView(sc);
    }

    private void copyLog() {
        try {
            String log = LogStore.tail(this, 8000);
            if (log == null || log.length() == 0) {
                Toast.makeText(this, "没有日志可复制", Toast.LENGTH_SHORT).show();
                return;
            }
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                Toast.makeText(this, "剪贴板不可用", Toast.LENGTH_SHORT).show();
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("CB08 crash", log));
            Toast.makeText(this, "日志已复制（" + log.length() + " 字）", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** 结语：日志里已带时间与设备信息，方便开发者定位 */
    private String footer() {
        return "日志位置：\n" + LogStore.location(this);
    }
}
