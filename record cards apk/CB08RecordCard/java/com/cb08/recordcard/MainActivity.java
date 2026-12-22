package com.cb08.recordcard;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.PorterDuff;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** 主界面：状态 / 控制 / 文件 三个页面 + 顶部连接状态 */
public class MainActivity extends Activity implements RecordCard.Listener {

    private static final int REQ_PERMS = 1001;
    private static final int REQ_BT_ENABLE = 1002;
    private static final int REQ_OPTIONAL = 1003;
    /** 通知权限单独申请，与「能否扫描连接」无关（FIX-1） */
    private static final int REQ_NOTIFICATION = 1004;

    private static final String PREF_UI = "app_ui";
    private static final String K_GUIDE_SHOWN = "perm_guide_shown";
    private static final String K_AUDIO_ASKED = "audio_perm_asked";
    private static final String K_NOTIF_ASKED = "notif_perm_asked";
    private static final String K_NOTIF_HINTED = "notif_perm_hinted";

    private RecordCard card;
    private StatusPage pageStatus;
    private ControlPage pageControl;
    private FilesPage pageFiles;
    private AsrPage pageAsr;

    private TextView tvHeaderSub;
    private TextView tvHeaderPill;

    private LinearLayout navStatus;
    private LinearLayout navControl;
    private LinearLayout navFiles;
    private LinearLayout navAsr;

    private List<String> logs = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        FrameLayout content = findViewById(R.id.content);
        tvHeaderSub = findViewById(R.id.tvHeaderSub);
        tvHeaderPill = findViewById(R.id.tvHeaderPill);
        navStatus = findViewById(R.id.navStatus);
        navControl = findViewById(R.id.navControl);
        navFiles = findViewById(R.id.navFiles);
        navAsr = findViewById(R.id.navAsr);

        card = new RecordCard(this, this);
        pageStatus = new StatusPage(this, card);
        pageControl = new ControlPage(this, card);
        pageFiles = new FilesPage(this, card);
        pageAsr = new AsrPage(this, new AsrPage.Host() {
            @Override
            public void onAsrBusy(boolean busy) {
                refreshKeepScreenOn();
            }

            @Override
            public void goFiles() {
                select(2);
            }
        });

        content.addView(pageStatus.root());
        content.addView(pageControl.root());
        content.addView(pageFiles.root());
        content.addView(pageAsr.root());

        navStatus.setOnClickListener(v -> select(0));
        navControl.setOnClickListener(v -> select(1));
        navFiles.setOnClickListener(v -> select(2));
        navAsr.setOnClickListener(v -> select(3));
        select(0);

        checkPreviousCrash();
        ensurePermissions();
    }

    private void select(int index) {
        pageStatus.root().setVisibility(index == 0 ? View.VISIBLE : View.GONE);
        pageControl.root().setVisibility(index == 1 ? View.VISIBLE : View.GONE);
        pageFiles.root().setVisibility(index == 2 ? View.VISIBLE : View.GONE);
        pageAsr.root().setVisibility(index == 3 ? View.VISIBLE : View.GONE);
        styleNav(navStatus, index == 0);
        styleNav(navControl, index == 1);
        styleNav(navFiles, index == 2);
        styleNav(navAsr, index == 3);
        if (index == 2) {
            // 页面重新可见时兜底：断连后 RecordCard 不会回调 onFilesBusy(false)，
            // 由 FilesPage 自己复位「加载中」骨架（FIX-3）
            pageFiles.onShown();
        }
        if (index != 0) {
            // 离开状态页时丢掉待执行的设备列表合并刷新，避免后台空跑（FIX-5）
            pageStatus.onHidden();
        }
        if (index == 2 && card.isReady()) {
            card.loadFiles();
        }
        if (index == 1 && card.isReady()) {
            card.getRecordState();
            card.getRecordInfo();
        }
        if (index == 3) {
            pageAsr.onShown();
        }
    }

    private void styleNav(LinearLayout item, boolean active) {
        ImageView icon = (ImageView) item.getChildAt(0);
        TextView label = (TextView) item.getChildAt(1);
        int color = getResources().getColor(active ? R.color.brand : R.color.text_hint, getTheme());
        icon.setColorFilter(color, PorterDuff.Mode.SRC_IN);
        label.setTextColor(color);
        label.setTypeface(null, active ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }

    /* ---------------- 权限 ---------------- */

    private android.content.SharedPreferences prefs() {
        return getSharedPreferences(PREF_UI, MODE_PRIVATE);
    }

    /**
     * 必需权限：没有它就连不上录音卡（FIX-1）。
     * 通知权限不在此列——它只影响前台任务进度是否可见，缺失时 App 仍可完整使用，
     * 因此单独走 {@link #ensureNotificationPermission()}，避免拒绝后被误判成阻断性失败。
     */
    private String[] requiredPermissions() {
        List<String> list = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_SCAN);
            list.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        return list.toArray(new String[0]);
    }

    /**
     * 可选权限：只影响「重装后能否直接看到历史录音」，拒绝不影响核心功能。
     *
     * READ_MEDIA_AUDIO（Android 13+）用于枚举 MediaStore.Audio 集合里「下载/RecordCard」的历史录音：
     * Downloads 集合只暴露本应用创建的文件，电脑/文件管理器放进来的录音要靠 Audio 集合才能看到
     * （见 LocalAudio.listFromMediaStore 的合并查询）。
     */
    private String[] optionalPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{Manifest.permission.READ_MEDIA_AUDIO};
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
        }
        return new String[0];
    }

    private List<String> missingOf(String[] perms) {
        List<String> missing = new ArrayList<>();
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                missing.add(p);
            }
        }
        return missing;
    }

    private void ensurePermissions() {
        List<String> missing = missingOf(requiredPermissions());
        if (!missing.isEmpty()) {
            showPermissionGuide(missing);
            return;
        }
        // 先单独处理通知权限（可能弹系统授权框）；回调里再继续蓝牙与可选音频引导，
        // 避免系统权限框与应用内对话框叠加（FIX-1）
        if (ensureNotificationPermission()) {
            return;
        }
        afterRequiredGranted();
    }

    /** 必需权限就绪后的后续引导：蓝牙开启提示 + 可选音频权限（FIX-1） */
    private void afterRequiredGranted() {
        checkBluetoothEnabled();
        ensureOptionalAudioPermission();
    }

    /**
     * 单独申请通知权限（FIX-1）。
     *
     * 为什么单独处理：通知只决定前台服务进度是否可见，扫描/连接/下载都不依赖它；
     * 之前把它算进必需权限，用户拒绝后会弹出「需要开启权限」阻断弹窗，还会跳过可选音频引导，
     * 导致每次启动反复误报。
     *
     * @return true 表示本次已发起系统权限申请（调用方应等回调再继续后续引导）
     */
    private boolean ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) {
            return false;
        }
        String p = Manifest.permission.POST_NOTIFICATIONS;
        if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        if (!prefs().getBoolean(K_NOTIF_ASKED, false)) {
            prefs().edit().putBoolean(K_NOTIF_ASKED, true).apply();
            requestPermissions(new String[]{p}, REQ_NOTIFICATION);
            return true;
        }
        // 已经问过（或系统不再弹框）但仍是拒绝态：只提示一次，不阻断使用
        toastNotificationHintOnce();
        return false;
    }

    /** 通知权限缺失提示：全局只提示一次，文案给出可操作路径（FIX-1） */
    private void toastNotificationHintOnce() {
        if (prefs().getBoolean(K_NOTIF_HINTED, false)) {
            return;
        }
        prefs().edit().putBoolean(K_NOTIF_HINTED, true).apply();
        toastSafe("通知未开启：前台进度通知不可见，可到「系统设置 → 应用 → CB08RecordCard → 通知」开启");
    }

    /** 把权限映射成用户能看懂的说明，引导文案按实际缺失项拼装，不再固定提「通知」（FIX-1） */
    private String describePermission(String perm) {
        if (Manifest.permission.BLUETOOTH_SCAN.equals(perm)
                || Manifest.permission.BLUETOOTH_CONNECT.equals(perm)) {
            return "· 附近的设备：扫描并连接 CB08 录音卡";
        }
        if (Manifest.permission.ACCESS_FINE_LOCATION.equals(perm)) {
            return "· 位置信息：Android 11 及以下扫描 BLE 的系统要求（请选择「精确位置」）";
        }
        if (Manifest.permission.WRITE_EXTERNAL_STORAGE.equals(perm)
                || Manifest.permission.READ_EXTERNAL_STORAGE.equals(perm)) {
            return "· 存储：把录音保存到「下载/RecordCard」";
        }
        return "· " + perm;
    }

    /** 一站式权限引导：一次说明「为什么需要」，拒绝后有可恢复路径 */
    private void showPermissionGuide(final List<String> missing) {
        boolean first = !prefs().getBoolean(K_GUIDE_SHOWN, false);
        prefs().edit().putBoolean(K_GUIDE_SHOWN, true).apply();
        StringBuilder sb = new StringBuilder();
        if (first) {
            sb.append("首次使用需要开启以下权限：\n\n");
        } else {
            sb.append("以下权限还未开启：\n\n");
        }
        // 按实际缺失项拼装（蓝牙扫描/连接会映射成同一句，用 Set 去重）
        java.util.LinkedHashSet<String> lines = new java.util.LinkedHashSet<>();
        for (String p : missing) {
            lines.add(describePermission(p));
        }
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        sb.append("\n未授权上述权限会影响对应功能；也可以随时到"
                + "「系统设置 → 应用 → CB08RecordCard → 权限」重新开启。");
        new AlertDialog.Builder(this)
                .setTitle("需要开启权限")
                .setMessage(sb.toString())
                .setNegativeButton("稍后再说", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        toastSafe("未授权会影响对应功能，可稍后在系统设置里开启");
                    }
                })
                .setPositiveButton("去授权", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
                    }
                })
                .show();
    }

    /** 可选：读取音频（重装后仍能看到历史录音）；拒绝则继续用系统文件选择器兜底 */
    private void ensureOptionalAudioPermission() {
        String[] opt = optionalPermissions();
        if (opt.length == 0 || prefs().getBoolean(K_AUDIO_ASKED, false)) {
            return;
        }
        List<String> missing = missingOf(opt);
        if (missing.isEmpty()) {
            return;
        }
        prefs().edit().putBoolean(K_AUDIO_ASKED, true).apply();
        new AlertDialog.Builder(this)
                .setTitle("允许读取音频文件？")
                .setMessage("允许后，重装应用也能在「转写」页直接看到「下载/RecordCard」里的历史录音"
                        + "（包括用电脑/文件管理器放进来的录音）。\n\n"
                        + "拒绝也不影响其它功能：仍可用系统文件选择器手动挑选音频。")
                .setNegativeButton("暂不", null)
                .setPositiveButton("允许", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        requestPermissions(missingOf(optionalPermissions()).toArray(new String[0]), REQ_OPTIONAL);
                    }
                })
                .show();
    }

    /** 权限被拒：按实际缺失项说明，并给出「重新授权 / 去设置」两条可恢复路径（FIX-1） */
    private void showPermissionDeniedDialog(List<String> missingNow) {
        final List<String> lack = (missingNow == null || missingNow.isEmpty())
                ? missingOf(requiredPermissions()) : missingNow;
        StringBuilder sb = new StringBuilder("以下权限未开启：\n\n");
        java.util.LinkedHashSet<String> lines = new java.util.LinkedHashSet<>();
        for (String p : lack) {
            lines.add(describePermission(p));
        }
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        sb.append("\n未开启将无法扫描/连接录音卡。\n如果系统不再弹出授权框，请到系统设置里手动开启。");
        new AlertDialog.Builder(this)
                .setTitle("权限未开启")
                .setMessage(sb.toString())
                .setNegativeButton("重新授权", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        List<String> again = lack.isEmpty() ? missingOf(requiredPermissions()) : lack;
                        if (again.isEmpty()) {
                            // 权限其实已恢复（例如用户在系统设置里刚开启），直接继续流程
                            if (!ensureNotificationPermission()) {
                                afterRequiredGranted();
                            }
                            return;
                        }
                        requestPermissions(again.toArray(new String[0]), REQ_PERMS);
                    }
                })
                .setPositiveButton("去设置", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        openAppSettings();
                    }
                })
                .show();
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            toastSafe("请手动到「系统设置 → 应用」中开启权限");
        }
    }

    /** 上次崩溃提示：给用户「复制日志 / 清除 / 忽略」三个选择 */
    private void checkPreviousCrash() {
        try {
            if (!LogStore.hasContent(this)) {
                return;
            }
            String tail = LogStore.tail(this, 500);
            new AlertDialog.Builder(this)
                    .setTitle("上次运行遇到异常")
                    .setMessage("已记录崩溃日志，录音与已下载文件不受影响。\n\n"
                            + (tail == null ? "" : tail))
                    .setNegativeButton("忽略", null)
                    .setNeutralButton("清除日志", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            LogStore.clear(MainActivity.this);
                        }
                    })
                    .setPositiveButton("复制日志", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            copyLogToClipboard();
                        }
                    })
                    .show();
        } catch (Throwable ignored) {
        }
    }

    private void copyLogToClipboard() {
        try {
            String log = LogStore.tail(this, 12000);
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            if (cm == null) {
                toastSafe("剪贴板不可用");
                return;
            }
            cm.setPrimaryClip(android.content.ClipData.newPlainText("CB08 log", log));
            toastSafe("日志已复制，可粘贴发给开发者");
        } catch (Throwable t) {
            toastSafe("复制失败：" + t.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == AsrPage.REQ_PICK_AUDIO && resultCode == RESULT_OK && data != null) {
            pageAsr.onPicked(data.getData());
        }
        if (requestCode == AsrPage.REQ_PICK_TREE && resultCode == RESULT_OK && data != null) {
            pageAsr.onPickedTree(data.getData());
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            if (missingOf(requiredPermissions()).isEmpty()) {
                if (!ensureNotificationPermission()) {
                    afterRequiredGranted();
                }
            } else {
                // 按此刻实际缺失的必需权限弹引导（通知权限不在其中，FIX-1）
                showPermissionDeniedDialog(missingOf(requiredPermissions()));
            }
        } else if (requestCode == REQ_NOTIFICATION) {
            // 通知权限拒绝：不弹失败引导、不阻断流程，只提示一次可操作路径（FIX-1），
            // 然后照常继续蓝牙与可选音频权限引导
            if (!missingOf(new String[]{Manifest.permission.POST_NOTIFICATIONS}).isEmpty()) {
                toastNotificationHintOnce();
            }
            afterRequiredGranted();
        } else if (requestCode == REQ_OPTIONAL) {
            // 可选权限：拒绝时静默继续，「转写」页仍可用系统文件选择器兜底
        }
    }

    private void checkBluetoothEnabled() {
        BluetoothAdapter adapter = card.ble().getAdapter();
        if (adapter == null) {
            toastSafe("本机不支持蓝牙");
            return;
        }
        if (!adapter.isEnabled()) {
            try {
                Intent en = new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE);
                startActivityForResult(en, REQ_BT_ENABLE);
            } catch (Exception e) {
                toastSafe("请手动开启蓝牙");
            }
        }
    }

    private void toastSafe(String msg) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (pageControl != null) {
            pageControl.stopTicker();
        }
        if (pageStatus != null) {
            pageStatus.onDestroy();
        }
        if (pageFiles != null) {
            pageFiles.onDestroy();
        }
        if (pageAsr != null) {
            pageAsr.onDestroy();
        }
        if (card != null) {
            card.release();
        }
    }

    /* ---------------- RecordCard.Listener ---------------- */

    @Override
    public void onLinkState(int state, String message) {
        pageStatus.onLinkState(state, message);
        pageControl.onLinkState(state);
        pageFiles.onLinkState(state);
        updateHeader(state, message);
    }

    private void updateHeader(int state, String message) {
        switch (state) {
            case BleLink.ST_SCANNING:
                tvHeaderSub.setText("正在扫描附近设备…");
                tvHeaderPill.setText("扫描中");
                break;
            case BleLink.ST_CONNECTING:
                tvHeaderSub.setText(message == null ? "正在连接…" : message);
                tvHeaderPill.setText("连接中");
                break;
            case BleLink.ST_CONNECTED:
                String n = card.ble().getDeviceName();
                tvHeaderSub.setText((n == null || n.length() == 0 ? "CB08 录音卡" : n)
                        + " · " + card.ble().getDeviceAddress());
                tvHeaderPill.setText("已连接");
                break;
            default:
                tvHeaderSub.setText("未连接设备");
                tvHeaderPill.setText("未连接");
                break;
        }
    }

    @Override
    public void onDeviceFound(DeviceInfo info) {
        pageStatus.onDeviceFound(info);
    }

    @Override
    public void onScanFinished() {
        pageStatus.onScanFinished();
    }

    @Override
    public void onReady() {
        pageStatus.onLinkState(BleLink.ST_CONNECTED, "已连接");
        pageControl.onReady();
        pageFiles.onReady();
    }

    @Override
    public void onRssi(int rssi) {
        pageStatus.onRssi(rssi);
    }

    @Override
    public void onLog(String message) {
        android.util.Log.i("CB08", message);
        logs.add(message);
        while (logs.size() > 120) {
            logs.remove(0);
        }
        pageStatus.appendLog(message);
    }

    @Override
    public void onBattery(int level, boolean charging) {
        pageStatus.onBattery(level, charging);
    }

    @Override
    public void onCapacity(long remainKB, long totalKB) {
        pageStatus.onCapacity(remainKB, totalKB);
    }

    @Override
    public void onFirmware(String version) {
        pageStatus.onFirmware(version);
    }

    @Override
    public void onAuth(String code) {
        pageStatus.onAuth(code);
    }

    @Override
    public void onRecordState(int state) {
        pageStatus.onRecordState(state);
        pageControl.onRecordState(state);
    }

    @Override
    public void onRecordInfo(long seconds, long currentSize) {
        pageStatus.onRecordInfo(seconds, currentSize);
        pageControl.onRecordInfo(seconds, currentSize);
    }

    @Override
    public void onRecordFileName(String name) {
        pageStatus.onRecordFileName(name);
        pageControl.onRecordFileName(name);
    }

    @Override
    public void onGain(int gain) {
        pageStatus.onGain(gain);
        pageControl.onGain(gain);
    }

    @Override
    public void onFileList(List<FileEntry> files, boolean complete) {
        pageFiles.onFileList(files, complete);
    }

    @Override
    public void onFilesBusy(boolean busy, String message) {
        pageFiles.onFilesBusy(busy, message);
    }

    @Override
    public void onDeleteResult(boolean ok, String message) {
        pageFiles.onDeleteResult(ok, message);
    }

    @Override
    public void onDownloadStart(FileEntry entry, String requestName, long estimatedBytes) {
        keepScreenOn(true);
        pageFiles.onDownloadStart(entry, requestName, estimatedBytes);
    }

    @Override
    public void onDownloadProgress(String name, long received, long estimated, int percent, String phase) {
        pageFiles.onDownloadProgress(name, received, estimated, percent, phase);
    }

    @Override
    public void onDownloadFinished(String name, String savedPath, long bytes, boolean riffWav) {
        pageFiles.onDownloadFinished(name, savedPath, bytes, riffWav);
        refreshKeepScreenOn();
    }

    @Override
    public void onDownloadFailed(String name, String reason) {
        pageFiles.onDownloadFailed(name, reason);
        refreshKeepScreenOn();
    }

    /**
     * 保持屏幕常亮。
     * 下载/转写期间锁屏会让进程被系统回收（实测批量下载在第 5 个文件时进程被杀、任务中断）。
     */
    /** 下载或转写期间都应保持屏幕常亮，任一方结束都要重新判定 */
    private void refreshKeepScreenOn() {
        boolean busy = (pageAsr != null && pageAsr.isBusy())
                || (pageFiles != null && (pageFiles.isBatching() || card.isDownloading()));
        keepScreenOn(busy);
    }

    private void keepScreenOn(boolean on) {
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    public void onToast(String message) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show();
        pageControl.appendLog(message);
    }
}
