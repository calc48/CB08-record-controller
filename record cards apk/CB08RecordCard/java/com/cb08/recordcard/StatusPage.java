package com.cb08.recordcard;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.os.Build;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/** 状态页面：设备状态信息 + 配对连接 / 断开 */
public class StatusPage {

    private final Activity act;
    private final RecordCard card;
    private final View root;

    private final TextView tvDevName;
    private final TextView tvDevAddr;
    private final TextView tvLinkState;
    private final TextView tvHint;
    private final Button btnScan;
    private final Button btnDisconnect;
    private final Button btnRefreshInfo;
    private final ListView lvDevices;
    private final View deviceHeader;
    private final TextView tvDevHeader;
    private final Button btnShowAll;

    private final TextView tvBattery;
    private final TextView tvCapRemain;
    private final TextView tvCapTotal;
    private final TextView tvFirmware;
    private final TextView tvAuth;
    private final TextView tvRssi;
    private final ProgressBar pbBattery;
    private final ProgressBar pbStorage;

    private final TextView tvRecState;
    private final TextView tvRecTime;
    private final TextView tvRecFile;
    private final TextView tvRecGain;

    private final TextView tvLog;
    private final Button btnClearLog;
    private final Button btnCopyLog;
    private final Button btnSelfCheck;

    private final DeviceAdapter adapter = new DeviceAdapter();
    /** 扫描到的全部设备（含无名设备），是否需要展示由 showAll 决定 */
    private final List<DeviceInfo> allDevices = new ArrayList<>();
    private boolean showAll = false;
    private final List<String> logs = new ArrayList<>();
    private boolean scanning = false;

    /** 设备列表合并刷新令牌：扫描时每收到一个广播包就重建整表会掉帧（FIX-5） */
    private boolean deviceDirty = false;
    private final Runnable deviceFlush = new Runnable() {
        @Override
        public void run() {
            if (!deviceDirty) {
                return;
            }
            deviceDirty = false;
            rebuildDeviceView();
        }
    };

    public StatusPage(Activity act, final RecordCard card) {
        this.act = act;
        this.card = card;
        this.root = LayoutInflater.from(act).inflate(R.layout.page_status, null, false);

        tvDevName = root.findViewById(R.id.tvDevName);
        tvDevAddr = root.findViewById(R.id.tvDevAddr);
        tvLinkState = root.findViewById(R.id.tvLinkState);
        tvHint = root.findViewById(R.id.tvHint);
        btnScan = root.findViewById(R.id.btnScan);
        btnDisconnect = root.findViewById(R.id.btnDisconnect);
        btnRefreshInfo = root.findViewById(R.id.btnRefreshInfo);
        lvDevices = root.findViewById(R.id.lvDevices);
        deviceHeader = root.findViewById(R.id.deviceHeader);
        tvDevHeader = root.findViewById(R.id.tvDevHeader);
        btnShowAll = root.findViewById(R.id.btnShowAll);

        tvBattery = root.findViewById(R.id.tvBattery);
        tvCapRemain = root.findViewById(R.id.tvCapRemain);
        tvCapTotal = root.findViewById(R.id.tvCapTotal);
        tvFirmware = root.findViewById(R.id.tvFirmware);
        tvAuth = root.findViewById(R.id.tvAuth);
        tvRssi = root.findViewById(R.id.tvRssi);
        pbBattery = root.findViewById(R.id.pbBattery);
        pbStorage = root.findViewById(R.id.pbStorage);

        tvRecState = root.findViewById(R.id.tvRecState);
        tvRecTime = root.findViewById(R.id.tvRecTime);
        tvRecFile = root.findViewById(R.id.tvRecFile);
        tvRecGain = root.findViewById(R.id.tvRecGain);

        tvLog = root.findViewById(R.id.tvLog);
        btnClearLog = root.findViewById(R.id.btnClearLog);
        btnCopyLog = root.findViewById(R.id.btnCopyLog);
        btnSelfCheck = root.findViewById(R.id.btnSelfCheck);

        lvDevices.setAdapter(adapter);
        lvDevices.setOnItemClickListener((parent, view, position, id) -> {
            DeviceInfo d = adapter.getItem(position);
            if (d == null) {
                return;
            }
            card.ble().connect(d.device);
            hideDeviceList();
        });

        btnScan.setOnClickListener(v -> toggleScan());
        btnDisconnect.setOnClickListener(v -> card.disconnectLink());
        btnRefreshInfo.setOnClickListener(v -> {
            card.refreshAll();
            Toast.makeText(act, "已请求刷新设备状态", Toast.LENGTH_SHORT).show();
        });
        btnClearLog.setOnClickListener(v -> {
            logs.clear();
            flushLogNow();
        });
        btnCopyLog.setOnClickListener(v -> copyLog());
        btnSelfCheck.setOnClickListener(v -> runSelfCheck());
        btnShowAll.setOnClickListener(v -> {
            showAll = !showAll;
            btnShowAll.setText(showAll ? "仅显示录音卡" : "显示全部设备");
            refreshDeviceViewNow();
        });
    }

    public View root() {
        return root;
    }

    /* ---------------- 一键体检（SelfCheck 集成） ---------------- */

    /**
     * 一键体检：权限 / 蓝牙 / 应用存储 / 转写服务连通 / 崩溃记录 / 版本。
     * 网络探活在后台线程，结果用 {@link SelfCheck.Report} 汇总成可复制报告。
     */
    private void runSelfCheck() {
        Toast.makeText(act, "正在体检…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final SelfCheck.Report rep = SelfCheck.of(collectChecks());
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        showSelfCheckReport(rep);
                    }
                });
            }
        }, "cb08-selfcheck").start();
    }

    private List<SelfCheck.Check> collectChecks() {
        final List<SelfCheck.Check> list = new ArrayList<>();
        final Context ctx = act.getApplicationContext();

        // 1) 附近设备权限（扫描/连接录音卡的硬前提）
        boolean btPerm;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            btPerm = granted("android.permission.BLUETOOTH_SCAN")
                    && granted("android.permission.BLUETOOTH_CONNECT");
        } else {
            btPerm = granted("android.permission.BLUETOOTH")
                    && granted("android.permission.ACCESS_FINE_LOCATION");
        }
        list.add(new SelfCheck.Check("附近设备权限", btPerm,
                btPerm ? "已授权"
                        : "未授权：到「系统设置 → 应用 → CB08RecordCard → 权限」开启"));

        // 2) 通知权限（只影响前台进度通知可见性）
        boolean notif = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || granted("android.permission.POST_NOTIFICATIONS");
        list.add(new SelfCheck.Check("通知权限", notif,
                notif ? "已授权"
                        : "未授权：批量下载/转写时通知栏看不到进度（任务本身不受影响）"));

        // 3) 蓝牙开关
        boolean btOn = false;
        try {
            BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
            btOn = a != null && a.isEnabled();
        } catch (Throwable ignored) {
        }
        list.add(new SelfCheck.Check("蓝牙开关", btOn,
                btOn ? "已开启" : "未开启：请在系统设置里打开蓝牙"));

        // 4) 应用存储可写（下载临时文件、转写去重库都依赖私有目录）
        boolean writable;
        try {
            File probe = new File(ctx.getFilesDir(), "selfcheck.tmp");
            FileOutputStream fos = new FileOutputStream(probe);
            fos.write(1);
            fos.close();
            writable = probe.delete();
        } catch (Throwable t) {
            writable = false;
        }
        list.add(new SelfCheck.Check("应用存储可写", writable,
                writable ? "正常" : "异常：应用私有目录不可写，请清理存储空间后重试"));

        // 5) 转写服务连通（后台线程 + 2s 超时，避免卡 UI）
        AsrConfig cfg = null;
        try {
            cfg = AsrConfig.load(ctx);
        } catch (Throwable ignored) {
        }
        if (cfg == null || !cfg.isUsable()) {
            list.add(new SelfCheck.Check("转写服务", false,
                    "未配置：到「转写」页填服务地址，或点「使用本地服务」"));
        } else {
            boolean ok;
            String detail;
            try {
                String body = LocalService.probe(LocalService.healthUrl(cfg.url),
                        2000, 2000);
                LocalService.Info info = LocalService.parseHealth(body);
                ok = info != null && info.online;
                detail = ok ? info.describe() : "有响应但未就绪";
            } catch (Throwable t) {
                ok = false;
                detail = "不可达：" + shortMsg(t)
                        + "（确认电脑已运行 local-asr、同一 Wi-Fi、防火墙放行 18080）";
            }
            list.add(new SelfCheck.Check("转写服务", ok, detail));
        }

        // 6) 录音卡连接（信息项：不连接也能用文件/转写页）
        boolean ready = card.isReady();
        list.add(new SelfCheck.Check("录音卡连接", true,
                ready ? "已连接" : "未连接（需要时到「状态」页扫描设备）"));

        // 7) 上次异常日志
        boolean crash = LogStore.hasContent(ctx);
        list.add(new SelfCheck.Check("异常日志", !crash,
                crash ? "存在上次异常记录，可在本页日志区查看/清除" : "无"));

        // 8) 版本（信息项）
        String ver = "";
        try {
            ver = act.getPackageManager()
                    .getPackageInfo(act.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        list.add(new SelfCheck.Check("应用版本", true, ver == null ? "-" : ver));
        return list;
    }

    private boolean granted(String perm) {
        try {
            return act.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String shortMsg(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        if (m == null || m.length() == 0) {
            return t.getClass().getSimpleName();
        }
        return m.length() > 60 ? m.substring(0, 60) + "…" : m;
    }

    private void showSelfCheckReport(final SelfCheck.Report rep) {
        final String text = rep.toText();
        new android.app.AlertDialog.Builder(act)
                .setTitle("一键体检")
                .setMessage(text)
                .setPositiveButton("复制报告",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                copyText("体检报告", text);
                                Toast.makeText(act, "体检报告已复制", Toast.LENGTH_SHORT).show();
                            }
                        })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void copyText(String label, String text) {
        try {
            ClipboardManager cm = (ClipboardManager)
                    act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, text));
            }
        } catch (Throwable ignored) {
        }
    }

    private void toggleScan() {
        if (scanning) {
            card.ble().stopScan();
            setScanning(false);
            hideDeviceList();
        } else {
            allDevices.clear();
            // 清空是整批变化，立即刷新（FIX-5）
            refreshDeviceViewNow();
            if (card.ble().startScan()) {
                setScanning(true);
                showHint("正在扫描…请让录音卡处于可连接状态（指示灯闪烁）。");
            } else {
                String msg = card.ble().getLastMessage();
                Toast.makeText(act, msg == null || msg.length() == 0 ? "无法开始扫描" : msg,
                        Toast.LENGTH_LONG).show();
                showHint(msg);
            }
        }
    }

    private void setScanning(boolean s) {
        scanning = s;
        btnScan.setText(s ? "停止扫描" : "扫描设备");
    }

    private void hideDeviceList() {
        // 列表要隐藏了，丢掉待执行的合并刷新，否则它会把列表又显示出来（FIX-5）
        cancelDeviceRefresh();
        lvDevices.setVisibility(View.GONE);
        deviceHeader.setVisibility(View.GONE);
        setScanning(false);
        hideHint();
        root.requestLayout();
    }

    /**
     * 提示条常驻显示（只换文案，不切换 visibility）。
     * 切换 GONE/VISIBLE 会让 ScrollView 的高度计算与子 View 位置不同步，
     * 出现提示文字与按钮重叠的渲染问题。
     */
    private void showHint(String text) {
        tvHint.setText(text == null || text.length() == 0 ? DEFAULT_HINT : text);
    }

    private void hideHint() {
        tvHint.setText(DEFAULT_HINT);
    }

    private static final String DEFAULT_HINT = "点击「扫描设备」搜索附近的录音卡";

    /* ---------------- 状态更新 ---------------- */

    public void onScanFinished() {
        setScanning(false);
        // 扫描结束立即落到最终列表，别让最后一批设备还留在 200ms 节流窗口里（FIX-5）
        flushDeviceNow();
        if (adapter.getCount() == 0) {
            showHint(allDevices.isEmpty()
                    ? "未扫描到任何设备。请确认录音卡已开机、距离手机 5 米内，并已开启蓝牙广播。"
                    : "没找到录音卡。「附近设备」里点「显示全部设备」可按地址逐个尝试。");
        } else {
            showHint("共发现 " + adapter.getCount() + " 个设备，点击任意设备进行连接。");
        }
    }

    public void onDeviceFound(DeviceInfo info) {
        boolean replaced = false;
        for (int i = 0; i < allDevices.size(); i++) {
            if (allDevices.get(i).equals(info)) {
                allDevices.set(i, info);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            allDevices.add(info);
        }
        // 每收到一个广播包就重建整表（新建 List + 排序 + setData + requestLayout）会掉帧，
        // 这里只更新内部列表并标脏，200ms 内的多个包合并成一次刷新（FIX-5）
        scheduleDeviceRefresh();
    }

    /** 合并刷新：200ms 内只重建一次列表（FIX-5） */
    private void scheduleDeviceRefresh() {
        deviceDirty = true;
        root.removeCallbacks(deviceFlush);
        root.postDelayed(deviceFlush, 200L);
    }

    /** 设备批量消失/列表整体变化时立即刷新（同时丢弃待执行的合并刷新） */
    private void refreshDeviceViewNow() {
        root.removeCallbacks(deviceFlush);
        deviceDirty = false;
        rebuildDeviceView();
    }

    /** 把节流窗口内还没落地的变化立刻落地（扫描结束时用） */
    private void flushDeviceNow() {
        root.removeCallbacks(deviceFlush);
        if (deviceDirty) {
            deviceDirty = false;
            rebuildDeviceView();
        }
    }

    /** 丢弃待执行的合并刷新（页面隐藏/销毁/列表隐藏时用，FIX-5） */
    private void cancelDeviceRefresh() {
        root.removeCallbacks(deviceFlush);
        deviceDirty = false;
    }

    /** 页面隐藏：不再为空跑设备列表刷新（由 MainActivity.select 调用，FIX-5） */
    public void onHidden() {
        cancelDeviceRefresh();
    }

    /** Activity 销毁：清掉待执行的合并刷新与日志节流回调（FIX-5） */
    public void onDestroy() {
        cancelDeviceRefresh();
        tvLog.removeCallbacks(logFlush);
    }

    /** 按 showAll 过滤 + 含 AE20 优先 + RSSI 降序，刷新设备列表 */
    private void rebuildDeviceView() {
        List<DeviceInfo> view = new ArrayList<>();
        for (DeviceInfo d : allDevices) {
            boolean named = d.name != null && d.name.length() > 0;
            if (showAll || d.hasService || named) {
                view.add(d);
            }
        }
        java.util.Collections.sort(view, (a, b) -> {
            if (a.hasService != b.hasService) {
                return a.hasService ? -1 : 1;
            }
            return b.rssi - a.rssi;
        });
        adapter.setData(view);
        if (view.isEmpty()) {
            lvDevices.setVisibility(View.GONE);
            deviceHeader.setVisibility(View.GONE);
        } else {
            lvDevices.setVisibility(View.VISIBLE);
            deviceHeader.setVisibility(View.VISIBLE);
            tvDevHeader.setText("附近设备（" + view.size() + "）"
                    + (showAll ? " · 含无名设备" : ""));
        }
        root.requestLayout();
    }

    public void onLinkState(int state, String message) {
        switch (state) {
            case BleLink.ST_SCANNING:
                tvLinkState.setText("扫描中");
                tvLinkState.setTextColor(color(R.color.brand));
                tvLinkState.setBackgroundResource(R.drawable.bg_pill_light);
                break;
            case BleLink.ST_CONNECTING:
                tvLinkState.setText("连接中");
                tvLinkState.setTextColor(color(R.color.warn));
                tvLinkState.setBackgroundResource(R.drawable.bg_pill_warn);
                String nm = card.ble().getDeviceName();
                tvDevName.setText(nm == null || nm.length() == 0 ? "CB08 录音卡" : nm);
                if (card.ble().getDeviceAddress() != null && card.ble().getDeviceAddress().length() > 0) {
                    tvDevAddr.setText(card.ble().getDeviceAddress());
                }
                btnDisconnect.setEnabled(true);
                if (message != null && message.length() > 0) {
                    showHint(message);
                }
                break;
            case BleLink.ST_CONNECTED:
                tvLinkState.setText("已连接");
                tvLinkState.setTextColor(color(R.color.ok));
                tvLinkState.setBackgroundResource(R.drawable.bg_pill_ok);
                tvDevName.setText(card.ble().getDeviceName() == null || card.ble().getDeviceName().length() == 0
                        ? "CB08 录音卡" : card.ble().getDeviceName());
                tvDevAddr.setText(card.ble().getDeviceAddress());
                hideDeviceList();
                btnDisconnect.setEnabled(true);
                btnRefreshInfo.setEnabled(true);
                break;
            default:
                tvLinkState.setText("未连接");
                tvLinkState.setTextColor(color(R.color.text_sub));
                tvLinkState.setBackgroundResource(R.drawable.bg_chip);
                btnDisconnect.setEnabled(false);
                btnRefreshInfo.setEnabled(false);
                tvDevName.setText("尚未连接");
                tvDevAddr.setText("点击「扫描设备」配对录音卡");
                tvBattery.setText("--");
                pbBattery.setProgress(0);
                tvCapRemain.setText("--");
                tvCapTotal.setText("--");
                pbStorage.setProgress(0);
                tvFirmware.setText("--");
                tvAuth.setText("--");
                tvRssi.setText("--");
                if (message != null && message.length() > 0 && state != BleLink.ST_IDLE) {
                    showHint(message);
                }
                break;
        }
        // 文案变化后显式整树重排，避免 ScrollView 沿用上一次的文字宽度（表现为文字被裁剪）
        root.requestLayout();
    }

    public void onRssi(int rssi) {
        tvRssi.setText(rssi + " dBm");
    }

    public void onBattery(int level, boolean charging) {
        tvBattery.setText(charging ? (level + "%  充电中") : (level + "%"));
        pbBattery.setProgress(level);
        pbBattery.setProgressTintList(ColorStateList.valueOf(
                color(level <= 20 ? R.color.danger : R.color.ok)));
    }

    public void onCapacity(long remainKB, long totalKB) {
        tvCapRemain.setText(Protocol.formatSize(remainKB * 1024L));
        tvCapTotal.setText(Protocol.formatSize(totalKB * 1024L));
        if (totalKB > 0) {
            int used = (int) Math.max(0, Math.min(100, (totalKB - remainKB) * 100 / totalKB));
            pbStorage.setProgress(used);
            pbStorage.setProgressTintList(ColorStateList.valueOf(color(R.color.brand)));
        }
    }

    public void onFirmware(String version) {
        tvFirmware.setText(version == null || version.length() == 0 ? "--" : version);
    }

    public void onAuth(String code) {
        tvAuth.setText(code == null || code.length() == 0 ? "--" : code);
    }

    public void onRecordState(int state) {
        switch (state) {
            case Protocol.REC_STATE_RECORDING:
                tvRecState.setText("录音中");
                tvRecState.setTextColor(color(R.color.danger));
                tvRecState.setBackgroundResource(R.drawable.bg_pill_rec);
                break;
            case Protocol.REC_STATE_PAUSED:
                tvRecState.setText("已暂停");
                tvRecState.setTextColor(color(R.color.warn));
                tvRecState.setBackgroundResource(R.drawable.bg_pill_warn);
                break;
            case Protocol.REC_STATE_IDLE:
            default:
                tvRecState.setText("未录音");
                tvRecState.setTextColor(color(R.color.text_sub));
                tvRecState.setBackgroundResource(R.drawable.bg_chip);
                break;
        }
    }

    public void onRecordInfo(long seconds, long size) {
        tvRecTime.setText(Protocol.formatDuration(seconds));
        if (size > 0) {
            tvRecTime.append("   " + Protocol.formatSize(size));
        }
    }

    public void onRecordFileName(String name) {
        tvRecFile.setText(name == null || name.length() == 0 ? "--" : name);
    }

    public void onGain(int gain) {
        String t;
        switch (gain) {
            case 1:
                t = "低";
                break;
            case 2:
                t = "中";
                break;
            case 3:
                t = "高";
                break;
            default:
                t = "未知（" + gain + "）";
                break;
        }
        tvRecGain.setText(t);
    }

    private boolean logDirty = false;

    /** 日志合并刷新的节流令牌（S-01） */
    private final Runnable logFlush = new Runnable() {
        @Override
        public void run() {
            logDirty = false;
            renderLog();
        }
    };

    public void appendLog(String line) {
        logs.add(line);
        while (logs.size() > 300) {
            logs.remove(0);
        }
        // 每来一条就重建最多 300 行文本，高频日志下会拖满主线程；
        // 这里改为 250ms 合并刷新一次
        if (!logDirty) {
            logDirty = true;
            tvLog.postDelayed(logFlush, 250L);
        }
    }

    private void flushLogNow() {
        logDirty = false;
        tvLog.removeCallbacks(logFlush);
        renderLog();
    }

    private void renderLog() {
        if (logs.isEmpty()) {
            tvLog.setText("--");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = logs.size() - 1; i >= 0; i--) {
            sb.append(logs.get(i)).append('\n');
        }
        tvLog.setText(sb.toString().trim());
    }

    /** 把完整日志（含设备信息）复制到剪贴板，便于反馈定位 */
    private void copyLog() {
        StringBuilder sb = new StringBuilder();
        sb.append("CB08 录音卡 诊断日志\n");
        sb.append("时间: ").append(new java.util.Date()).append('\n');
        sb.append("安卓: ").append(android.os.Build.VERSION.RELEASE)
                .append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")\n");
        sb.append("机型: ").append(android.os.Build.MANUFACTURER).append(' ')
                .append(android.os.Build.MODEL).append('\n');
        android.bluetooth.BluetoothAdapter ad = card.ble().getAdapter();
        sb.append("蓝牙: ").append(ad == null ? "无适配器" : (ad.isEnabled() ? "已开启" : "未开启")).append('\n');
        sb.append("连接状态: ").append(card.ble().getState())
                .append("  MTU=").append(card.ble().getMtu()).append('\n');
        sb.append("目标设备: ").append(card.ble().getDeviceName())
                .append(' ').append(maskAddress(card.ble().getDeviceAddress())).append('\n');
        sb.append("（设备地址已部分脱敏；日志中的授权码已隐藏）\n");
        sb.append("---- 日志 ----\n");
        for (String line : logs) {
            sb.append(line).append('\n');
        }
        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                act.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            Toast.makeText(act, "剪贴板不可用", Toast.LENGTH_SHORT).show();
            return;
        }
        cm.setPrimaryClip(android.content.ClipData.newPlainText("CB08 log", sb.toString()));
        Toast.makeText(act, "日志已复制（共 " + logs.size() + " 行），可直接粘贴发送",
                Toast.LENGTH_LONG).show();
    }

    private int color(int res) {
        return act.getResources().getColor(res, act.getTheme());
    }

    /** MAC 脱敏：保留前两段与后两段，中间打码（M-07） */
    private static String maskAddress(String addr) {
        if (addr == null || addr.length() == 0) {
            return "??";
        }
        String[] p = addr.split(":");
        if (p.length != 6) {
            return "**";
        }
        return p[0] + ":" + p[1] + ":**:**:" + p[4] + ":" + p[5];
    }

    /* ---------------- 设备列表适配器 ---------------- */

    private class DeviceAdapter extends BaseAdapter {
        private final List<DeviceInfo> data = new ArrayList<>();

        void setData(List<DeviceInfo> list) {
            data.clear();
            data.addAll(list);
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return data.size();
        }

        @Override
        public DeviceInfo getItem(int position) {
            return data.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = LayoutInflater.from(act).inflate(R.layout.item_device, parent, false);
            }
            DeviceInfo d = data.get(position);
            ((TextView) v.findViewById(R.id.devName)).setText(d.displayName());
            ((TextView) v.findViewById(R.id.devAddr)).setText(d.address);
            ((TextView) v.findViewById(R.id.devRssi)).setText(d.rssi + " dBm");
            View tag = v.findViewById(R.id.devTag);
            tag.setVisibility(d.hasService ? View.VISIBLE : View.GONE);
            return v;
        }
    }
}
