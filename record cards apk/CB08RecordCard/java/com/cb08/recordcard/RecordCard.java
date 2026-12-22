package com.cb08.recordcard;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 录音卡业务层：在 {@link BleLink} 之上实现请求/应答、文件列表累积、
 * 文件下载会话与录音控制。所有回调均在主线程。
 */
public class RecordCard implements BleLink.Listener {

    public interface Listener {
        void onLinkState(int state, String message);

        void onDeviceFound(DeviceInfo info);

        void onScanFinished();

        void onReady();

        void onRssi(int rssi);

        void onLog(String message);

        void onBattery(int level, boolean charging);

        void onCapacity(long remainKB, long totalKB);

        void onFirmware(String version);

        void onAuth(String code);

        void onRecordState(int state);

        void onRecordInfo(long seconds, long currentSize);

        void onRecordFileName(String name);

        void onGain(int gain);

        void onFileList(List<FileEntry> files, boolean complete);

        void onFilesBusy(boolean busy, String message);

        void onDeleteResult(boolean ok, String message);

        void onDownloadStart(FileEntry entry, String requestName, long estimatedBytes);

        void onDownloadProgress(String name, long received, long estimated, int percent, String phase);

        void onDownloadFinished(String name, String savedPath, long bytes, boolean riffWav);

        void onDownloadFailed(String name, String reason);

        void onToast(String message);
    }

    /* ---------------- 内部请求登记 ---------------- */

    private interface Resp {
        void onData(byte[] payload);

        void onTimeout();
    }

    private static class Pending {
        Resp cb;
        Runnable timeout;
    }

    private final Context appContext;
    private final Listener l;
    private final BleLink ble;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Map<Integer, Pending> pending = new HashMap<>();

    private int seq = 0;

    /* 文件列表 */
    private final List<FileEntry> entries = new ArrayList<>();
    private boolean listActive = false;
    private Runnable listIdle;
    /** 列表请求世代令牌：迟到的列表帧/旧兜底不能污染或提前结束新请求（FIX-5） */
    private int listGeneration = 0;
    /** 6 秒列表兜底：必须存成字段才能被 finishList/断连/release 取消（FIX-5） */
    private Runnable listTimeout;

    /**
     * 录音状态机。
     * 本款 CB08 固件**不回应** TYPE=3 的 3-20/3-22/3-24/3-26 查询，
     * 只会在开始录音后推送：
     *   AE23 TYPE=1 CMD=0  本次录音文件名
     *   AE22 TYPE=1 CMD=1  实时音频数据（约 12 帧/秒、160B/帧）
     * 因此录音状态只能从这两类帧推断，时长用本地计时器。
     */
    private int recState = Protocol.REC_STATE_IDLE;
    /** 当前录音段的起始时刻；0 = 计时处于暂停中 */
    private long recStartedAt = 0;
    /** 已结算的录音时长（毫秒，不含当前段）——保证暂停时间不计入时长 */
    private long recAccumulatedMs = 0;
    private long streamedBytes = 0;
    private long audioFrames = 0;
    private Runnable recTicker;
    private Runnable streamWatchdog;
    /** 暂停请求发出的时刻；0 = 当前不在暂停态 */
    private long pausedAt = 0;
    /**
     * 暂停后仍可能收到少量在途音频帧，给一个宽限期避免被误判成「仍在录音」。
     * 超过宽限仍在推流，才认为设备没有真正执行暂停。
     */
    private static final long PAUSE_GRACE_MS = 1500L;
    /** 点「继续」后等待音频流恢复的宽限期；超时说明设备没执行继续 */
    private static final long RESUME_GRACE_MS = 2500L;
    private boolean awaitingResume = false;
    private long framesSinceResume = 0;
    private Runnable resumeWatchdog;
    /** 设备是否会应答 3-20/3-22；会应答则用设备值，否则用本地推断 */
    private boolean deviceReportsState = false;
    private boolean deviceReportsTime = false;
    /** 最近一次收到 3-22 的时刻；超过 4 秒没收到就回退到本地计时，避免时间卡死 */
    private long lastDeviceTimeAt = 0;
    /** 音频流静默多久判定为录音结束 */
    private static final long STREAM_IDLE_STOP_MS = 3000L;

    private final Runnable listReload = new Runnable() {
        @Override
        public void run() {
            if (ble.isReady()) {
                loadFiles();
            }
        }
    };

    /* 下载会话 */
    private Download dl;
    /** Activity 已销毁：所有异步回调不再触碰 UI（C-02） */
    private volatile boolean released = false;
    /** MTU 不足时是否已提示过「断开重连重新协商」（用于第二次起改提示 USB，FIX-6） */
    private boolean mtuReconnectHinted = false;

    public RecordCard(Context ctx, Listener listener) {
        this.appContext = ctx.getApplicationContext();
        this.l = listener;
        this.ble = new BleLink(ctx, this);
    }

    public BleLink ble() {
        return ble;
    }

    public boolean isReady() {
        return ble.isReady();
    }

    public int getMtu() {
        return ble.getMtu();
    }

    public List<FileEntry> getEntries() {
        return new ArrayList<>(entries);
    }

    public boolean isDownloading() {
        return dl != null;
    }

    /* ---------------- BleLink.Listener ---------------- */

    @Override
    public void onState(int state, String message) {
        // FIX-1：只有真正的「连接断开」才做清理。
        // 扫描停止/扫描失败/蓝牙未开启等 ST_IDLE 不再被误判为断连，
        // 否则 GATT 其实还连着（isReady() 仍 true）却清空文件列表、abortDownload、计时归零。
        if (state == BleLink.ST_DISCONNECTED) {
            if (!released) {
                l.onLinkState(state, message);
            }
            cleanupAfterLinkLost();
            return;
        }
        if (released) {
            return; // 已释放：不再回调 UI（FIX-2）
        }
        l.onLinkState(state, message);
    }

    /** 真正断连（或页面销毁）后的统一资源清理；仅在真实断连分支调用（FIX-1） */
    private void cleanupAfterLinkLost() {
        cancelAllPending();
        if (dl != null) {
            abortDownload("连接已断开");
        }
        listActive = false;
        listGeneration++; // 作废进行中的列表请求，迟到帧不再计入（FIX-5）
        cancelListIdle();
        cancelListTimeout();
        // 断开后录音状态归零，避免界面停留在「录音中」
        recState = Protocol.REC_STATE_IDLE;
        timerReset();
        pausedAt = 0;
        awaitingResume = false;
        stopRecTicker();
        cancelStreamWatchdog();
        if (resumeWatchdog != null) {
            h.removeCallbacks(resumeWatchdog);
        }
        h.removeCallbacks(listReload);
    }

    @Override
    public void onDeviceFound(DeviceInfo info) {
        l.onDeviceFound(info);
    }

    @Override
    public void onScanFinished() {
        l.onScanFinished();
    }

    @Override
    public void onReady(int mtu) {
        // FIX-2：连接成功必须复位 released。否则用户在状态页断开过（旧实现走 release()）
        // 之后再次连接，Download.succeed()/fail() 永远被 released 拦掉：
        // 单文件永远卡在“下载中”、批量 onDownloadFinished 不来、前台通知常驻。
        released = false;
        l.onReady();
        log("连接就绪，MTU=" + mtu);
        refreshAll();
    }

    @Override
    public void onRssi(int rssi) {
        l.onRssi(rssi);
    }

    @Override
    public void onLog(String message) {
        l.onLog(message);
    }

    @Override
    public void onFrame(int source, byte[] payload) {
        if (payload.length < 1) {
            return;
        }
        final int type = payload[0] & 0xFF;
        final int cmd = payload.length >= 2 ? (payload[1] & 0xFF) : -1;
        final byte[] p = payload.length > 2 ? Arrays.copyOfRange(payload, 2, payload.length) : new byte[0];

        // 实时音频数据帧量大（约 12 帧/秒），逐帧写日志会把主线程拖住导致界面无响应，
        // 这里只做统计与状态推断，不写日志。
        if (type == Protocol.TYPE_AUDIO && cmd == Protocol.A_AUDIO) {
            handleAudioFrame(source, cmd, p);
            return;
        }

        // 文件数据帧每片 244B：1MB 文件约 4300 帧，逐帧写日志会触发 4300 次日志视图
        // 重建与列表重绑，直接拖满主线程（S-01）。这里不写日志、不走 dispatch。
        if (type == Protocol.TYPE_FILE && cmd == Protocol.F_FILE_DATA) {
            if (dl != null) {
                dl.onData(p);
            }
            return;
        }

        // 授权码属于敏感信息，日志里不回显（M-07）
        if (type == Protocol.TYPE_CTRL && cmd == Protocol.C_AUTH_ACK) {
            log((source == BleLink.SRC_KEY ? "RX[AE23] " : "RX[AE22] ") + type + "-" + cmd
                    + " (" + p.length + "B) ****（授权码已隐藏）");
        } else {
            log((source == BleLink.SRC_KEY ? "RX[AE23] " : "RX[AE22] ") + type + "-" + cmd
                    + (p.length > 0 ? " (" + p.length + "B) " + Protocol.hex(p, 0, Math.min(p.length, 16)) : ""));
        }

        if (cmd < 0) {
            return; // 仅含 TYPE 的 ACK
        }

        switch (type) {
            case Protocol.TYPE_FILE:
                handleFileFrame(cmd, p);
                break;
            case Protocol.TYPE_REC:
                handleRecordFrame(source, cmd, p);
                break;
            case Protocol.TYPE_AUDIO:
                handleAudioFrame(source, cmd, p);
                break;
            default:
                break;
        }
        fire(type, cmd, p);
    }

    /* ---------------- 录音状态机（TYPE=1 驱动） ---------------- */

    private void handleAudioFrame(int source, int cmd, byte[] p) {
        switch (cmd) {
            case Protocol.A_START: {
                // Dev → App：本次录音文件名，收到即代表录音已开始
                String name = Protocol.utf8(p, 0, p.length);
                if (name.length() == 0) {
                    return;
                }
                if (recState == Protocol.REC_STATE_PAUSED) {
                    // 暂停期间重复收到的文件名帧不算新一次录音（真正的重开由 startRecord 先置为空闲）
                    log("已暂停，忽略重复的文件名帧：" + name);
                    return;
                }
                l.onRecordFileName(name);
                if (recState == Protocol.REC_STATE_RECORDING) {
                    // 录音中重复收到的文件名帧只更新文件名，不重置计时与流量统计
                    break;
                }
                streamedBytes = 0;
                audioFrames = 0;
                enterRecordState(Protocol.REC_STATE_RECORDING);
                l.onRecordInfo(0, 0);
                l.onToast("设备已开始录音：" + name);
                break;
            }
            case Protocol.A_AUDIO:
                streamedBytes += p.length;
                audioFrames++;
                if (recState == Protocol.REC_STATE_PAUSED) {
                    // 暂停期间不续期「静默即结束」看门狗，也不改状态：
                    // 设备暂停后还会有少量在途音频帧，不能据此判定仍在录音。
                    if (pausedAt > 0 && SystemClock.elapsedRealtime() - pausedAt > PAUSE_GRACE_MS) {
                        // 宽限期后仍在推流 → 设备其实没暂停，回退为录音中（继续累计，不含暂停时长）
                        log("暂停后仍收到音频流，判定设备未暂停，回退为录音中");
                        pausedAt = 0;
                        enterRecordState(Protocol.REC_STATE_RECORDING);
                    }
                    break;
                }
                if (recState != Protocol.REC_STATE_RECORDING) {
                    // 未收到文件名帧时（旧固件）用音频流判定
                    enterRecordState(Protocol.REC_STATE_RECORDING);
                }
                if (audioFrames == 1 || audioFrames % 300 == 0) {
                    log("实时音频流：" + audioFrames + " 帧 / " + Protocol.formatSize(streamedBytes));
                }
                if (awaitingResume) {
                    awaitingResume = false;
                    framesSinceResume++;
                    h.removeCallbacks(resumeWatchdog);
                }
                armStreamWatchdog();
                break;
            case Protocol.A_STATE: {
                int st = p.length >= 1 ? (p[0] & 0xFF) : -1;
                if (st == 0) {
                    enterRecordState(Protocol.REC_STATE_RECORDING);
                } else if (st == 1) {
                    enterRecordState(Protocol.REC_STATE_PAUSED);
                } else if (st == 2) {
                    stopRecording("设备已停止录音");
                }
                break;
            }
            default:
                break;
        }
    }

    private void enterRecordState(int newState) {
        int prev = recState;
        recState = newState;
        if (newState == Protocol.REC_STATE_RECORDING) {
            if (prev == Protocol.REC_STATE_IDLE) {
                timerReset();   // 新一次录音：计时归零
            }
            // 从暂停恢复时 recStartedAt 已为 0、recAccumulatedMs 保留，
            // 因此暂停期间的时间不会被计入时长
            timerStart();
            pausedAt = 0;
            startRecTicker();
            armStreamWatchdog();
        } else {
            // 结算当前段：暂停与空闲都不再累加时长
            timerPause();
            stopRecTicker();
            if (newState == Protocol.REC_STATE_PAUSED) {
                // 立刻推送冻结后的时长，避免显示值滞后最多 1 秒
                l.onRecordInfo(recordedSeconds(), streamedBytes);
            }
            // 暂停与空闲都不做「静默即结束」判定，避免暂停被误判成录音结束
            cancelStreamWatchdog();
            pausedAt = newState == Protocol.REC_STATE_PAUSED
                    ? SystemClock.elapsedRealtime() : 0;
            awaitingResume = false;
            if (resumeWatchdog != null) {
                h.removeCallbacks(resumeWatchdog);
            }
        }
        l.onRecordState(newState);
    }

    private void timerStart() {
        if (recStartedAt == 0) {
            recStartedAt = SystemClock.elapsedRealtime();
        }
    }

    /** 结算当前录音段并停表（暂停期间不计时） */
    private void timerPause() {
        if (recStartedAt > 0) {
            recAccumulatedMs += SystemClock.elapsedRealtime() - recStartedAt;
            recStartedAt = 0;
        }
    }

    private void timerReset() {
        recStartedAt = 0;
        recAccumulatedMs = 0;
    }

    /** 已录时长（秒），不含暂停时间 */
    private long recordedSeconds() {
        long ms = recAccumulatedMs;
        if (recState == Protocol.REC_STATE_RECORDING && recStartedAt > 0) {
            ms += SystemClock.elapsedRealtime() - recStartedAt;
        }
        return ms / 1000;
    }

    private void startRecTicker() {
        if (recTicker == null) {
            recTicker = new Runnable() {
                @Override
                public void run() {
                    // 4 秒内收到过设备时长就用设备的；否则回退本地计时，
                    // 避免「设备只应答一次 3-22 后停答」时进度条卡死在 00:00:00
                    boolean fresh = SystemClock.elapsedRealtime() - lastDeviceTimeAt < 4000L;
                    if (recState == Protocol.REC_STATE_RECORDING && !fresh) {
                        l.onRecordInfo(recordedSeconds(), streamedBytes);
                    }
                    h.postDelayed(this, 1000L);
                }
            };
        }
        h.removeCallbacks(recTicker);
        h.postDelayed(recTicker, 1000L);
    }

    private void stopRecTicker() {
        if (recTicker != null) {
            h.removeCallbacks(recTicker);
        }
    }

    private void armStreamWatchdog() {
        if (streamWatchdog == null) {
            streamWatchdog = new Runnable() {
                @Override
                public void run() {
                    if (recState == Protocol.REC_STATE_RECORDING) {
                        stopRecording("音频流已停止，录音结束");
                    }
                }
            };
        }
        h.removeCallbacks(streamWatchdog);
        h.postDelayed(streamWatchdog, STREAM_IDLE_STOP_MS);
    }

    private void cancelStreamWatchdog() {
        if (streamWatchdog != null) {
            h.removeCallbacks(streamWatchdog);
        }
    }

    /**
     * 点「继续」后设备若不恢复推流，不能判成录音结束，应退回暂停态。
     * 该看门狗(2.5s) 早于静默看门狗(3s) 触发，因此会先纠正状态。
     */
    private void armResumeWatchdog() {
        if (resumeWatchdog == null) {
            resumeWatchdog = new Runnable() {
                @Override
                public void run() {
                    if (!awaitingResume) {
                        return;
                    }
                    awaitingResume = false;
                    if (recState == Protocol.REC_STATE_RECORDING && framesSinceResume == 0) {
                        log("继续后无音频流恢复，回退为暂停态");
                        enterRecordState(Protocol.REC_STATE_PAUSED);
                        l.onToast("设备未继续录音，仍为暂停状态");
                    }
                }
            };
        }
        h.removeCallbacks(resumeWatchdog);
        h.postDelayed(resumeWatchdog, RESUME_GRACE_MS);
    }

    private void stopRecording(String why) {
        if (recState == Protocol.REC_STATE_IDLE) {
            return;
        }
        recState = Protocol.REC_STATE_IDLE;
        timerReset();
        pausedAt = 0;
        awaitingResume = false;
        stopRecTicker();
        cancelStreamWatchdog();
        if (resumeWatchdog != null) {
            h.removeCallbacks(resumeWatchdog);
        }
        l.onRecordState(Protocol.REC_STATE_IDLE);
        l.onRecordInfo(0, 0);
        if (why != null) {
            l.onToast(why);
        }
        // 设备落盘需要一点时间，随后刷新文件列表
        h.removeCallbacks(listReload);
        h.postDelayed(listReload, 1800L);
    }

    /* ---------------- 请求/应答 ---------------- */

    private static int key(int type, int cmd) {
        return (type << 8) | (cmd & 0xFF);
    }

    private void expect(int type, int cmd, Resp cb, long timeoutMs) {
        int k = key(type, cmd);
        cancelExpect(type, cmd);
        Pending q = new Pending();
        q.cb = cb;
        q.timeout = new Runnable() {
            @Override
            public void run() {
                Pending cur = pending.remove(key(type, cmd));
                if (cur != null) {
                    cur.cb.onTimeout();
                }
            }
        };
        pending.put(k, q);
        h.postDelayed(q.timeout, timeoutMs);
    }

    private void cancelExpect(int type, int cmd) {
        Pending q = pending.remove(key(type, cmd));
        if (q != null) {
            h.removeCallbacks(q.timeout);
        }
    }

    private void fire(int type, int cmd, byte[] p) {
        Pending q = pending.remove(key(type, cmd));
        if (q != null) {
            h.removeCallbacks(q.timeout);
            q.cb.onData(p);
        }
    }

    private void cancelAllPending() {
        for (Pending q : pending.values()) {
            h.removeCallbacks(q.timeout);
        }
        pending.clear();
    }

    /* ---------------- 发送 ---------------- */

    private boolean send(int type, int cmd, byte[] params) {
        if (!ble.isReady()) {
            l.onToast("设备未连接");
            return false;
        }
        return sendSilent(type, cmd, params);
    }

    /** 静默发送：未连接时不产生任何交互提示（清理/收尾路径使用，M-14） */
    private boolean sendSilent(int type, int cmd, byte[] params) {
        if (!ble.isReady()) {
            return false;
        }
        byte[] frame = Protocol.buildCmd(seq, type, cmd, params);
        seq = (seq + 1) & 0xFF;
        ble.write(frame);
        return true;
    }

    /** 2-2 导入请求需要 36B 整帧单写，要求 ATT_MTU ≥ 39 */
    public boolean canSingleWriteImport() {
        return ble.getMtu() >= (Protocol.IMPORT_FRAME_LEN + 3);
    }

    /* ---------------- 控制命令（TYPE=0） ---------------- */

    public void refreshAll() {
        if (!ble.isReady()) {
            return;
        }
        getBattery();
        getCapacity();
        getFirmware();
        getAuth();
        getRecordState();
        getRecordInfo();
        getGain();
        getCurrentFileName();
    }

    public void syncTime() {
        Calendar c = Calendar.getInstance();
        byte[] p = new byte[7];
        Protocol.writeLE16(p, 0, c.get(Calendar.YEAR));
        p[2] = (byte) (c.get(Calendar.MONTH) + 1);
        p[3] = (byte) c.get(Calendar.DAY_OF_MONTH);
        p[4] = (byte) c.get(Calendar.HOUR_OF_DAY);
        p[5] = (byte) c.get(Calendar.MINUTE);
        p[6] = (byte) c.get(Calendar.SECOND);
        if (send(Protocol.TYPE_CTRL, Protocol.C_SET_TIME, p)) {
            l.onToast("已下发同步时间命令");
        }
    }

    public void getBattery() {
        expect(Protocol.TYPE_CTRL, Protocol.C_BATTERY_ACK, new Resp() {
            @Override
            public void onData(byte[] p) {
                if (p.length >= 1) {
                    int v = p[0] & 0xFF;
                    boolean charging = v >= Protocol.BATTERY_CHARGING;
                    l.onBattery(charging ? 100 : Math.min(v, 100), charging);
                }
            }

            @Override
            public void onTimeout() {
                l.onLog("电量查询超时");
            }
        }, Protocol.CMD_TIMEOUT_MS);
        send(Protocol.TYPE_CTRL, Protocol.C_GET_BATTERY, null);
    }

    public void getCapacity() {
        expect(Protocol.TYPE_CTRL, Protocol.C_CAPACITY_ACK, new Resp() {
            @Override
            public void onData(byte[] p) {
                if (p.length >= 8) {
                    long remain = Protocol.readLE32(p, 0);
                    long total = Protocol.readLE32(p, 4);
                    l.onCapacity(remain, total);
                }
            }

            @Override
            public void onTimeout() {
                l.onLog("容量查询超时");
            }
        }, Protocol.CMD_TIMEOUT_MS);
        send(Protocol.TYPE_CTRL, Protocol.C_GET_CAPACITY, null);
    }

    public void getFirmware() {
        expect(Protocol.TYPE_CTRL, Protocol.C_FIRMWARE_ACK, new Resp() {
            @Override
            public void onData(byte[] p) {
                l.onFirmware(Protocol.ascii(p, 0, p.length));
            }

            @Override
            public void onTimeout() {
                l.onLog("固件版本查询超时");
            }
        }, Protocol.CMD_TIMEOUT_MS);
        send(Protocol.TYPE_CTRL, Protocol.C_GET_FIRMWARE, null);
    }

    public void getAuth() {
        expect(Protocol.TYPE_CTRL, Protocol.C_AUTH_ACK, new Resp() {
            @Override
            public void onData(byte[] p) {
                String s = Protocol.ascii(p, 0, p.length);
                if (s.length() == 0 && p.length > 0) {
                    s = Protocol.hex(p);
                }
                l.onAuth(s);
            }

            @Override
            public void onTimeout() {
                l.onLog("授权码查询超时");
            }
        }, Protocol.CMD_TIMEOUT_MS);
        send(Protocol.TYPE_CTRL, Protocol.C_GET_AUTH, null);
    }

    /* ---------------- 录音控制（TYPE=3） ---------------- */

    public void startRecord() {
        // 先清掉暂停态，保证设备随后推送的文件名帧一定会被识别为「开始录音」
        if (recState == Protocol.REC_STATE_PAUSED) {
            enterRecordState(Protocol.REC_STATE_IDLE);
        }
        send(Protocol.TYPE_REC, Protocol.R_START, null);
    }

    /**
     * 暂停。本固件不回复 3-6 结果，因此本地先行置为暂停态；
     * 若设备实际未暂停，音频流会继续，重新进入录音态。
     */
    public void pauseRecord() {
        send(Protocol.TYPE_REC, Protocol.R_PAUSE, null);
        if (recState == Protocol.REC_STATE_RECORDING) {
            enterRecordState(Protocol.REC_STATE_PAUSED);
        }
    }

    public void resumeRecord() {
        send(Protocol.TYPE_REC, Protocol.R_RESUME, null);
        if (recState == Protocol.REC_STATE_PAUSED) {
            framesSinceResume = 0;
            awaitingResume = true;
            enterRecordState(Protocol.REC_STATE_RECORDING);
            armResumeWatchdog();
        }
    }

    /** 结束并保存：不等待应答，本地立即回到空闲态并延迟刷新文件列表 */
    public void saveRecord() {
        boolean wasActive = recState != Protocol.REC_STATE_IDLE;
        send(Protocol.TYPE_REC, Protocol.R_SAVE, null);
        if (wasActive) {
            recState = Protocol.REC_STATE_IDLE;
            timerReset();
            pausedAt = 0;
            awaitingResume = false;
            stopRecTicker();
            cancelStreamWatchdog();
            if (resumeWatchdog != null) {
                h.removeCallbacks(resumeWatchdog);
            }
            l.onRecordState(Protocol.REC_STATE_IDLE);
            l.onRecordInfo(0, 0);
            l.onToast("已发送结束命令，设备正在保存…");
            h.removeCallbacks(listReload);
            h.postDelayed(listReload, 2000L);
        }
    }

    public void getRecordState() {
        send(Protocol.TYPE_REC, Protocol.R_REQ_STATE, null);
    }

    public void getRecordInfo() {
        send(Protocol.TYPE_REC, Protocol.R_REQ_TIME, null);
    }

    public void getCurrentFileName() {
        send(Protocol.TYPE_REC, Protocol.R_REQ_NAME, null);
    }

    public void getGain() {
        send(Protocol.TYPE_REC, Protocol.R_REQ_GAIN, null);
    }

    public void setGain(int gain) {
        if (gain < 1 || gain > 3) {
            return;
        }
        send(Protocol.TYPE_REC, Protocol.R_REQ_SET_GAIN, new byte[]{(byte) gain});
    }

    private void handleRecordFrame(int source, int cmd, byte[] p) {
        switch (cmd) {
            case Protocol.R_START:
                result(toastMsg("开始录音", p), p);
                break;
            case Protocol.R_SAVE: {
                boolean ok = result(toastMsg("结束并保存", p), p);
                if (ok) {
                    stopRecording(null);
                }
                break;
            }
            case Protocol.R_PAUSE:
                if (result(toastMsg("暂停录音", p), p) && recState == Protocol.REC_STATE_RECORDING) {
                    enterRecordState(Protocol.REC_STATE_PAUSED);
                }
                break;
            case Protocol.R_RESUME:
                if (result(toastMsg("继续录音", p), p) && recState == Protocol.REC_STATE_PAUSED) {
                    enterRecordState(Protocol.REC_STATE_RECORDING);
                }
                break;
            case Protocol.R_GET_STATE:
                if (p.length >= 1) {
                    int st = p[0] & 0xFF;
                    deviceReportsState = true;
                    if (st == Protocol.REC_STATE_RECORDING && recState == Protocol.REC_STATE_PAUSED) {
                        // 实测：本固件暂停后 3-20 仍报 01（录音中），时长却已冻结。
                        // 以「暂停」为准，避免每次轮询把界面翻回录音中；
                        // 若暂停实际没生效，在途音频帧会按 PAUSE_GRACE_MS 把它纠回录音态。
                        break;
                    }
                    enterRecordState(st);
                }
                break;
            case Protocol.R_GET_TIME:
                if (p.length >= 6) {
                    long sec = Protocol.readLE16(p, 0);
                    long size = Protocol.readLE32(p, 2);
                    deviceReportsTime = true;
                    lastDeviceTimeAt = SystemClock.elapsedRealtime();
                    // 设备时长是权威值：偏差超过 2 秒时用它校正本地基准，
                    // 这样设备停答后本地计时也能从正确的点继续
                    if (recState == Protocol.REC_STATE_RECORDING && sec > 0
                            && Math.abs(sec - recordedSeconds()) > 2) {
                        recAccumulatedMs = sec * 1000L;
                        recStartedAt = SystemClock.elapsedRealtime();
                    }
                    l.onRecordInfo(sec, size);
                }
                break;
            case Protocol.R_GET_NAME:
                l.onRecordFileName(Protocol.utf8(p, 0, p.length));
                break;
            case Protocol.R_GET_GAIN:
                if (p.length >= 1) {
                    l.onGain(p[0] & 0xFF);
                }
                break;
            case Protocol.R_SET_GAIN:
                if (p.length >= 1) {
                    int r = p[0] & 0xFF;
                    if (r == 0) {
                        l.onToast("增益设置成功");
                    } else {
                        l.onToast("增益设置失败");
                    }
                    getGain();
                }
                break;
            default:
                break;
        }
    }

    private String toastMsg(String action, byte[] p) {
        if (p.length >= 1) {
            int r = p[0] & 0xFF;
            return action + (r == Protocol.RESULT_OK ? "成功" : "失败（" + r + "）");
        }
        return action + "已下发";
    }

    private boolean result(String msg, byte[] p) {
        l.onToast(msg);
        if (p.length >= 1) {
            return (p[0] & 0xFF) == Protocol.RESULT_OK;
        }
        return true;
    }

    /* ---------------- 文件列表（TYPE=2） ---------------- */

    public void loadFiles() {
        if (!ble.isReady()) {
            l.onToast("设备未连接");
            return;
        }
        if (listActive) {
            // 单飞：连接后自动刷新、切 Tab、删除后 reload 可能同时触发，
            // 旧实现两路数据各自 add 会产生重复条目（FIX-5）
            log("文件列表请求已在进行中，忽略本次重复刷新");
            return;
        }
        listGeneration++;
        final int gen = listGeneration;
        entries.clear();
        l.onFileList(getEntries(), false);
        l.onFilesBusy(true, "正在获取设备文件列表…");
        listActive = true;
        cancelListIdle();
        listIdle = new Runnable() {
            @Override
            public void run() {
                // 兼容不发送 CMD=18 的旧固件
                finishList();
            }
        };
        refreshListIdle();
        send(Protocol.TYPE_FILE, Protocol.F_LIST, null);
        // 列表请求本身无应答，超时兜底。
        // 存成字段并在 finishList/断连/release 里取消，否则旧请求的 6s 兜底会提前结束新请求（FIX-5）
        cancelListTimeout();
        listTimeout = new Runnable() {
            @Override
            public void run() {
                if (listActive && listGeneration == gen && entries.isEmpty()) {
                    finishList();
                }
            }
        };
        h.postDelayed(listTimeout, Protocol.LIST_TIMEOUT_MS);
    }

    private void cancelListTimeout() {
        if (listTimeout != null) {
            h.removeCallbacks(listTimeout);
            listTimeout = null;
        }
    }

    private void refreshListIdle() {
        if (listIdle != null) {
            h.removeCallbacks(listIdle);
            h.postDelayed(listIdle, Protocol.LIST_IDLE_MS);
        }
    }

    private void cancelListIdle() {
        if (listIdle != null) {
            h.removeCallbacks(listIdle);
        }
    }

    private void finishList() {
        if (!listActive) {
            return;
        }
        listActive = false;
        listGeneration++; // 作废本次请求世代：其后的迟到列表帧不再计入（FIX-5）
        cancelListIdle();
        cancelListTimeout();
        l.onFilesBusy(false, "");
        l.onFileList(getEntries(), true);
        verifyPendingDelete();
    }

    /** 删除后设备未应答时，靠重读列表核对结果（S-03 的反向兜底） */
    private FileEntry pendingDelete;
    private boolean pendingDeleteAll;

    public void deleteEntry(final FileEntry e) {
        if (e.raw == null) {
            l.onDeleteResult(false, "文件记录无效");
            return;
        }
        pendingDeleteAll = false;
        sendDelete(e);
    }

    /**
     * 2-8 删除单个文件：按协议 V1.0 原样回传列表里的 28 字节条目。
     *
     * 实测本机固件 V1.0.0 对该命令恒回 2-13 = 01（失败）。已排除的可能：
     * 报文格式（20B 截断名 / 24B 完整名 / 仅 time+size / 带 count 前缀 / 序号等
     * 9 种载荷均为 01 或完全无应答）、最近录音保护（断连重连后删旧文件同样 01）、
     * 数据长度不足（8B 以下连应答都没有）、2-9 全删（无应答且列表不变）。
     * 帧字节与设备返回的列表条目逐字节一致，与官方协议文档及两个公开实现一致。
     * 因此不再猜测格式，按协议发送；失败时如实说明并给出可行出口。
     */
    private void sendDelete(final FileEntry e) {
        expect(Protocol.TYPE_FILE, Protocol.F_DELETE_ACK, new Resp() {
            @Override
            public void onData(byte[] p) {
                int r = p.length >= 1 ? (p[0] & 0xFF) : 0;
                boolean ok = r == 0;
                l.onDeleteResult(ok, ok ? "已删除 " + e.displayName() : deleteFailHint(r));
                if (ok) {
                    removeLocal(e);
                }
                // 无论成败都以设备列表为准刷新一次，避免界面与设备不一致
                h.removeCallbacks(listReload);
                h.postDelayed(listReload, ok ? 400L : 900L);
            }

            @Override
            public void onTimeout() {
                // 旧固件可能不回 2-13：不假定成功，改为重读列表核对
                log("删除命令无应答，改为重读列表核对结果");
                pendingDelete = e;
                h.removeCallbacks(listReload);
                h.postDelayed(listReload, 300L);
            }
        }, Protocol.CMD_TIMEOUT_MS);
        send(Protocol.TYPE_FILE, Protocol.F_DELETE, e.raw);
    }

    private static String deleteFailHint(int r) {
        if (r == 1) {
            // 提示要短，Toast 太长会被截断；详细结论写在使用说明里
            return "该固件不支持删除单个文件：可「清空设备文件」，或磁吸 USB 连电脑管理";
        }
        return "删除失败（返回码 " + r + "），请刷新列表后重试";
    }

    /** 列表刷新完成后核对「未应答的删除操作」是否真的生效 */
    private void verifyPendingDelete() {
        if (pendingDelete != null) {
            FileEntry e = pendingDelete;
            pendingDelete = null;
            boolean still = containsEntry(e);
            l.onDeleteResult(!still, still
                    ? "设备未确认删除，文件仍在（" + e.displayName() + "）。请重试或到录音卡本机删除。"
                    : "已删除 " + e.displayName() + "（设备未应答，已按列表核对）");
            if (!still) {
                removeLocal(e);
            }
            return;
        }
        if (pendingDeleteAll) {
            pendingDeleteAll = false;
            boolean empty = entries.isEmpty();
            l.onDeleteResult(empty, empty
                    ? "已清空设备内全部录音（设备未应答，已按列表核对）"
                    : "设备未确认清空，仍剩 " + entries.size() + " 个文件。请重试或到录音卡本机删除。");
        }
    }

    private boolean containsEntry(FileEntry e) {
        for (FileEntry x : entries) {
            if (x.raw != null && e.raw != null && Arrays.equals(x.raw, e.raw)) {
                return true;
            }
            if (x.time == e.time && x.size == e.size && x.rawName.equals(e.rawName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按 raw 原始 28B 字节去重后追加（FIX-5）。
     * 旧固件可能重发同一批列表帧，raw 相同即同一条；raw 缺失时退化为 time+size+name 比较。
     */
    private boolean addEntryUnique(FileEntry e) {
        if (e == null) {
            return false;
        }
        for (FileEntry x : entries) {
            if (x.raw != null && e.raw != null) {
                if (Arrays.equals(x.raw, e.raw)) {
                    return false;
                }
            } else if (x.time == e.time && x.size == e.size && x.rawName.equals(e.rawName)) {
                return false;
            }
        }
        entries.add(e);
        return true;
    }

    public void deleteAll() {
        pendingDelete = null;
        expect(Protocol.TYPE_FILE, Protocol.F_DELETE_ALL_ACK, new Resp() {
            @Override
            public void onData(byte[] p) {
                int r = p.length >= 1 ? (p[0] & 0xFF) : 0;
                boolean ok = r == 0;
                l.onDeleteResult(ok, ok ? "已清空设备内全部录音"
                        : "清空失败（返回码 " + r + "）。请刷新列表核对后重试。");
                if (ok) {
                    entries.clear();
                    l.onFileList(getEntries(), true);
                }
                h.removeCallbacks(listReload);
                h.postDelayed(listReload, ok ? 400L : 900L);
            }

            @Override
            public void onTimeout() {
                // 旧固件可能不回 2-10：不假定失败，重读列表按实际结果判定
                log("清空命令无应答，改为重读列表核对结果");
                pendingDeleteAll = true;
                h.removeCallbacks(listReload);
                h.postDelayed(listReload, 300L);
            }
        }, Protocol.CMD_TIMEOUT_MS);
        send(Protocol.TYPE_FILE, Protocol.F_DELETE_ALL, null);
    }

    private void removeLocal(FileEntry e) {
        for (int i = 0; i < entries.size(); i++) {
            FileEntry x = entries.get(i);
            if (x.raw != null && e.raw != null && Arrays.equals(x.raw, e.raw)) {
                entries.remove(i);
                break;
            }
        }
        l.onFileList(getEntries(), true);
    }

    private void handleFileFrame(int cmd, byte[] p) {
        switch (cmd) {
            case Protocol.F_LIST_DATA:
                if (!listActive) {
                    log("忽略迟到的列表帧（没有进行中的列表请求）");
                    break;
                }
                if (p.length >= 4) {
                    long count = Protocol.readBE32(p, 0);
                    int n = (int) Math.min(count, (p.length - 4) / Protocol.ENTRY_LEN);
                    int added = 0;
                    for (int i = 0; i < n; i++) {
                        if (addEntryUnique(FileEntry.parse(p, 4 + i * Protocol.ENTRY_LEN))) {
                            added++;
                        }
                    }
                    log("列表帧：count=" + count + "，本帧新增 " + added + "，累计 " + entries.size() + " 条");
                    l.onFileList(getEntries(), false);
                    refreshListIdle();
                }
                break;
            case Protocol.F_LIST_DONE:
                finishList();
                break;
            case Protocol.F_IMPORT_BEGIN:
                if (dl != null) {
                    dl.onBegin(Protocol.utf8(p, 0, p.length));
                }
                break;
            case Protocol.F_FILE_DATA:
                if (dl != null) {
                    dl.onData(p);
                }
                break;
            case Protocol.F_IMPORT_END:
                if (dl != null) {
                    dl.onEnd(p.length >= 1 ? (p[0] & 0xFF) : Protocol.END_OTHER);
                }
                break;
            default:
                break;
        }
    }

    /* ---------------- 文件下载（CMD 2-2 会话） ---------------- */

    public void download(FileEntry entry) {
        if (!ble.isReady()) {
            l.onToast("设备未连接");
            return;
        }
        if (entry == null) {
            return;
        }
        if (dl != null) {
            l.onToast("已有下载任务在进行中");
            return;
        }
        if (!canSingleWriteImport()) {
            // FIX-6：区分「还没协商过 → 断开重连再协商」与「协商后仍不足 → 只能改用 USB」，
            // 旧文案一律让用户重连，但重连后 MTU 仍是 23 时用户没有可行出口
            String hint;
            if (!ble.isMtuNegotiated() && !mtuReconnectHinted) {
                mtuReconnectHinted = true;
                hint = "当前 MTU=" + ble.getMtu() + "，小于 39。2-2 请求必须一次写入完整 36 字节帧，"
                        + "请断开连接后重新连接，让手机与录音卡重新协商 MTU 再试。";
            } else {
                hint = "本机与录音卡无法协商到下载所需 MTU（当前 " + ble.getMtu() + "，需要 ≥39，"
                        + (ble.isMtuResultKnown() ? "已协商但不足" : "协商未成功")
                        + "）。请改用磁吸 USB 连接电脑导入。";
            }
            log("MTU 不足，取消下载：" + hint);
            l.onDownloadFailed(entry.displayName(), hint);
            return;
        }
        if (entry.candidates().isEmpty()) {
            l.onDownloadFailed(entry.displayName(), "文件名为空，无法构造下载请求");
            return;
        }
        dl = new Download(entry);
        dl.begin();
    }

    public void cancelDownload() {
        if (dl != null) {
            abortDownload("已取消");
        }
    }

    private void abortDownload(String reason) {
        Download s = dl;
        dl = null;
        if (s != null) {
            s.abort(reason);
        }
    }

    private class Download {
        final FileEntry entry;
        final List<String> names;
        int nameIndex = 0;
        int resumeCount = 0;
        /** 当前请求的起始偏移（= 磁盘上已确认长度）；IO 线程写，主线程读 */
        volatile long offset = 0;
        /** 已接收字节；IO 线程写，主线程只读（进度显示 / 续传判断） */
        volatile long received = 0;
        long estimated = 1;
        /** 当前请求文件名；attempt() 在主线程写，IO 线程读 */
        volatile String requestName = "";
        /** 设备 2-3 返回的实际文件名；主线程写，IO 线程读 */
        volatile String actualName = "";
        /** 以下文件句柄/缓冲区只在下载 IO 线程上访问（FIX-3） */
        RandomAccessFile raf;
        File temp;
        final byte[] wbuf = new byte[8192];
        int wbufLen = 0;
        /** 会话已结束（成功/失败/中止）：不再接受数据，也不再回调 UI */
        volatile boolean finished = false;
        /** 已收到 2-5，结束处理已投递到 IO 线程（防止重复结束） */
        volatile boolean ending = false;
        /** 进度回调合并令牌：每帧都往主线程投递会灌满消息队列（FIX-3） */
        private volatile boolean progressPosted = false;
        Runnable idle;
        /**
         * 单线程执行器：打开文件、setLength、write、flush、close、删除临时文件、
         * 复制到下载目录全部在这条线程顺序执行，主线程只负责投递（FIX-3）。
         * 单线程队列天然保证帧顺序与字节顺序不变，并在结束/失败/中止时 shutdown。
         */
        final ExecutorService io;

        Download(FileEntry entry) {
            this.entry = entry;
            this.names = entry.candidates();
            this.estimated = entry.estimatedWavSize();
            this.io = Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "cb08-download");
                    t.setDaemon(true); // 不阻止进程退出
                    return t;
                }
            });
        }

        void begin() {
            l.onDownloadStart(entry, names.isEmpty() ? entry.rawName : names.get(0), estimated);
            attempt(0);
        }

        /** 把文件 IO 投递到下载线程；执行器已关闭（会话结束）时安全丢弃（FIX-3） */
        private boolean postIo(Runnable r) {
            try {
                io.execute(r);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }

        /** IO 线程出错时切回主线程，走统一的失败收尾 */
        private void postFailOnMain(final String reason) {
            h.post(new Runnable() {
                @Override
                public void run() {
                    fail(reason);
                }
            });
        }

        /** IO 线程写日志也要切回主线程（Listener 只允许在主线程回调） */
        private void logIo(final String msg) {
            h.post(new Runnable() {
                @Override
                public void run() {
                    if (!released) {
                        log(msg);
                    }
                }
            });
        }

        void attempt(final long newOffset) {
            if (finished) {
                return;
            }
            if (names.isEmpty()) {
                fail("文件名为空，无法构造下载请求");
                return;
            }
            // 候选名选择在主线程决定（nameIndex 只由主线程修改）
            requestName = names.get(Math.min(nameIndex, names.size() - 1));
            // 打开/截断/续传校验全部放到 IO 线程，主线程绝不做磁盘 IO（FIX-3）
            if (!postIo(new Runnable() {
                @Override
                public void run() {
                    if (finished) {
                        return;
                    }
                    long start;
                    if (newOffset <= 0) {
                        // 从头开始（首次请求 / 换候选名 / offset 被纠正）：丢弃已有数据
                        wbufLen = 0;
                        start = 0;
                    } else {
                        // 续传：先把缓冲区落盘，保证磁盘长度 == 已确认收到长度
                        try {
                            flushBuf();
                        } catch (Exception e) {
                            postFailOnMain("续传前落盘失败：" + e.getMessage());
                            return;
                        }
                        long onDisk = 0;
                        try {
                            onDisk = raf != null ? raf.length() : 0;
                        } catch (Exception ignored) {
                        }
                        if (onDisk < newOffset) {
                            // 磁盘数据不足时不能在文件尾部之后 seek —— 那会产生零字节空洞，
                            // 生成一个"看似成功"的损坏文件（C-01）。改为从头重下。
                            logIo("续传数据不足（磁盘 " + onDisk + "B < 请求 " + newOffset + "B），改为从头下载");
                            wbufLen = 0;
                            start = 0;
                        } else {
                            start = newOffset;
                        }
                    }
                    // 接收计数必须与磁盘确认长度一致，否则进度/续传会错位
                    received = start;
                    try {
                        // 整个会话复用同一个临时文件，不每次调用都新建（C-01 / M-05）
                        if (temp == null) {
                            temp = Down.tempFile(appContext, requestName);
                        }
                        Down.closeQuietly(raf);
                        raf = new RandomAccessFile(temp, "rw");
                        wbufLen = 0;
                        if (start == 0) {
                            raf.setLength(0);
                        } else {
                            raf.setLength(start); // 截断到已确认长度，避免尾部残留旧数据
                            raf.seek(start);
                        }
                    } catch (Exception e) {
                        postFailOnMain("无法创建临时文件：" + e.getMessage());
                        return;
                    }
                    final long startOffset = start;
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            onFileReady(startOffset);
                        }
                    });
                }
            })) {
                finished = true; // 执行器已关闭，说明会话早已结束
            }
        }

        /** 临时文件已由 IO 线程准备好，回主线程发起 2-2 请求（协议流程不变） */
        private void onFileReady(final long startOffset) {
            if (finished) {
                return;
            }
            offset = startOffset;
            // 构造 24B 文件名字段（按 UTF-8 字节截断，不切断多字节字符）
            byte[] fn = new byte[Protocol.FILENAME_24];
            byte[] nb;
            try {
                nb = requestName.getBytes("UTF-8");
            } catch (Exception e) {
                nb = requestName.getBytes();
            }
            System.arraycopy(nb, 0, fn, 0, Math.min(nb.length, Protocol.FILENAME_24));
            byte[] params = new byte[4 + Protocol.FILENAME_24];
            Protocol.writeLE32(params, 0, offset);
            System.arraycopy(fn, 0, params, 4, Protocol.FILENAME_24);

            progress("正在请求文件…");
            refreshIdle();
            // 2-2 必须整帧单写：一次 send 即一次 GATT write
            send(Protocol.TYPE_FILE, Protocol.F_IMPORT, params);
        }

        void onBegin(String name) {
            if (finished) {
                return;
            }
            if (name != null && name.length() > 0) {
                actualName = name;
            }
            refreshIdle();
            progress("设备已开始推送数据…");
        }

        /**
         * BLE 回调在主线程：这里只做拷贝 + 投递，绝不碰文件（FIX-3）。
         * 拷贝是必须的：写入发生在稍后的 IO 线程，不能依赖调用方数组的生命周期。
         */
        void onData(byte[] p) {
            if (finished || ending || p == null || p.length == 0) {
                return;
            }
            final byte[] copy = Arrays.copyOf(p, p.length);
            postIo(new Runnable() {
                @Override
                public void run() {
                    // 会话已结束或文件尚未就绪：丢弃迟到帧（FIX-3 第 4 点）
                    if (finished || raf == null) {
                        return;
                    }
                    try {
                        // 8KB 缓冲写盘：每帧 244B，直写会产生大量系统调用
                        int off = 0;
                        while (off < copy.length) {
                            int n = Math.min(wbuf.length - wbufLen, copy.length - off);
                            System.arraycopy(copy, off, wbuf, wbufLen, n);
                            wbufLen += n;
                            off += n;
                            if (wbufLen == wbuf.length) {
                                flushBuf();
                            }
                        }
                        received += copy.length;
                    } catch (Exception e) {
                        postFailOnMain("写入临时文件失败：" + e.getMessage());
                        return;
                    }
                    // 保活看门狗与进度都切回主线程；Handler 的 post 方法本身线程安全
                    refreshIdle();
                    postProgressOnMain();
                }
            });
        }

        /** 合并进度回调：否则每个 244B 帧都往主线程投一个 Runnable，批量下载会淹掉消息队列 */
        private void postProgressOnMain() {
            if (progressPosted) {
                return;
            }
            progressPosted = true;
            h.post(new Runnable() {
                @Override
                public void run() {
                    progressPosted = false;
                    if (!finished) {
                        progress("正在接收数据…");
                    }
                }
            });
        }

        private void flushBuf() throws Exception {
            if (wbufLen > 0 && raf != null) {
                raf.write(wbuf, 0, wbufLen);
                wbufLen = 0;
            }
        }

        /** 2-5 导入结束（主线程）：只做投递，落盘/校验在 IO 线程按到达顺序执行（FIX-3） */
        void onEnd(final int code) {
            if (finished || ending) {
                return;
            }
            ending = true; // 之后到达的数据帧一律丢弃
            if (!postIo(new Runnable() {
                @Override
                public void run() {
                    handleEndOnIo(code);
                }
            })) {
                finished = true;
            }
        }

        /** 非成功码的后续动作（换候选名/续传/失败）在主线程决定，文件操作仍回 IO 线程 */
        private void handleEndControl(final int code) {
            ending = false;
            if (finished) {
                return;
            }
            switch (code) {
                case Protocol.END_NOT_FOUND:
                    if (received == 0 && nameIndex + 1 < names.size()) {
                        nameIndex++;
                        log("改用候选文件名：" + names.get(nameIndex));
                        attempt(0);
                    } else {
                        fail("设备返回：文件不存在（code=1）");
                    }
                    break;
                case Protocol.END_OFFSET_TOO_LARGE:
                    if (offset > 0 && resumeCount < 2) {
                        resumeCount++;
                        attempt(0);
                    } else {
                        fail("设备返回：offset 过大（code=2）");
                    }
                    break;
                case Protocol.END_OTHER:
                default:
                    fail("设备中止传输（code=" + code + "）");
                    break;
            }
        }

        /**
         * IO 线程：处理 2-5。END_OK 时先把缓冲区落盘并关文件，再做完整性校验，
         * 最后复制到下载目录；结果统一切回主线程通知 Listener（FIX-3 / FIX-4）。
         */
        private void handleEndOnIo(final int code) {
            if (finished) {
                return;
            }
            if (code != Protocol.END_OK) {
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        handleEndControl(code);
                    }
                });
                return;
            }
            long bytes;
            try {
                flushBuf();
                bytes = raf != null ? raf.length() : 0;
            } catch (Exception e) {
                postFailOnMain("写入临时文件失败：" + e.getMessage());
                return;
            }
            Down.closeQuietly(raf);
            raf = null;
            String saveName = actualName != null && actualName.length() > 0 ? actualName : requestName;
            if (!saveName.toLowerCase().endsWith(".wav") && requestName.toLowerCase().endsWith(".wav")) {
                saveName = saveName + ".wav";
            }
            final boolean wavByName = saveName.toLowerCase().endsWith(".wav");
            // 发布前校验：零字节 / 明显截断 / WAV 头损坏都不能当成"下载成功"保存（C-01 / FIX-4）
            if (bytes <= 0) {
                postFailOnMain("下载数据为空（0 字节），已丢弃");
                return;
            }
            String problem = integrityProblem(bytes, wavByName);
            if (problem != null) {
                postFailOnMain(problem);
                return;
            }
            final boolean wav = Down.isRiffWav(temp);
            if (wavByName && !wav) {
                postFailOnMain("下载文件校验失败：WAV 头损坏（可能传输中断），已丢弃，请重试");
                return;
            }
            // Opus 探针（借鉴 dsh-ai-recorder 的 opus_probe）：裸 Opus 按「40B/包 = 20ms」
            // 估算可解码时长，与文件列表时长比对；比值过低说明截断/前导损坏，不能当成功。
            // 仅当探针确认识别为裸 Opus 时判定，避免误伤其它格式。
            if (!wavByName) {
                OpusProbe.Result probe = OpusProbe.probe(temp, entry.time);
                if ("raw-opus".equals(probe.kind) && !probe.ok) {
                    postFailOnMain("Opus 数据校验失败（可解码约 "
                            + Math.round(probe.durationSec) + "s / 列表 "
                            + entry.time + "s），已丢弃，请重试");
                    return;
                }
            }
            if (finished) {
                // 校验期间被取消/断连：不再发布，临时文件由 endSession 的清理任务删除
                return;
            }
            finished = true;
            final String finalName = saveName;
            final long size = bytes;
            final File tmp = temp;
            String path = null;
            String err = null;
            // 复制到手机「下载」目录同样在后台线程，避免大文件阻塞主线程（FIX-3）
            try {
                path = Down.publish(appContext, finalName, tmp);
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            } finally {
                if (tmp != null && tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
            io.shutdown(); // 会话结束：关闭执行器，后续迟到帧被拒绝
            final String publishedPath = path;
            final String publishError = err;
            h.post(new Runnable() {
                @Override
                public void run() {
                    dl = null;
                    if (released) {
                        // Activity 已销毁：资源已清理，只是不再回调 UI（C-02 / FIX-2）
                        return;
                    }
                    if (publishError != null) {
                        l.onDownloadFailed(finalName, "保存到手机失败：" + publishError);
                    } else {
                        l.onDownloadFinished(finalName, publishedPath, size, wav);
                    }
                }
            });
        }

        /**
         * 完整性校验（FIX-4）：设备提前回 2-5=0 时，截断文件不能被当成成功。
         *
         * 容差设计（依据真机实测，不能照字面取 ±64B）：
         * 1) 非 WAV（.opus 等原始文件）：设备直接发送原始字节，应等于列表 size，
         *    少 1 字节即判不完整；多于 size 不判失败（截断不会造成变多）。
         * 2) WAV：设备按 16kHz/16bit/单声道转码（32000B/s），estimatedWavSize 用列表
         *    时长估算，而列表时长只有整秒精度。实测 TC-13「列表 4s / 实际 4.08s」、
         *    TC-14「列表约 40s / 实际 40.96s」，差值可达约 1 秒音频（≈32000B），故容差
         *    取「1 秒音频 + 1 帧 64B」；纯 WAV 头（size=44、time=0）估算恰为 44B，可通过。
         * 3) entry.size<=0（列表未给长度）时无法判定，跳过校验，避免误杀。
         */
        private String integrityProblem(long bytes, boolean wavByName) {
            if (entry.size <= 0) {
                return null;
            }
            if (wavByName) {
                long target = estimated > 0 ? estimated : entry.size;
                if (target <= 0) {
                    return null;
                }
                long tol = Protocol.WAV_BYTES_PER_SEC + 64L;
                if (bytes < target - tol) {
                    return "下载数据不完整（已收 " + bytes + "/约 " + target + " 字节），已丢弃，请重试";
                }
                return null;
            }
            if (bytes < entry.size) {
                return "下载数据不完整（已收 " + bytes + "/" + entry.size + " 字节），已丢弃，请重试";
            }
            return null;
        }

        void refreshIdle() {
            if (idle == null) {
                idle = new Runnable() {
                    @Override
                    public void run() {
                        onIdle();
                    }
                };
            }
            h.removeCallbacks(idle);
            h.postDelayed(idle, Protocol.DOWNLOAD_IDLE_MS);
        }

        void onIdle() {
            if (finished) {
                return;
            }
            if (received > 0) {
                if (resumeCount < 2) {
                    resumeCount++;
                    l.onToast("传输中断，正在用 offset 续传…");
                    attempt(received);
                } else {
                    fail("传输超时（已续传 2 次仍无数据）");
                }
            } else if (nameIndex + 1 < names.size()) {
                nameIndex++;
                log("无数据返回，改用候选文件名：" + names.get(nameIndex));
                attempt(0);
            } else {
                fail("设备无响应，下载超时（12 秒）");
            }
        }

        void progress(String phase) {
            int pct = 0;
            if (estimated > 0) {
                pct = (int) Math.min(100, received * 100 / estimated);
            }
            l.onDownloadProgress(requestName, received, estimated, pct, phase);
        }

        /** 失败收尾（主线程）：先清理资源再通知 UI；released 时只清理不回调（FIX-2） */
        void fail(String reason) {
            endSession(reason);
        }

        /** 中止收尾（主线程，断连/取消路径）：行为同失败，文案由调用方给出 */
        void abort(String reason) {
            endSession(reason);
        }

        private void endSession(final String reason) {
            if (finished) {
                // 已结束（成功可能正在发布）：避免重复回调/重复删文件
                return;
            }
            finished = true;
            clearIdle();
            // 失败/超时/断连都要告诉设备结束本次导入会话，否则设备侧可能悬挂，
            // 导致后续文件返回"offset 过大 / 忙碌"（S-02）；未连接时静默忽略（M-14）
            sendSilent(Protocol.TYPE_FILE, Protocol.F_ABORT, null);
            // 关文件、删临时文件放 IO 线程，主线程不做磁盘 IO（FIX-3）；
            // 即使 released 也必须执行，否则残留句柄与临时文件（FIX-2）
            if (postIo(new Runnable() {
                @Override
                public void run() {
                    cleanupOnIo();
                }
            })) {
                io.shutdown();
            }
            dl = null;
            if (released) {
                return; // Activity 已销毁：不再回调 UI（C-02）
            }
            l.onDownloadFailed(requestName, reason);
        }

        /** IO 线程：关闭文件并删除临时文件（失败/中止不把半截文件发布到最终目录） */
        private void cleanupOnIo() {
            wbufLen = 0;
            Down.closeQuietly(raf);
            raf = null;
            if (temp != null && temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }

        void clearIdle() {
            if (idle != null) {
                h.removeCallbacks(idle);
            }
        }
    }

    /* ---------------- 工具 ---------------- */

    private void log(String msg) {
        l.onLog(msg);
    }

    /**
     * 重新挂接 UI（Activity 重建 / 再次连接后调用）：恢复异步回调。
     * 与 release() 成对：release() 之后必须 attach()（或连接成功）才会再回调 Listener。
     */
    public void attach() {
        released = false;
    }

    /**
     * 只断开 GATT（状态页「断开连接」使用），不置 released（FIX-2）。
     * 旧实现直接调 release()，使 released 永久为真：再次连接后 Download 的
     * succeed()/fail() 全被拦掉 —— 单文件下载永久卡住、批量 onDownloadFinished
     * 不来、队列与前台服务通知常驻。
     */
    public void disconnectLink() {
        ble.disconnect();       // 断连回调会走 cleanupAfterLinkLost 做统一清理
        cleanupAfterLinkLost(); // 兜底：即使断连回调没来也清干净（该方法幂等）
    }

    /** 页面销毁：彻底释放，所有异步回调不再触碰 UI（C-02）。由 Activity.onDestroy 调用 */
    public void release() {
        released = true;
        // 先置 released 再断链：abortDownload 仍会清理资源，但不再回调 UI（FIX-2）
        ble.disconnect();
        cleanupAfterLinkLost(); // 兜底清理下载/请求/计时/列表（幂等）
    }
}
