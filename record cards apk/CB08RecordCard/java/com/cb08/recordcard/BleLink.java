package com.cb08.recordcard;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * BLE 链路层：扫描、连接、MTU、Notify 订阅、AE21 写入。
 *
 * 真机适配要点（Windows/模拟器上不会暴露的问题）：
 * 1. 扫描未完全停止就发起连接，Android 协议栈常返回 status=133；因此停扫后延时再连。
 * 2. status=133 / 8(连接超时) 需要 close+重连，且交替 TRANSPORT_LE / TRANSPORT_AUTO。
 * 3. discoverServices 可能既不回调成功也不回调失败，需要超时重试。
 * 4. 真实固件的服务/特征 UUID 可能是标准 128 位展开之外的形式，需按短 UUID 前缀宽匹配。
 * 5. AE21 的属性可能是 WRITE 而非 WRITE_WITHOUT_RESPONSE，写类型必须按属性选择。
 * 6. writeCharacteristic 返回 false 是静默失败，必须检查并重试。
 */
public class BleLink {

    public static final int ST_IDLE = 0;
    public static final int ST_SCANNING = 1;
    public static final int ST_CONNECTING = 2;
    public static final int ST_CONNECTED = 3;
    public static final int ST_DISCONNECTED = 4;

    public static final int SRC_MAIN = 0; // AE22
    public static final int SRC_KEY = 1;  // AE23

    private static final String TAG = "CB08";

    /** 停扫后到发起连接的等待：规避 status=133 */
    private static final long SCAN_STOP_SETTLE_MS = 350L;
    /** 单次连接（含服务发现、Notify 订阅）预算 */
    private static final long CONNECT_ATTEMPT_TIMEOUT_MS = 12000L;
    /** 连接失败后的重试间隔 */
    private static final long RETRY_DELAY_MS = 700L;
    /** 最大连接尝试次数 */
    private static final int MAX_CONNECT_ATTEMPTS = 3;
    /** discoverServices 未回调时的重试延时 */
    private static final long DISCOVERY_RETRY_MS = 2200L;
    /** 写入队列发送间隔 */
    private static final long WRITE_PACE_MS = 12L;
    /** 2-2 导入请求整帧单写要求的最小 ATT_MTU：36B 帧 + 3B ATT 头（FIX-6） */
    private static final int MIN_MTU_FOR_IMPORT = Protocol.IMPORT_FRAME_LEN + 3;

    public interface Listener {
        void onState(int state, String message);

        void onDeviceFound(DeviceInfo info);

        void onScanFinished();

        void onReady(int mtu);

        void onFrame(int source, byte[] payload);

        void onRssi(int rssi);

        void onLog(String message);
    }

    private final Context appContext;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic chWrite;
    private BluetoothGattCharacteristic chNotify;
    private BluetoothGattCharacteristic chNotifyKey;

    private final FrameParser parserMain = new FrameParser();
    private final FrameParser parserKey = new FrameParser();
    private final Map<String, DeviceInfo> found = new LinkedHashMap<>();

    private final List<byte[]> writeQueue = new ArrayList<>();
    private boolean writing = false;
    private int writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
    private int writeRetry = 0;
    /** 有应答写入（WRITE_TYPE_DEFAULT）在等 onCharacteristicWrite，此时不能再发下一帧 */
    private boolean awaitingWriteAck = false;

    private int state = ST_IDLE;
    private int mtu = 23;
    /** 本次连接是否已通过 onMtuChanged 协商到 ≥39（2-2 单写所需，FIX-6） */
    private volatile boolean mtuNegotiated = false;
    /** 本次连接是否已收到过 MTU 协商结果（区分「还没协商」与「协商后仍不足」，FIX-6） */
    private volatile boolean mtuResultKnown = false;
    private boolean notifyEnabled = false;
    private boolean manualClose = false;
    private String deviceName = "";
    private String deviceAddress = "";
    private String lastMessage = "";
    /** 最近一次「已连接」状态文案：扫描停止恢复连接态时原样还原（FIX-1） */
    private String connectedMessage = "已连接";
    private BluetoothDevice target;

    private int connectAttempt = 0;
    private boolean discovered = false;

    public BleLink(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        BluetoothManager bm = (BluetoothManager) appContext.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bm != null ? bm.getAdapter() : null;
    }

    /* ---------------- 状态 ---------------- */

    public int getState() {
        return state;
    }

    public boolean isConnected() {
        return state == ST_CONNECTED;
    }

    public boolean isReady() {
        return notifyEnabled && gatt != null;
    }

    public int getMtu() {
        return mtu;
    }

    /** onMtuChanged 是否已协商到 2-2 单写所需的 ≥39（FIX-6） */
    public boolean isMtuNegotiated() {
        return mtuNegotiated;
    }

    /** 本次连接是否已收到过 MTU 协商结果（用于区分「首次未协商」与「协商后仍不足」，FIX-6） */
    public boolean isMtuResultKnown() {
        return mtuResultKnown;
    }

    /** 链路是否真正可用（GATT 已连且通知已订阅） */
    public boolean isLinkUp() {
        return state == ST_CONNECTED && isGattReady();
    }

    /**
     * GATT 层面是否仍连可用（不看 state）。
     * 注意：stopScan() 里 state 已是 ST_SCANNING，不能用 isLinkUp() 判断，
     * 否则条件恒为 false，已连接时的停扫会被误判成断连（FIX-1）。
     */
    private boolean isGattReady() {
        return gatt != null && notifyEnabled;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public String getDeviceAddress() {
        return deviceAddress;
    }

    /** 最近一次状态/错误描述，供界面直接提示 */
    public String getLastMessage() {
        return lastMessage;
    }

    public BluetoothAdapter getAdapter() {
        return adapter;
    }

    public boolean isBluetoothEnabled() {
        return adapter != null && adapter.isEnabled();
    }

    /**
     * Android 11 及以下：BLE 扫描必须先开启系统「定位服务」，否则扫描无结果。
     * Android 12+ 已声明 neverForLocation，无需定位。
     */
    private boolean locationBlocked() {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.R) {
            return false;
        }
        try {
            int mode = android.provider.Settings.Secure.getInt(
                    appContext.getContentResolver(),
                    android.provider.Settings.Secure.LOCATION_MODE,
                    0);
            return mode == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void setState(final int s, final String msg) {
        state = s;
        if (msg != null) {
            lastMessage = msg;
            if (s == ST_CONNECTED) {
                connectedMessage = msg;
            }
        }
        android.util.Log.i(TAG, "state=" + s + " " + msg);
        post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onState(s, msg);
                }
            }
        });
    }

    /**
     * BLE 回调（ScanCallback / BluetoothGattCallback）都跑在 binder 线程，
     * 绝不能直接改 UI —— 否则 View.requestLayout() 会抛 CalledFromWrongThreadException，
     * 而 BluetoothGatt 会把它吞掉，导致界面更新被半途中断（表现为页面空白/内容不刷新）。
     * 所有对外回调统一切回主线程。
     */
    private void post(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            ui.post(r);
        }
    }

    private void log(final String msg) {
        post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onLog(msg);
                }
            }
        });
    }

    /* ---------------- 扫描 ---------------- */

    public boolean startScan() {
        if (adapter == null || !adapter.isEnabled()) {
            setState(ST_IDLE, "蓝牙未开启，请先在系统设置里打开蓝牙");
            return false;
        }
        // 已连接时不允许扫描：扫描态会覆盖「已连接」，界面会误显示未连接，
        // 还会让 RecordCard 误以为链路断开而清空文件列表/中止下载（FIX-1）
        if (isLinkUp()) {
            lastMessage = "设备已连接，无需扫描；如需切换设备请先在「状态」页断开连接";
            log(lastMessage);
            return false;
        }
        if (state == ST_CONNECTING) {
            lastMessage = "正在连接录音卡，请稍候再扫描";
            log(lastMessage);
            return false;
        }
        if (locationBlocked()) {
            setState(ST_IDLE, "本机为 Android 11 及以下，扫描 BLE 需要开启「定位服务」，"
                    + "请到系统设置打开定位后重试");
            return false;
        }
        try {
            scanner = adapter.getBluetoothLeScanner();
        } catch (SecurityException e) {
            setState(ST_IDLE, "缺少蓝牙权限");
            return false;
        }
        if (scanner == null) {
            setState(ST_IDLE, "蓝牙不可用");
            return false;
        }
        found.clear();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build();
        List<ScanFilter> filters = Collections.emptyList();
        try {
            scanner.startScan(filters, settings, scanCallback);
        } catch (SecurityException e) {
            setState(ST_IDLE, "缺少扫描权限");
            return false;
        }
        setState(ST_SCANNING, "正在扫描附近的录音卡…");
        ui.removeCallbacks(scanTimeout);
        ui.postDelayed(scanTimeout, 25000L);
        return true;
    }

    private final Runnable scanTimeout = new Runnable() {
        @Override
        public void run() {
            if (state == ST_SCANNING) {
                stopScan();
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onScanFinished();
                        }
                    }
                });
            }
        }
    };

    public void stopScan() {
        ui.removeCallbacks(scanTimeout);
        BluetoothLeScanner sc = scanner;
        if (sc != null) {
            try {
                sc.stopScan(scanCallback);
            } catch (Exception ignored) {
            }
        }
        if (state == ST_SCANNING) {
            // 关键：停止扫描 ≠ 连接断开。GATT 仍连着时必须恢复「已连接」，
            // 否则 UI 显示未连接、文件列表被清空、下载被中止（FIX-1）
            if (isGattReady()) {
                setState(ST_CONNECTED, connectedMessage);
            } else {
                setState(ST_DISCONNECTED, "扫描已停止");
            }
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            handleResult(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult r : results) {
                handleResult(r);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            log("扫描失败，错误码 " + errorCode
                    + "（" + (errorCode == 1 ? "已在前台扫描" : errorCode == 3 ? "内部错误" : "未知") + "）");
            setState(ST_IDLE, "扫描失败（" + errorCode + "）");
        }
    };

    private void handleResult(ScanResult result) {
        if (result == null || result.getDevice() == null) {
            return;
        }
        BluetoothDevice dev = result.getDevice();
        String name;
        try {
            name = dev.getName();
        } catch (SecurityException e) {
            name = null;
        }
        if ((name == null || name.length() == 0) && result.getScanRecord() != null) {
            name = result.getScanRecord().getDeviceName();
        }
        boolean hasService = false;
        if (result.getScanRecord() != null) {
            List<ParcelUuid> uuids = result.getScanRecord().getServiceUuids();
            if (uuids != null) {
                for (ParcelUuid u : uuids) {
                    if (matchesShortUuid(u.getUuid(), 0xAE20)) {
                        hasService = true;
                        break;
                    }
                }
            }
        }
        if (name == null) {
            name = "";
        }
        String key = DeviceInfo.addrOf(dev);
        DeviceInfo info = found.get(key);
        // 部分机型在声明 neverForLocation 后会剥离广播内容，导致拿不到名称与 Service UUID。
        // 因此这里不再按「有名称或含 AE20」过滤，只要有地址就展示，保证总能选中录音卡。
        if (info == null && found.size() >= 60 && !hasService) {
            return; // 列表过长时只保留已发现的与含 AE20 的设备
        }
        if (info == null) {
            info = new DeviceInfo(dev, name, result.getRssi(), hasService);
            found.put(key, info);
        } else {
            info.rssi = result.getRssi();
            info.hasService = info.hasService || hasService;
            if (name.length() > 0) {
                info.name = name;
            }
        }
        if (listener != null) {
            final DeviceInfo out = info;
            post(new Runnable() {
                @Override
                public void run() {
                    listener.onDeviceFound(out);
                }
            });
        }
    }

    /** 16 位短 UUID 匹配：既支持标准 128 位展开（0000ae20-…），也支持首段即为短 UUID 的形式 */
    static boolean matchesShortUuid(UUID u, int short16) {
        if (u == null) {
            return false;
        }
        String s = u.toString().toLowerCase(Locale.US);
        String expanded = String.format(Locale.US, "0000%04x", short16);
        String bare = String.format(Locale.US, "%04x", short16);
        return s.startsWith(expanded) || s.startsWith(bare);
    }

    /* ---------------- 连接 ---------------- */

    public boolean connect(BluetoothDevice device) {
        if (adapter == null || device == null) {
            log("无法连接：蓝牙适配器不可用或设备为空");
            return false;
        }
        // 快速切换设备时，上一次连接遗留的超时/重试会误杀新连接（FIX-7）：
        // disconnect() 清过这些回调，但 connect() 之前没清
        ui.removeCallbacks(startConnect);
        ui.removeCallbacks(attemptTimeout);
        ui.removeCallbacks(ackTimeout);
        if (discoveryRetry != null) {
            ui.removeCallbacks(discoveryRetry);
        }
        stopScan();
        closeGatt();
        manualClose = false;
        parserMain.reset();
        parserKey.reset();
        target = device;
        connectAttempt = 0;
        discovered = false;
        deviceAddress = DeviceInfo.addrOf(device);
        deviceName = "";
        try {
            deviceName = device.getName();
        } catch (SecurityException ignored) {
        }
        if (deviceName == null) {
            deviceName = "";
        }
        notifyEnabled = false;
        mtu = 23;
        mtuNegotiated = false;
        mtuResultKnown = false;
        setState(ST_CONNECTING, "正在连接 " + deviceAddress + " …");
        // 停扫后必须留出协议栈收敛时间，否则真机常返回 status=133
        ui.removeCallbacks(startConnect);
        ui.postDelayed(startConnect, SCAN_STOP_SETTLE_MS);
        return true;
    }

    private final Runnable startConnect = new Runnable() {
        @Override
        public void run() {
            if (manualClose || target == null) {
                return;
            }
            if (connectAttempt >= MAX_CONNECT_ATTEMPTS) {
                failConnect("已重试 " + MAX_CONNECT_ATTEMPTS + " 次仍无法连接。请确认："
                        + "①录音卡已开机且未被手机系统蓝牙或其它 App 占用；"
                        + "②已关闭系统蓝牙里该设备的旧配对记录；③靠近设备后重试。");
                return;
            }
            connectAttempt++;
            closeGatt();
            discovered = false;
            notifyEnabled = false;
            // 交替传输方式：纯 LE 失败时尝试 AUTO（双模设备更稳）
            int transport = (connectAttempt == 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                    ? BluetoothDevice.TRANSPORT_AUTO
                    : BluetoothDevice.TRANSPORT_LE;
            log("连接尝试 #" + connectAttempt
                    + (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    ? "（" + (transport == BluetoothDevice.TRANSPORT_AUTO ? "TRANSPORT_AUTO" : "TRANSPORT_LE") + "）"
                    : ""));
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    gatt = target.connectGatt(appContext, false, gattCallback, transport);
                } else {
                    gatt = target.connectGatt(appContext, false, gattCallback);
                }
            } catch (SecurityException e) {
                failConnect("缺少蓝牙连接权限（BLUETOOTH_CONNECT），请在系统设置中授权");
                return;
            } catch (Exception e) {
                log("connectGatt 异常：" + e);
                scheduleRetry("connectGatt 异常");
                return;
            }
            if (gatt == null) {
                scheduleRetry("connectGatt 返回 null");
                return;
            }
            setState(ST_CONNECTING, connectAttempt > 1
                    ? "正在重试连接（第 " + connectAttempt + " 次）…"
                    : "正在连接 " + deviceAddress + " …");
            ui.removeCallbacks(attemptTimeout);
            ui.postDelayed(attemptTimeout, CONNECT_ATTEMPT_TIMEOUT_MS);
        }
    };

    private final Runnable attemptTimeout = new Runnable() {
        @Override
        public void run() {
            if (state == ST_CONNECTED) {
                return;
            }
            log("本次连接超时（" + (CONNECT_ATTEMPT_TIMEOUT_MS / 1000) + " 秒未完成"
                    + (discovered ? "通知订阅" : "服务发现") + "）");
            scheduleRetry("连接超时");
        }
    };

    private void scheduleRetry(String reason) {
        if (manualClose) {
            return;
        }
        ui.removeCallbacks(attemptTimeout);
        ui.removeCallbacks(discoveryRetry);
        closeGatt();
        if (connectAttempt >= MAX_CONNECT_ATTEMPTS) {
            failConnect(reason + "，已重试 " + MAX_CONNECT_ATTEMPTS + " 次仍失败。请确认："
                    + "①录音卡已开机且未被手机系统蓝牙或其它 App 占用；"
                    + "②已清除系统蓝牙里该设备的旧配对记录；③靠近设备后重试。");
            return;
        }
        setState(ST_CONNECTING, reason + "，准备重试…");
        ui.postDelayed(startConnect, RETRY_DELAY_MS);
    }

    private void failConnect(String msg) {
        ui.removeCallbacks(attemptTimeout);
        ui.removeCallbacks(discoveryRetry);
        manualClose = true;
        closeGatt();
        setState(ST_DISCONNECTED, msg);
    }

    public void disconnect() {
        manualClose = true;
        stopScan();
        ui.removeCallbacks(startConnect);
        ui.removeCallbacks(attemptTimeout);
        ui.removeCallbacks(discoveryRetry);
        ui.removeCallbacks(mtuFallback);
        BluetoothGatt g = gatt;
        if (g != null) {
            try {
                g.disconnect();
            } catch (Exception ignored) {
            }
        }
        closeGatt();
        notifyEnabled = false;
        mtuNegotiated = false;
        mtuResultKnown = false;
        setState(ST_DISCONNECTED, "已断开连接");
    }

    private void closeGatt() {
        final BluetoothGatt g = gatt;
        gatt = null;
        chWrite = null;
        chNotify = null;
        chNotifyKey = null;
        synchronized (writeQueue) {
            writeQueue.clear();
            writing = false;
        }
        awaitingWriteAck = false;
        ui.removeCallbacks(ackTimeout);
        writeRetry = 0;
        if (g == null) {
            return;
        }
        Runnable cleanup = new Runnable() {
            @Override
            public void run() {
                // 清理 GATT 服务缓存：避免固件变更后 discoverServices 返回旧结构
                try {
                    Method m = g.getClass().getMethod("refresh");
                    m.invoke(g);
                } catch (Throwable ignored) {
                }
                try {
                    g.close();
                } catch (Exception ignored) {
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup.run();
        } else {
            ui.post(cleanup);
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(final BluetoothGatt g, int status, int newState) {
            if (g != gatt) {
                // 旧 GATT 的迟到回调（重连时常见），不能影响新连接（M-03）
                log("忽略旧连接回调：status=" + status + " newState=" + newState);
                return;
            }
            log("onConnectionStateChange status=" + status + " newState=" + newState
                    + describeGattStatus(status));
            if (status != BluetoothGatt.GATT_SUCCESS
                    && newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (manualClose) {
                    closeGatt();
                    setState(ST_DISCONNECTED, "已断开连接");
                } else {
                    scheduleRetry("连接失败（status=" + status + "）");
                }
                return;
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setState(ST_CONNECTING, "已连接，正在发现服务…");
                final BluetoothGatt gg = g;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        // GATT 操作统一在主线程发起
                        discover(gg);
                    }
                });
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                ui.removeCallbacks(attemptTimeout);
                ui.removeCallbacks(discoveryRetry);
                if (manualClose) {
                    closeGatt();
                    notifyEnabled = false;
                    setState(ST_DISCONNECTED, "已断开连接");
                } else {
                    scheduleRetry("连接已断开");
                }
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (g != gatt) {
                return; // 旧连接回调，忽略（M-03）
            }
            ui.removeCallbacks(discoveryRetry);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("onServicesDiscovered 失败，status=" + status);
                scheduleRetry("服务发现失败（status=" + status + "）");
                return;
            }
            List<BluetoothGattService> services = g.getServices();
            int chars = 0;
            for (BluetoothGattService s : services) {
                chars += s.getCharacteristics().size();
            }
            log("服务发现完成：共 " + services.size() + " 个服务 / " + chars + " 个特征");
            if (services.isEmpty()) {
                scheduleRetry("服务列表为空");
                return;
            }
            boolean resolved = resolveEndpoints(g);
            if (!resolved) {
                // 解析失败时把完整结构打进日志，这是定位 UUID 不符的唯一依据
                dumpGatt(g);
                ui.removeCallbacks(attemptTimeout);
                failConnect("未在设备上找到录音卡通讯通道（AE20 服务 / AE21 写 / AE22 通知）。"
                        + "请到「通讯日志」点「复制日志」把服务列表发给开发者。");
                return;
            }
            discovered = true;
            log("已选定：写=" + chWrite.getUuid()
                    + " 通知=" + chNotify.getUuid()
                    + (chNotifyKey != null ? " 按键=" + chNotifyKey.getUuid() : ""));
            writeType = pickWriteType(chWrite);
            log("AE21 属性=0x" + Integer.toHexString(chWrite.getProperties())
                    + "，采用写类型=" + (writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    ? "NO_RESPONSE" : "DEFAULT(有应答)"));
            final BluetoothGatt gg = g;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (gatt != gg) {
                        return;
                    }
                    try {
                        gg.requestMtu(247);
                    } catch (Exception e) {
                        enableNotify(gg);
                    }
                    ui.removeCallbacks(mtuFallback);
                    ui.postDelayed(mtuFallback, 2000L);
                }
            });
        }

        @Override
        public void onMtuChanged(final BluetoothGatt g, final int newMtu, int status) {
            if (g != gatt) {
                return; // 旧连接回调，忽略（M-03）
            }
            ui.removeCallbacks(mtuFallback);
            if (status == BluetoothGatt.GATT_SUCCESS && newMtu > 23) {
                mtu = newMtu;
            }
            // 记录协商结论：用于下载失败时区分「再重连一次协商」还是「本机协商不到」（FIX-6）
            mtuResultKnown = true;
            mtuNegotiated = status == BluetoothGatt.GATT_SUCCESS && mtu >= MIN_MTU_FOR_IMPORT;
            log("MTU = " + mtu + "（status=" + status + "，"
                    + (mtuNegotiated ? "已满足下载要求" : "不足 " + MIN_MTU_FOR_IMPORT) + "）");
            final BluetoothGatt gg = g;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (gatt == gg) {
                        enableNotify(gg);
                    }
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            if (g != gatt) {
                return; // 旧连接的迟到回调，忽略（M-03）
            }
            if (!matchesShortUuid(descriptor.getUuid(), 0x2902)) {
                return;
            }
            BluetoothGattCharacteristic owner = descriptor.getCharacteristic();
            // 不能硬编码 AE22：UUID 拓扑兜底时主通知特征不是 AE22，
            // 硬匹配会让兜底路径永远订阅不上（S-04）。改为与"实际订阅的特征"比对。
            if (owner == null || chNotify == null
                    || !owner.getUuid().equals(chNotify.getUuid())) {
                return;
            }
            notifyEnabled = (status == BluetoothGatt.GATT_SUCCESS);
            if (notifyEnabled) {
                ui.removeCallbacks(attemptTimeout);
                ui.removeCallbacks(discoveryRetry);
                log("通知已开启（" + owner.getUuid() + "）");
                requestHighPriority(g);
                readRssi();
                setState(ST_CONNECTED, "已连接");
                final int m = mtu;
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onReady(m);
                        }
                    }
                });
            } else {
                log("通知开启失败，status=" + status + describeGattStatus(status));
                scheduleRetry("通知订阅失败（status=" + status + "）");
            }
        }

        // API < 33 回调
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            handleNotify(c, c != null ? c.getValue() : null);
        }

        // API >= 33 回调
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            handleNotify(c, value);
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (g != gatt) {
                return;
            }
            awaitingWriteAck = false;
            ui.removeCallbacks(ackTimeout);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("写入应答异常 status=" + status + describeGattStatus(status));
            } else if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
                writeRetry = 0;
            }
        }

        @Override
        public void onReadRemoteRssi(final BluetoothGatt g, final int rssi, int status) {
            if (g != gatt) {
                return;
            }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onRssi(rssi);
                        }
                    }
                });
            }
        }
    };

    private void discover(final BluetoothGatt g) {
        boolean ok = false;
        try {
            ok = g.discoverServices();
        } catch (Exception e) {
            log("discoverServices 异常：" + e);
        }
        if (!ok) {
            log("discoverServices 返回 false，稍后重试");
        }
        ui.removeCallbacks(discoveryRetry);
        discoveryRetry = new Runnable() {
            @Override
            public void run() {
                if (discovered || manualClose || state == ST_CONNECTED) {
                    return;
                }
                if (connectAttempt < MAX_CONNECT_ATTEMPTS && gatt == g) {
                    log("服务发现无回调，重新发起 discoverServices");
                    try {
                        g.discoverServices();
                    } catch (Exception ignored) {
                    }
                    ui.postDelayed(this, DISCOVERY_RETRY_MS * 2);
                } else {
                    scheduleRetry("服务发现无回调");
                }
            }
        };
        ui.postDelayed(discoveryRetry, DISCOVERY_RETRY_MS);
    }

    private Runnable discoveryRetry;

    private final Runnable mtuFallback = new Runnable() {
        @Override
        public void run() {
            if (gatt != null && !notifyEnabled) {
                log("MTU 协商无回调，按当前 MTU=" + mtu + " 继续");
                enableNotify(gatt);
            }
        }
    };

    /**
     * 解析出写特征 / 通知特征。
     * 依次尝试：标准 128 位精确匹配 → 短 UUID 前缀宽匹配 → 拓扑兜底（1 写 + ≥2 通知）。
     */
    private boolean resolveEndpoints(BluetoothGatt g) {
        BluetoothGattService svc = g.getService(Protocol.SVC_RECORDER);
        if (svc == null) {
            for (BluetoothGattService s : g.getServices()) {
                if (matchesShortUuid(s.getUuid(), 0xAE20)) {
                    svc = s;
                    log("注意：AE20 服务的 128 位形式与标准展开不同，已按短 UUID 匹配：" + s.getUuid());
                    break;
                }
            }
        }
        if (svc != null) {
            chWrite = pickChar(svc, 0xAE21);
            chNotify = pickChar(svc, 0xAE22);
            chNotifyKey = pickChar(svc, 0xAE23);
            if (chWrite != null && chNotify != null) {
                return true;
            }
            log("AE20 服务内特征不完整：写=" + (chWrite != null) + " 通知=" + (chNotify != null));
        }

        // 拓扑兜底：找「1 个可写 + 至少 2 个可通知」的服务
        for (BluetoothGattService s : g.getServices()) {
            List<BluetoothGattCharacteristic> writes = new ArrayList<>();
            List<BluetoothGattCharacteristic> notifies = new ArrayList<>();
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                int p = c.getProperties();
                if ((p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                        | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) {
                    writes.add(c);
                }
                if ((p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                        | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) {
                    notifies.add(c);
                }
            }
            if (writes.size() == 1 && notifies.size() >= 2) {
                chWrite = writes.get(0);
                chNotify = notifies.get(0);
                chNotifyKey = notifies.get(1);
                log("警告：未匹配到 AE20/AE21/AE22 标准 UUID，已按特征拓扑兜底选择。");
                dumpGatt(g);
                return true;
            }
        }
        return false;
    }

    private BluetoothGattCharacteristic pickChar(BluetoothGattService svc, int short16) {
        BluetoothGattCharacteristic c = svc.getCharacteristic(Protocol.uuid16(short16));
        if (c != null) {
            return c;
        }
        for (BluetoothGattCharacteristic x : svc.getCharacteristics()) {
            if (matchesShortUuid(x.getUuid(), short16)) {
                return x;
            }
        }
        return null;
    }

    /** 把设备暴露的全部服务/特征/描述符写入日志，便于核对 UUID */
    private void dumpGatt(BluetoothGatt g) {
        for (BluetoothGattService s : g.getServices()) {
            log("  service " + s.getUuid());
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                log("    char " + c.getUuid() + " prop=0x" + Integer.toHexString(c.getProperties()));
                for (BluetoothGattDescriptor d : c.getDescriptors()) {
                    log("      desc " + d.getUuid());
                }
            }
        }
    }

    private static String describeGattStatus(int status) {
        switch (status) {
            case 0:
                return "";
            case 8:
                return "（连接超时）";
            case 19:
                return "（对端主动断开）";
            case 133:
                return "（GATT_ERROR，常见于连接过快或缓存冲突）";
            case 137:
                return "（已连接）";
            case 143:
                return "（连接建立中）";
            default:
                return "";
        }
    }

    /* ---------------- 通知 ---------------- */

    private void handleNotify(BluetoothGattCharacteristic c, byte[] value) {
        if (c == null || value == null || value.length == 0) {
            return;
        }
        final int source;
        final FrameParser parser;
        // 先按"实际订阅到的特征"分发，再退回 UUID 匹配 ——
        // 否则 UUID 拓扑兜底时（特征不是 AE22/AE23）通知会被全部丢弃（S-04）
        if (chNotify != null && c.getUuid().equals(chNotify.getUuid())) {
            source = SRC_MAIN;
            parser = parserMain;
        } else if (chNotifyKey != null && c.getUuid().equals(chNotifyKey.getUuid())) {
            source = SRC_KEY;
            parser = parserKey;
        } else if (matchesShortUuid(c.getUuid(), 0xAE22)) {
            source = SRC_MAIN;
            parser = parserMain;
        } else if (matchesShortUuid(c.getUuid(), 0xAE23)) {
            source = SRC_KEY;
            parser = parserKey;
        } else {
            return;
        }
        parser.feed(value, new FrameParser.Sink() {
            @Override
            public void onFrame(final byte[] payload) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onFrame(source, payload);
                        }
                    }
                });
            }

            @Override
            public void onBadFrame(byte[] raw, int crcGot, int crcCalc) {
                log("CRC 校验失败，已丢弃：" + Protocol.hex(raw));
            }
        });
    }

    private void enableNotify(final BluetoothGatt g) {
        if (notifyEnabled) {
            return;
        }
        try {
            g.setCharacteristicNotification(chNotify, true);
            BluetoothGattDescriptor d = chNotify.getDescriptor(Protocol.DESC_CCCD);
            if (d == null) {
                for (BluetoothGattDescriptor x : chNotify.getDescriptors()) {
                    if (matchesShortUuid(x.getUuid(), 0x2902)) {
                        d = x;
                        break;
                    }
                }
            }
            if (d != null) {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                boolean ok = g.writeDescriptor(d);
                if (!ok) {
                    log("CCCD 写入被拒绝（GATT 忙），1 秒后重试");
                    ui.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!notifyEnabled && gatt == g) {
                                enableNotify(g);
                            }
                        }
                    }, 1000L);
                }
            } else {
                log("AE22 缺少 CCCD 描述符，直接标记通知为已开启");
                notifyEnabled = true;
                ui.removeCallbacks(attemptTimeout);
                setState(ST_CONNECTED, "已连接");
                final int m = mtu;
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onReady(m);
                        }
                    }
                });
            }
            // AE23 按键通知（可选，尽力订阅）
            if (chNotifyKey != null) {
                g.setCharacteristicNotification(chNotifyKey, true);
                BluetoothGattDescriptor dk = chNotifyKey.getDescriptor(Protocol.DESC_CCCD);
                if (dk == null) {
                    for (BluetoothGattDescriptor x : chNotifyKey.getDescriptors()) {
                        if (matchesShortUuid(x.getUuid(), 0x2902)) {
                            dk = x;
                            break;
                        }
                    }
                }
                if (dk != null) {
                    dk.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    if (!g.writeDescriptor(dk)) {
                        log("AE23 CCCD 写入被拒绝（不影响主通道）");
                    }
                }
            }
        } catch (SecurityException e) {
            log("订阅通知失败：权限不足");
        } catch (Exception e) {
            log("订阅通知异常：" + e);
        }
    }

    private static int pickWriteType(BluetoothGattCharacteristic c) {
        int p = c.getProperties();
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            return BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        }
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            return BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        }
        // 属性缺失时按协议文档的 AE21 定义（WRITE_WITHOUT_RESPONSE）处理
        return BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
    }

    private void requestHighPriority(BluetoothGatt g) {
        try {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
        } catch (Exception ignored) {
        }
    }

    public void readRssi() {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (gatt != null) {
                    try {
                        gatt.readRemoteRssi();
                    } catch (Exception ignored) {
                    }
                }
            }
        });
    }

    /* ---------------- 写入 ---------------- */

    /**
     * 写入一个完整协议帧。队列保证同一时刻只有一次 GATT 写入。
     * 注意：2-2 导入请求必须整帧单写（36B），不得拆分。
     */
    public void write(byte[] frame) {
        if (frame == null || frame.length == 0) {
            return;
        }
        if (state != ST_CONNECTED || gatt == null || chWrite == null) {
            log("当前未连接，写入被忽略");
            return;
        }
        synchronized (writeQueue) {
            if (writeQueue.size() > 96) {
                log("写入队列积压过多，丢弃一帧");
                return;
            }
            writeQueue.add(frame);
            if (!writing) {
                writing = true;
                ui.post(doWrite);
            }
        }
    }

    private final Runnable ackTimeout = new Runnable() {
        @Override
        public void run() {
            if (awaitingWriteAck) {
                log("等待写入应答超时，继续发送后续帧");
                awaitingWriteAck = false;
                ui.post(doWrite);
            }
        }
    };

    private final Runnable doWrite = new Runnable() {
        @Override
        public void run() {
            // 有应答写入：必须等上一帧的 onCharacteristicWrite 才能发下一帧
            if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT && awaitingWriteAck) {
                ui.postDelayed(this, WRITE_PACE_MS);
                return;
            }
            byte[] frame;
            synchronized (writeQueue) {
                if (writeQueue.isEmpty()) {
                    writing = false;
                    return;
                }
                frame = writeQueue.get(0);
            }
            final BluetoothGatt g = gatt;
            final BluetoothGattCharacteristic c = chWrite;
            if (g == null || c == null || state != ST_CONNECTED) {
                synchronized (writeQueue) {
                    writeQueue.clear();
                    writing = false;
                }
                return;
            }
            boolean ok;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // API 33+ 返回 BluetoothStatusCodes，0 = SUCCESS
                    int rc = g.writeCharacteristic(c, frame, writeType);
                    ok = rc == android.bluetooth.BluetoothStatusCodes.SUCCESS;
                    if (!ok) {
                        log("writeCharacteristic 返回状态码 " + rc);
                    }
                } else {
                    c.setWriteType(writeType);
                    c.setValue(frame);
                    ok = g.writeCharacteristic(c);
                }
            } catch (Exception e) {
                log("写入异常：" + e);
                ok = false;
            }

            if (!ok) {
                writeRetry++;
                if (writeRetry <= 3) {
                    log("写入被拒绝（第 " + writeRetry + " 次），" + (WRITE_PACE_MS * 4) + "ms 后重试");
                    ui.postDelayed(this, WRITE_PACE_MS * 4);
                    return;
                }
                log("写入连续失败，丢弃该帧：" + Protocol.hex(frame, 0, Math.min(frame.length, 16)));
                writeRetry = 0;
            } else {
                writeRetry = 0;
                if (frame.length >= Protocol.IMPORT_FRAME_LEN) {
                    log("TX(单写 " + frame.length + "B)：" + Protocol.hex(frame));
                } else {
                    log("TX：" + Protocol.hex(frame));
                }
                if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
                    awaitingWriteAck = true;
                    ui.removeCallbacks(ackTimeout);
                    ui.postDelayed(ackTimeout, 900L);
                }
            }

            synchronized (writeQueue) {
                if (!writeQueue.isEmpty()) {
                    writeQueue.remove(0);
                }
                if (writeQueue.isEmpty()) {
                    writing = false;
                } else {
                    ui.postDelayed(this, WRITE_PACE_MS);
                }
            }
        }
    };
}
