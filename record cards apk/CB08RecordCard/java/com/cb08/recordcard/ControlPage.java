package com.cb08.recordcard;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/** 控制页面：通过蓝牙控制录音卡的录音 / 暂停 / 继续 / 结束保存 */
public class ControlPage {

    private final Activity act;
    private final RecordCard card;
    private final View root;

    private final TextView tvBigState;
    private final TextView tvBigTime;
    private final TextView tvBigFile;
    private final TextView tvBigSize;
    private final Button btnStartRec;
    private final Button btnPauseRec;
    private final Button btnResumeRec;
    private final Button btnStopRec;
    private final TextView tvCtrlHint;
    private final Button btnGain1;
    private final Button btnGain2;
    private final Button btnGain3;
    private final Button btnSyncTime;
    private final Button btnQueryState;
    private final TextView tvCtrlLog;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final List<String> logs = new ArrayList<>();

    private boolean connected = false;
    private int recState = Protocol.REC_STATE_IDLE;
    private int gain = 0;
    private long lastSeconds = 0;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (connected && card.isReady() && !card.isDownloading()) {
                // 兼容会应答 3-20 的固件；本款 CB08 不应答，状态由录音音频流驱动
                card.getRecordState();
                card.getRecordInfo();   // 3-21：录音时长与体积，失败时回退本地计时
            }
            h.postDelayed(this, 3000L);
        }
    };

    public ControlPage(Activity act, final RecordCard card) {
        this.act = act;
        this.card = card;
        this.root = LayoutInflater.from(act).inflate(R.layout.page_control, null, false);

        tvBigState = root.findViewById(R.id.tvBigState);
        tvBigTime = root.findViewById(R.id.tvBigTime);
        tvBigFile = root.findViewById(R.id.tvBigFile);
        tvBigSize = root.findViewById(R.id.tvBigSize);
        btnStartRec = root.findViewById(R.id.btnStartRec);
        btnPauseRec = root.findViewById(R.id.btnPauseRec);
        btnResumeRec = root.findViewById(R.id.btnResumeRec);
        btnStopRec = root.findViewById(R.id.btnStopRec);
        tvCtrlHint = root.findViewById(R.id.tvCtrlHint);
        btnGain1 = root.findViewById(R.id.btnGain1);
        btnGain2 = root.findViewById(R.id.btnGain2);
        btnGain3 = root.findViewById(R.id.btnGain3);
        btnSyncTime = root.findViewById(R.id.btnSyncTime);
        btnQueryState = root.findViewById(R.id.btnQueryState);
        tvCtrlLog = root.findViewById(R.id.tvCtrlLog);

        btnStartRec.setOnClickListener(v -> {
            card.startRecord();
            appendLog("→ 开始录音 (3-1)");
            h.postDelayed(() -> card.getRecordState(), 400);
        });
        btnPauseRec.setOnClickListener(v -> {
            card.pauseRecord();
            appendLog("→ 暂停录音 (3-5)");
            h.postDelayed(() -> card.getRecordState(), 400);
        });
        btnResumeRec.setOnClickListener(v -> {
            card.resumeRecord();
            appendLog("→ 继续录音 (3-7)");
            h.postDelayed(() -> card.getRecordState(), 400);
        });
        btnStopRec.setOnClickListener(v -> {
            card.saveRecord();
            appendLog("→ 结束并保存 (3-3)");
            h.postDelayed(() -> card.getRecordState(), 500);
        });
        btnGain1.setOnClickListener(v -> setGain(1));
        btnGain2.setOnClickListener(v -> setGain(2));
        btnGain3.setOnClickListener(v -> setGain(3));
        btnSyncTime.setOnClickListener(v -> {
            card.syncTime();
            appendLog("→ 同步时间 (TYPE=0 CMD=0)");
        });
        btnQueryState.setOnClickListener(v -> {
            card.refreshAll();
            appendLog("→ 查询设备状态");
        });

        updateButtons();
        h.postDelayed(ticker, 1000L);
    }

    public View root() {
        return root;
    }

    public void stopTicker() {
        h.removeCallbacks(ticker);
    }

    private void setGain(int g) {
        card.setGain(g);
        appendLog("→ 设置增益为 " + g + " (3-27)");
    }

    /* ---------------- 状态更新 ---------------- */

    public void onLinkState(int state) {
        connected = state == BleLink.ST_CONNECTED;
        if (!connected) {
            recState = Protocol.REC_STATE_IDLE;
            gain = 0;
            tvBigState.setText("未连接");
            tvBigState.setTextColor(color(R.color.text_sub));
            tvBigState.setBackgroundResource(R.drawable.bg_chip);
            tvBigTime.setText("00:00:00");
            tvBigFile.setText("--");
            tvBigSize.setText("");
            tvCtrlHint.setText("请先到「状态」页面扫描并连接录音卡。");
        } else {
            tvCtrlHint.setText("已连接设备，可直接控制录音。");
            // 已连接：大状态按当前录音状态显示（部分固件不响应 3-20，不能停留在「未连接」）
            showRecordState();
        }
        updateGainButtons();
        updateButtons();
    }

    public void onReady() {
        connected = true;
        tvCtrlHint.setText("已连接设备，可直接控制录音。");
        showRecordState();
        updateGainButtons();
        updateButtons();
    }

    private void showRecordState() {
        switch (recState) {
            case Protocol.REC_STATE_RECORDING:
                tvBigState.setText("录音中");
                tvBigState.setTextColor(color(R.color.danger));
                tvBigState.setBackgroundResource(R.drawable.bg_pill_rec);
                break;
            case Protocol.REC_STATE_PAUSED:
                tvBigState.setText("已暂停");
                tvBigState.setTextColor(color(R.color.warn));
                tvBigState.setBackgroundResource(R.drawable.bg_pill_warn);
                break;
            default:
                tvBigState.setText("未录音");
                tvBigState.setTextColor(color(R.color.text_sub));
                tvBigState.setBackgroundResource(R.drawable.bg_chip);
                break;
        }
    }

    public void onRecordState(int state) {
        recState = state;
        showRecordState();
        if (recState == Protocol.REC_STATE_IDLE && lastSeconds != 0) {
            lastSeconds = 0;
            tvBigTime.setText("00:00:00");
            tvBigSize.setText("");
        }
        updateButtons();
    }

    public void onRecordInfo(long seconds, long size) {
        lastSeconds = seconds;
        tvBigTime.setText(Protocol.formatDuration(seconds));
        tvBigSize.setText(size > 0 ? "已接收音频流 " + Protocol.formatSize(size) : "");
    }

    public void onRecordFileName(String name) {
        tvBigFile.setText(name == null || name.length() == 0 ? "--" : name);
    }

    public void onGain(int g) {
        gain = g;
        updateGainButtons();
    }

    private void updateGainButtons() {
        styleGain(btnGain1, gain == 1);
        styleGain(btnGain2, gain == 2);
        styleGain(btnGain3, gain == 3);
    }

    private void styleGain(Button b, boolean selected) {
        b.setBackgroundResource(selected ? R.drawable.btn_primary : R.drawable.btn_ghost);
        b.setTextColor(selected ? color(R.color.white) : color(R.color.brand));
    }

    private void updateButtons() {
        boolean r = connected && card.isReady();
        btnStartRec.setEnabled(r && recState != Protocol.REC_STATE_RECORDING
                && recState != Protocol.REC_STATE_PAUSED);
        btnPauseRec.setEnabled(r && recState == Protocol.REC_STATE_RECORDING);
        btnResumeRec.setEnabled(r && recState == Protocol.REC_STATE_PAUSED);
        btnStopRec.setEnabled(r && (recState == Protocol.REC_STATE_RECORDING
                || recState == Protocol.REC_STATE_PAUSED));
        btnGain1.setEnabled(r);
        btnGain2.setEnabled(r);
        btnGain3.setEnabled(r);
        btnSyncTime.setEnabled(r);
        btnQueryState.setEnabled(r);
    }

    public void appendLog(String line) {
        logs.add(line);
        while (logs.size() > 20) {
            logs.remove(0);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = logs.size() - 1; i >= 0; i--) {
            sb.append(logs.get(i)).append('\n');
        }
        tvCtrlLog.setText(sb.toString().trim());
    }

    private int color(int res) {
        return act.getResources().getColor(res, act.getTheme());
    }

    public void toast(String msg) {
        Toast.makeText(act, msg, Toast.LENGTH_SHORT).show();
    }
}
