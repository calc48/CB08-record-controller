package com.cb08.recordcard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 「转写」页：配置 AI 服务 → 选择本地录音 → 上传转写 → 展示/复制结果。
 * 与硬件无关，只依赖网络 + 手机本地音频。
 */
public class AsrPage {

    /** 供 MainActivity 回接的能力 */
    public interface Host {
        /** 上传/识别期间保持屏幕常亮 */
        void onAsrBusy(boolean busy);

        /** 跳到「文件」页（本地没有音频时引导用户去下载） */
        void goFiles();
    }

    /** 系统文件选择器的请求码（MainActivity 转发结果） */
    public static final int REQ_PICK_AUDIO = 1055;
    /** 目录选择器（SAF）的请求码：重装后重新枚举「下载/RecordCard」 */
    public static final int REQ_PICK_TREE = 1056;

    private static final String PREF = "asr_picked";
    private static final String K_PICKED = "uris";
    private static final String K_TREE = "tree_uri";
    private static final String K_LOCAL_HOST = "local_host";
    private static final int MAX_PICKED = 5;
    /** 结果展示上限，超过只展示前 N 字（复制仍是全文，A-M09） */
    private static final int MAX_DISPLAY_CHARS = 20000;

    private final Activity act;
    private final Host host;
    private final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
    private final View root;

    private final EditText etUrl;
    private final EditText etKey;
    private final EditText etModel;
    private final EditText etLang;
    private final TextView tvWarn;
    private final Button btnSave;
    private final Button btnTest;
    private final Button btnLocal;
    private final Button btnHealth;
    private final TextView tvLocalHint;

    private final Spinner spAudio;
    private final TextView tvAudioInfo;
    private final TextView tvAudioEmpty;
    private final Button btnRefresh;
    private final Button btnPick;
    private final Button btnScanDir;

    private final ProgressBar pbAsr;
    private final TextView tvAsrStatus;
    private final Button btnStart;
    private final Button btnCancel;
    private final Button btnCopy;
    private final Button btnSaveTxt;
    private final Button btnGoFiles;
    private final TextView tvAsrResult;
    private final TextView tvAsrResultMeta;

    private final List<LocalAudio> audioList = new ArrayList<>();
    private final List<String> audioLabels = new ArrayList<>();
    private final ArrayAdapter<String> audioAdapter;

    private volatile boolean running = false;
    private volatile boolean refreshing = false;
    private volatile AsrClient.Call currentCall;
    private String lastText = "";
    /** 最近一次转写的录音名，用于生成同名 .txt */
    private String lastAudioName = "";
    /** 最近一次转写的录音指纹（sha256），为空表示未算成功 */
    private String lastSha = "";
    /** 最近一次转写服务返回的模型/引擎/耗时（写 record.json 用） */
    private String lastModel = "";
    private String lastEngine = "";
    private long lastElapsedMs = 0;
    /** 转写去重库（files/asr_jobs.json），懒加载 */
    private AsrJobStore jobStore;
    /** 人声门禁只读文件头部，避免超大文件整块进内存 */
    private static final int GATE_HEAD_BYTES = 8 * 1024 * 1024;
    /** 局域网扫描中，避免重复点 */
    private volatile boolean scanning = false;

    public AsrPage(Activity act, Host host) {
        this.act = act;
        this.host = host;
        this.root = LayoutInflater.from(act).inflate(R.layout.page_asr, null, false);

        etUrl = root.findViewById(R.id.etAsrUrl);
        etKey = root.findViewById(R.id.etAsrKey);
        etModel = root.findViewById(R.id.etAsrModel);
        etLang = root.findViewById(R.id.etAsrLang);
        tvWarn = root.findViewById(R.id.tvAsrWarn);
        btnSave = root.findViewById(R.id.btnAsrSave);
        btnTest = root.findViewById(R.id.btnAsrTest);
        btnLocal = root.findViewById(R.id.btnAsrLocal);
        btnHealth = root.findViewById(R.id.btnAsrHealth);
        tvLocalHint = root.findViewById(R.id.tvAsrLocalHint);

        spAudio = root.findViewById(R.id.spAsrAudio);
        tvAudioInfo = root.findViewById(R.id.tvAsrAudioInfo);
        tvAudioEmpty = root.findViewById(R.id.tvAsrAudioEmpty);
        btnRefresh = root.findViewById(R.id.btnAsrRefresh);
        btnPick = root.findViewById(R.id.btnAsrPick);
        btnScanDir = root.findViewById(R.id.btnAsrScanDir);

        pbAsr = root.findViewById(R.id.pbAsr);
        tvAsrStatus = root.findViewById(R.id.tvAsrStatus);
        btnStart = root.findViewById(R.id.btnAsrStart);
        btnCancel = root.findViewById(R.id.btnAsrCancel);
        btnCopy = root.findViewById(R.id.btnAsrCopy);
        btnSaveTxt = root.findViewById(R.id.btnAsrSaveTxt);
        btnGoFiles = root.findViewById(R.id.btnAsrGoFiles);
        tvAsrResult = root.findViewById(R.id.tvAsrResult);
        tvAsrResultMeta = root.findViewById(R.id.tvAsrResultMeta);

        audioAdapter = new ArrayAdapter<>(act, android.R.layout.simple_spinner_item, audioLabels);
        audioAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spAudio.setAdapter(audioAdapter);

        AsrConfig cfg = AsrConfig.load(act);
        etUrl.setText(cfg.url);
        etKey.setText(cfg.apiKey);
        etModel.setText(cfg.model);
        etLang.setText(cfg.language);
        updateWarn();

        // 明文警告随输入实时更新（DEF-03 / A-N08）
        etUrl.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                updateWarn();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        btnSave.setOnClickListener(v -> saveConfig());
        btnTest.setOnClickListener(v -> testConnection());
        btnLocal.setOnClickListener(v -> showLocalPresetDialog());
        btnHealth.setOnClickListener(v -> testHealth());
        btnSaveTxt.setOnClickListener(v -> saveTxt());
        btnRefresh.setOnClickListener(v -> refreshAudio());
        btnPick.setOnClickListener(v -> startPick());
        btnScanDir.setOnClickListener(v -> startScanDir());
        btnGoFiles.setOnClickListener(v -> {
            if (host != null) {
                host.goFiles();
            }
        });
        btnStart.setOnClickListener(v -> startTranscribe());
        btnCancel.setOnClickListener(v -> cancelRunning());
        btnCopy.setOnClickListener(v -> copyResult());
        spAudio.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateSelectedInfo();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        refreshAudio();
    }

    public View root() {
        return root;
    }

    /** 每次切到本页时调用：刷新本地音频列表（下载完回到本页能立刻看到） */
    public void onShown() {
        if (!running && !refreshing) {
            refreshAudio();
        }
        updateWarn();
    }

    /** 页面销毁：中断在途请求，避免线程持有 Activity（A-S03） */
    public void onDestroy() {
        AsrClient.Call c = currentCall;
        if (c != null) {
            c.cancel();
        }
        currentCall = null;
        running = false;
        WorkService.setCancelHandler(WorkService.TASK_ASR, null);
        if (WorkService.isRunning(WorkService.TASK_ASR)) {
            // 页面关闭时不要留下一个永远不结束的前台通知。
            // 带任务 id：只结束本页的转写任务，绝不误杀仍在跑的批量下载（AUD-09）。
            WorkService.fail(appCtx(), WorkService.TASK_ASR, "页面已关闭，转写中止");
        }
        h.removeCallbacksAndMessages(null);
    }

    /** 服务/通知栏需要应用级 Context（Activity 销毁后仍可用） */
    private android.content.Context appCtx() {
        return act.getApplicationContext();
    }

    /** 是否正在上传/识别（MainActivity 据此保持屏幕常亮） */
    public boolean isBusy() {
        return running;
    }

    /* ---------------- 配置 ---------------- */

    private void updateWarn() {
        if (!alive()) {
            return;
        }
        String raw = etUrl.getText().toString().trim();
        if (raw.toLowerCase(Locale.US).startsWith("http://")) {
            tvWarn.setText("当前地址使用明文 HTTP：音频与 API Key 会以未加密方式传输。"
                    + "仅建议用于本机/局域网服务。");
            tvWarn.setVisibility(View.VISIBLE);
        } else {
            tvWarn.setVisibility(View.GONE);
        }
    }

    private AsrConfig collectConfig(boolean notify) {
        AsrConfig c = new AsrConfig();
        c.apiKey = etKey.getText().toString().trim();
        c.model = etModel.getText().toString().trim();
        c.language = etLang.getText().toString().trim();

        String raw = etUrl.getText().toString();
        String err = AsrConfig.validate(raw);
        if (err != null) {
            if (notify) {
                toast(err);
                onStatus(err);
            }
            return null;
        }
        c.url = AsrConfig.normalizeUrl(raw);
        if (!c.url.equals(etUrl.getText().toString())) {
            etUrl.setText(c.url); // 回填规范化结果，让用户看到实际请求地址
        }
        if (c.model.length() == 0) {
            if (notify) {
                toast("请填写模型名称，例如 whisper-1");
            }
            return null;
        }
        updateWarn();
        return c;
    }

    private void saveConfig() {
        final AsrConfig c = collectConfig(true);
        if (c == null) {
            return;
        }
        if (c.isInsecure() && !alive()) {
            return;
        }
        if (c.isInsecure()) {
            // 明文地址需显式确认（A-S02）
            AlertDialog.Builder b = new AlertDialog.Builder(act)
                    .setTitle("使用明文 HTTP 传输？")
                    .setMessage("该地址为 http，录音内容与 API Key 会以明文在网络上传输。"
                            + "仅在信任的局域网内使用。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("仍要保存", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            c.save(act);
                            onStatus("配置已保存（明文 HTTP）");
                            toast("配置已保存");
                        }
                    });
            b.show();
            return;
        }
        c.save(act);
        onStatus("配置已保存");
        toast("配置已保存");
    }

    /* ---------------- 局域网本地服务 ---------------- */

    /** 「使用本地服务」：填电脑 IP（可扫描同网段），自动生成 18080 的 OpenAI 兼容地址 */
    private void showLocalPresetDialog() {
        if (!alive()) {
            return;
        }
        final EditText et = new EditText(act);
        et.setHint("电脑 IP，例如 192.168.1.10 或 192.168.1.10:18080");
        et.setSingleLine(true);
        et.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        String last = act.getSharedPreferences(PREF, Activity.MODE_PRIVATE)
                .getString(K_LOCAL_HOST, "");
        if (last != null && last.length() > 0) {
            et.setText(last);
        } else {
            String ip = LocalService.localIpv4();
            if (ip.length() > 0) {
                String[] p = ip.split("\\.");
                if (p.length == 4) {
                    et.setText(p[0] + "." + p[1] + "." + p[2] + ".1");
                }
            }
        }
        TextView tip = new TextView(act);
        tip.setText("手机与电脑需连同一个 Wi-Fi。电脑端启动 local-asr 后默认监听 18080 端口；"
                + "不确定 IP 可点「扫描局域网」。");
        tip.setTextSize(12);
        tip.setTextColor(0xFF666666);
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * act.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(tip);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad / 2;
        box.addView(et, lp);

        new AlertDialog.Builder(act)
                .setTitle("使用局域网本地服务")
                .setView(box)
                .setNegativeButton("取消", null)
                .setNeutralButton("扫描局域网", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        scanLanAsync();
                    }
                })
                .setPositiveButton("填入", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        applyLocalHost(et.getText().toString());
                    }
                })
                .show();
    }

    private void applyLocalHost(String raw) {
        String host = LocalService.normalizeHost(raw);
        if (host.length() == 0) {
            toast("地址格式不正确，请填电脑的 IPv4，例如 192.168.1.10");
            return;
        }
        int port = LocalService.portOf(raw);
        String url = LocalService.transcriptionUrl(host, port);
        etUrl.setText(url);
        String model = etModel.getText().toString().trim();
        if (model.length() == 0 || model.equals(AsrConfig.DEFAULT_MODEL)) {
            // 本地服务通常忽略模型名，但接口要求必填
            etModel.setText(LocalService.DEFAULT_MODEL);
        }
        if (etKey.getText().toString().trim().length() == 0) {
            etKey.setHint("本地服务无鉴权，可留空");
        }
        act.getSharedPreferences(PREF, Activity.MODE_PRIVATE).edit()
                .putString(K_LOCAL_HOST, port == LocalService.DEFAULT_PORT ? host : host + ":" + port)
                .apply();
        tvLocalHint.setText("已填入本地服务：" + LocalService.healthUrl(url)
                + "\n点「检测服务」确认在线后，即可开始转写（结果可保存为 .txt）。");
        onStatus("已填入本地服务地址，点「检测服务」确认在线");
    }

    /** 扫描同网段 18080 端口；结果供用户点选 */
    private void scanLanAsync() {
        if (scanning) {
            toast("正在扫描中，请稍候…");
            return;
        }
        final String ip = LocalService.localIpv4();
        if (ip.length() == 0) {
            tvLocalHint.setText("没取到手机的 Wi-Fi 地址。请确认已连接 Wi-Fi，或直接手填电脑 IP。");
            toast("未获取到手机 Wi-Fi 地址，请手动输入电脑 IP");
            return;
        }
        scanning = true;
        tvLocalHint.setText("正在扫描 " + ip + " 所在网段的 18080 端口…（约 10~20 秒）");
        onStatus("正在扫描局域网…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<String> found = LocalService.scanLan(ip, LocalService.DEFAULT_PORT, 250, null);
                // 额外探测本机回环 127.0.0.1：手机上有本机服务、或用
                // `adb reverse tcp:18080 tcp:18080` 把电脑服务映射到手机时可直接连通，
                // 也是真机 USB 调试排查的常用路径（不通就不列出来，避免误导）。
                try {
                    LocalService.probe(LocalService.healthUrl("127.0.0.1"), 1200, 1200);
                    if (!found.contains("127.0.0.1")) {
                        found.add(0, "127.0.0.1");
                    }
                } catch (Throwable ignored) {
                }
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        scanning = false;
                        if (!alive()) {
                            return;
                        }
                        if (found.isEmpty()) {
                            tvLocalHint.setText("未发现本地服务。请确认电脑已启动 local-asr、与手机同网段，"
                                    + "并放行防火墙的 18080 端口；也可以手动填入电脑 IP。");
                            onStatus("未发现局域网本地服务");
                            toast("未发现本地服务，可手动填电脑 IP");
                        } else {
                            showScanResultDialog(found);
                        }
                    }
                });
            }
        }, "cb08-lan-scan").start();
    }

    private void showScanResultDialog(final List<String> hosts) {
        onStatus("发现 " + hosts.size() + " 个候选本地服务");
        tvLocalHint.setText("发现 " + hosts.size() + " 个候选，点选后会自动填入地址。");
        final String[] labels = new String[hosts.size()];
        for (int i = 0; i < hosts.size(); i++) {
            labels[i] = hosts.get(i) + ":" + LocalService.DEFAULT_PORT;
        }
        new AlertDialog.Builder(act)
                .setTitle("选择本地服务")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        applyLocalHost(hosts.get(which));
                        testHealth();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 「检测服务」：GET /health，显示在线/引擎/模型/版本 */
    private void testHealth() {
        if (running) {
            return;
        }
        String raw = etUrl.getText().toString().trim();
        final String health = LocalService.healthUrl(raw);
        if (health.length() == 0) {
            toast("请先填写服务地址，或点「使用本地服务」");
            return;
        }
        tvLocalHint.setText("正在检测 " + health + " …");
        onStatus("正在检测本地服务…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String body = LocalService.probe(health, 4000, 6000);
                    final LocalService.Info info = LocalService.parseHealth(body);
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            if (alive()) {
                                showHealthResult(health, info, null);
                            }
                        }
                    });
                } catch (final Throwable e) {
                    final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            if (alive()) {
                                showHealthResult(health, null, msg);
                            }
                        }
                    });
                }
            }
        }, "cb08-health").start();
    }

    private void showHealthResult(String health, LocalService.Info info, String error) {
        String title;
        String body;
        if (error != null) {
            title = "本地服务不可用";
            body = error + "\n\n请逐项检查：\n"
                    + "1. 手机与电脑连同一个 Wi-Fi；\n"
                    + "2. 电脑端已启动 local-asr（监听 18080）；\n"
                    + "3. 电脑防火墙已放行 18080（专用网络）；\n"
                    + "4. 地址示例：http://192.168.1.10:18080/v1/audio/transcriptions。";
            tvLocalHint.setText("本地服务不可用：" + error);
            onStatus("检测失败：" + error);
        } else {
            title = "本地服务在线";
            String meta = info.describe();
            String raw = info.raw == null ? "" : info.raw;
            if (raw.length() > 300) {
                raw = raw.substring(0, 300) + "…";
            }
            body = meta + "\n\n" + health + "\n\n" + raw;
            tvLocalHint.setText("本地服务在线：" + meta + "\n" + health);
            onStatus("本地服务在线 · " + meta);
        }
        if (!alive()) {
            return;
        }
        new AlertDialog.Builder(act)
                .setTitle(title)
                .setMessage(body)
                .setPositiveButton("知道了", null)
                .show();
    }

    /* ---------------- 保存 txt ---------------- */

    private void saveTxt() {
        if (lastText.length() == 0) {
            toast("还没有可保存的转写文本");
            return;
        }
        try {
            String where = AsrTextFile.saveWithRecord(act, lastAudioName, lastText,
                    lastModel, lastEngine, lastElapsedMs, lastSha, "auto");
            onStatus("文本已保存：" + where);
            toast("已保存 " + where + "（含同名 .json 元数据）");
        } catch (Throwable e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            onStatus("保存文本失败：" + msg);
            toast("保存失败：" + msg);
        }
    }

    /* ---------------- 本地音频 ---------------- */

    private void refreshAudio() {
        if (refreshing) {
            return;
        }
        refreshing = true;
        if (alive()) {
            tvAudioInfo.setText("正在读取本地录音…");
        }
        final String[] picked = loadPicked();
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<LocalAudio> items = new ArrayList<>();
                for (String u : picked) {
                    try {
                        LocalAudio a = LocalAudio.fromUri(act, android.net.Uri.parse(u));
                        if (a.name != null && a.name.length() > 0) {
                            items.add(a);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                boolean ok = true;
                try {
                    LocalAudio.Result res = LocalAudio.query(act);
                    ok = res.ok;
                    for (LocalAudio a : res.items) {
                        if (!containsAudio(items, a)) {
                            items.add(a);
                        }
                    }
                } catch (Throwable t) {
                    ok = false;
                }
                // SAF 授权的目录（重装后仍能看到历史录音）
                String tree = loadTree();
                if (tree.length() > 0) {
                    try {
                        LocalAudio.Result tr = LocalAudio.queryTree(act, android.net.Uri.parse(tree));
                        for (LocalAudio a : tr.items) {
                            if (!containsAudio(items, a)) {
                                items.add(a);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                final List<LocalAudio> fin = items;
                final boolean fok = ok;
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        refreshing = false;
                        applyAudioList(fin, fok);
                    }
                });
            }
        }, "cb08-asr-list").start();
    }

    private void applyAudioList(List<LocalAudio> list, boolean ok) {
        if (!alive()) {
            return;
        }
        audioList.clear();
        audioList.addAll(list);
        audioLabels.clear();
        for (LocalAudio a : audioList) {
            audioLabels.add(labelOf(a));
        }
        audioAdapter.notifyDataSetChanged();

        boolean empty = audioList.isEmpty();
        spAudio.setVisibility(empty ? View.GONE : View.VISIBLE);
        tvAudioEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) {
            tvAudioInfo.setText(ok ? "未找到已下载的录音" : "读取本地文件失败");
            tvAudioEmpty.setText(ok
                    ? "本地还没有已下载的录音。请先到「文件」页把录音下载到手机；"
                    + "也可以点「从手机里选择音频文件…」，或「扫描「下载/RecordCard」目录」"
                    + "（重装应用后历史录音会这样找回）。"
                    : "读取本地录音列表失败（可能是系统媒体库异常）。"
                    + "请用「从手机里选择音频文件…」或「扫描下载目录」手动挑选。");
        } else {
            tvAudioInfo.setText("共 " + audioList.size() + " 个 · 取自已下载录音");
        }
        updateSelectedInfo();
        updateButtons();
        if (!empty && loadTree().length() > 0) {
            onStatus("已加载 " + audioList.size() + " 个录音（含已授权目录）");
        }
    }

    private void updateSelectedInfo() {
        if (!alive() || audioList.isEmpty()) {
            return;
        }
        int i = spAudio.getSelectedItemPosition();
        if (i < 0 || i >= audioList.size()) {
            return;
        }
        LocalAudio a = audioList.get(i);
        SimpleDateFormat f = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
        tvAudioInfo.setText(Protocol.formatSize(a.size) + " · " + f.format(new Date(a.modified)));
    }

    private static String labelOf(LocalAudio a) {
        String name = a.name == null ? "" : a.name;
        return name + "（" + Protocol.formatSize(a.size) + "）";
    }

    /**
     * 同一录音可能同时出现在 MediaStore 与 SAF 目录里（重装后尤其常见，URI 不同但文件相同）。
     * 除 URI 外再按「文件名 + 体积」判重，避免下拉框出现重复条目。
     */
    static boolean sameAudio(LocalAudio a, LocalAudio b) {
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

    private static boolean containsAudio(List<LocalAudio> list, LocalAudio a) {
        for (LocalAudio x : list) {
            if (sameAudio(x, a)) {
                return true;
            }
        }
        return false;
    }

    /* ---------------- 手动选择的文件（持久化，A-M10） ---------------- */

    private String[] loadPicked() {
        try {
            Set<String> s = act.getSharedPreferences(PREF, Activity.MODE_PRIVATE)
                    .getStringSet(K_PICKED, null);
            if (s == null) {
                return new String[0];
            }
            return s.toArray(new String[0]);
        } catch (Exception e) {
            return new String[0];
        }
    }

    private void addPicked(String uri) {
        try {
            Set<String> s = new LinkedHashSet<>();
            s.add(uri);
            for (String x : loadPicked()) {
                if (!x.equals(uri) && s.size() < MAX_PICKED) {
                    s.add(x);
                }
            }
            act.getSharedPreferences(PREF, Activity.MODE_PRIVATE).edit()
                    .putStringSet(K_PICKED, s).apply();
        } catch (Exception ignored) {
        }
    }

    /* ---------------- 系统文件选择器 ---------------- */

    private void startPick() {
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            i.setType("audio/*");
            i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.startActivityForResult(i, REQ_PICK_AUDIO);
        } catch (Exception e) {
            toast("没有可用的文件选择器");
        }
    }

    /** 选择「下载/RecordCard」目录：一次授权，长期生效（重装后也能枚举） */
    private void startScanDir() {
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            act.startActivityForResult(i, REQ_PICK_TREE);
        } catch (Exception e) {
            toast("没有可用的目录选择器，请用「从手机里选择音频文件」");
        }
    }

    /** MainActivity 在 onActivityResult 里转发（目录授权） */
    public void onPickedTree(android.net.Uri treeUri) {
        if (treeUri == null || !alive()) {
            return;
        }
        try {
            act.getContentResolver().takePersistableUriPermission(treeUri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        act.getSharedPreferences(PREF, Activity.MODE_PRIVATE).edit()
                .putString(K_TREE, treeUri.toString()).apply();
        onStatus("已授权目录，正在扫描…");
        refreshAudio();
        toast("已授权目录，之后即使重装也能看到这里的录音");
    }

    private String loadTree() {
        try {
            String s = act.getSharedPreferences(PREF, Activity.MODE_PRIVATE).getString(K_TREE, "");
            return s == null ? "" : s;
        } catch (Exception e) {
            return "";
        }
    }

    /** MainActivity 在 onActivityResult 里转发 */
    public void onPicked(android.net.Uri uri) {
        if (uri == null || !alive()) {
            return;
        }
        try {
            act.getContentResolver().takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        LocalAudio a = LocalAudio.fromUri(act, uri);
        if (!isSupportedName(a.name)) {
            toast("不支持的文件类型：" + a.name + "（支持 wav/opus/mp3/m4a/amr/ogg）");
            return;
        }
        for (int i = 0; i < audioList.size(); i++) {
            LocalAudio x = audioList.get(i);
            if (x.uri != null && x.uri.equals(uri)) {
                spAudio.setSelection(i);
                updateSelectedInfo(); // 位置不变时 onItemSelected 不触发（DEF-02）
                onStatus("已选择：" + a.name);
                return;
            }
        }
        audioList.add(0, a);
        audioLabels.add(0, labelOf(a));
        audioAdapter.notifyDataSetChanged();
        spAudio.setVisibility(View.VISIBLE);
        tvAudioEmpty.setVisibility(View.GONE);
        spAudio.setSelection(0);
        updateSelectedInfo();
        updateButtons();
        addPicked(uri.toString());
        onStatus("已选择：" + a.name);
    }

    private static boolean isSupportedName(String name) {
        if (name == null) {
            return false;
        }
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".wav") || n.endsWith(".opus") || n.endsWith(".mp3")
                || n.endsWith(".m4a") || n.endsWith(".amr") || n.endsWith(".ogg")
                || n.endsWith(".aac") || n.endsWith(".flac");
    }

    /* ---------------- 转写 ---------------- */

    private void startTranscribe() {
        if (running) {
            return;
        }
        final AsrConfig cfg = collectConfig(true);
        if (cfg == null) {
            return;
        }
        int i = spAudio.getSelectedItemPosition();
        if (i < 0 || i >= audioList.size()) {
            toast("请先选择要转写的录音（本地无录音时请先到「文件」页下载）");
            return;
        }
        final LocalAudio audio = audioList.get(i);
        if (!isSupportedName(audio.name)) {
            toast("该文件类型可能不被服务支持：" + audio.name);
        }
        cfg.save(act);
        preflight(cfg, audio);
    }

    /**
     * 上传前预检（后台线程）：人声门禁（AudioGate）+ 录音指纹去重（AsrJobStore）。
     *
     * 为什么：静音/误触录音上传只会白等或白白消耗云转写额度；同一段录音重复
     * 上传也会重复计费。预检只读文件头做门禁，并用 sha256 查本地去重库。
     */
    private void preflight(final AsrConfig cfg, final LocalAudio audio) {
        setRunning(true, "正在检查录音…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final byte[] head = readHead(audio, GATE_HEAD_BYTES);
                final AudioGate.Result gate = head == null ? null : AudioGate.analyze(head);
                final String sha = sha256Of(audio);
                AsrJobStore.Job prev = null;
                try {
                    prev = sha == null ? null : store().find(sha);
                } catch (Throwable ignored) {
                }
                final AsrJobStore.Job fprev = prev;
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!alive()) {
                            running = false;
                            return;
                        }
                        confirmAndStart(cfg, audio, gate, sha, fprev);
                    }
                });
            }
        }, "cb08-asr-pre").start();
    }

    /** 预检结果需要提醒时弹二次确认；否则直接开始转写。 */
    private void confirmAndStart(final AsrConfig cfg, final LocalAudio audio,
                                 final AudioGate.Result gate, final String sha,
                                 final AsrJobStore.Job prev) {
        StringBuilder warn = new StringBuilder();
        if (gate != null && gate.suspicious) {
            // gate.reason 已含关键数字（时长或人声占比），不再重复拼接，避免文案冗余
            warn.append("· ").append(gate.reason == null ? "疑似空录音" : gate.reason);
            if (gate.durationSec > 0 && (gate.reason == null || !gate.reason.contains("时长"))) {
                warn.append("（时长 ")
                        .append(String.format(Locale.US, "%.1fs", gate.durationSec))
                        .append("）");
            }
            warn.append('\n');
        }
        if (prev != null) {
            warn.append("· 该录音已转写过（").append(fmtTime(prev.atMs))
                    .append("，状态 ").append(statusText(prev.status)).append("）\n");
        }
        if (warn.length() == 0) {
            beginTranscribe(cfg, audio, sha);
            return;
        }
        setRunning(false, null);
        new AlertDialog.Builder(act)
                .setTitle("转写前确认")
                .setMessage("检测到以下情况，仍要继续吗？\n\n" + warn)
                .setPositiveButton("继续转写", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        beginTranscribe(cfg, audio, sha);
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        onStatus("已取消");
                    }
                })
                .show();
    }

    /** 真正开始上传转写（预检/确认之后调用）。 */
    private void beginTranscribe(final AsrConfig cfg, final LocalAudio audio,
                                 final String sha) {
        final AsrClient.Call call;
        try {
            call = AsrClient.fileCall(act, cfg, audio);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            onStatus("无法开始转写：" + msg);
            toast(msg);
            return;
        }

        lastText = "";
        lastAudioName = audio.name == null ? "" : audio.name;
        lastSha = sha == null ? "" : sha;
        lastModel = "";
        lastEngine = "";
        lastElapsedMs = 0;
        tvAsrResult.setText("");
        tvAsrResultMeta.setText("");
        tvAsrResultMeta.setVisibility(View.GONE);
        btnCopy.setVisibility(View.GONE);
        btnSaveTxt.setVisibility(View.GONE);
        currentCall = call;
        setRunning(true, "准备上传…");
        boolean started = WorkService.start(appCtx(), WorkService.TASK_ASR,
                "语音转写", "准备上传 " + audio.name + "…");
        if (!started) {
            // 已有另一个长任务（批量下载）占着前台服务：不要抢占，直接提示用户
            setRunning(false, null);
            currentCall = null;
            try {
                call.cancel();
            } catch (Throwable ignored) {
            }
            toast("当前有批量下载任务在进行，请等它结束或先在通知栏取消后再转写");
            return;
        }
        WorkService.setCancelHandler(WorkService.TASK_ASR, new WorkService.CancelHandler() {
            @Override
            public void onCancelRequested() {
                cancelRunning();
            }
        });

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    AsrClient.Result r = call.execute(new AsrClient.Progress() {
                        @Override
                        public void onProgress(final int percent, final String phase) {
                            h.post(new Runnable() {
                                @Override
                                public void run() {
                                    onStatus(phase);
                                    WorkService.update(appCtx(), WorkService.TASK_ASR, percent, phase);
                                }
                            });
                        }
                    });
                    final AsrClient.Result fr = r;
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            onResult(fr, audio);
                        }
                    });
                } catch (final Throwable e) {
                    final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            onFailed(msg);
                        }
                    });
                } finally {
                    currentCall = null;
                }
            }
        }, "cb08-asr").start();
    }

    /** 把本次转写记进去重库（后台线程写盘，避免主线程 IO）。 */
    private void rememberJob(final String status) {
        final String sha = lastSha;
        if (sha == null || sha.length() == 0) {
            return;
        }
        final String name = lastAudioName;
        final String model = lastModel;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    store().record(sha, name, status, model);
                } catch (Throwable ignored) {
                }
            }
        }, "cb08-asr-jobs").start();
    }

    /** 懒加载去重库：存放在应用私有目录，卸载即清空（不涉及用户数据）。 */
    private AsrJobStore store() {
        if (jobStore == null) {
            jobStore = new AsrJobStore(new File(act.getFilesDir(), "asr_jobs.json"));
        }
        return jobStore;
    }

    /** 读取文件头部若干字节（人声门禁用；失败返回 null，不阻断流程）。 */
    private byte[] readHead(LocalAudio a, int max) {
        InputStream in = null;
        try {
            in = a.open(act);
            byte[] buf = new byte[max];
            int n = 0;
            while (n < max) {
                int r = in.read(buf, n, max - n);
                if (r < 0) {
                    break;
                }
                n += r;
            }
            if (n <= 0) {
                return null;
            }
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        } catch (Throwable t) {
            return null;
        } finally {
            Down.closeQuietly(in);
        }
    }

    /** 计算录音 sha256（去重主键）；失败返回 null。 */
    private String sha256Of(LocalAudio a) {
        InputStream in = null;
        try {
            in = a.open(act);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) > 0) {
                md.update(buf, 0, r);
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        } finally {
            Down.closeQuietly(in);
        }
    }

    private static String fmtTime(long ms) {
        try {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.US)
                    .format(new Date(ms));
        } catch (Throwable t) {
            return "-";
        }
    }

    private static String statusText(String status) {
        if (status == null) {
            return "未知";
        }
        if ("done".equals(status)) {
            return "已完成";
        }
        if ("empty".equals(status)) {
            return "空文本";
        }
        if ("failed".equals(status)) {
            return "失败";
        }
        return status;
    }

    private void testConnection() {
        if (running) {
            return;
        }
        final AsrConfig cfg = collectConfig(true);
        if (cfg == null) {
            return;
        }
        final AsrClient.Call call;
        try {
            call = AsrClient.selfTestCall(cfg);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            onStatus("无法测试：" + msg);
            toast(msg);
            return;
        }
        cfg.save(act);
        currentCall = call;
        setRunning(true, "正在测试连接（上传 0.5 秒静音）…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    AsrClient.Result r = call.execute(new AsrClient.Progress() {
                        @Override
                        public void onProgress(int percent, final String phase) {
                            h.post(new Runnable() {
                                @Override
                                public void run() {
                                    onStatus(phase);
                                }
                            });
                        }
                    });
                    final boolean hasText = r != null && r.text != null && r.text.trim().length() > 0;
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            setRunning(false, hasText
                                    ? "连接正常（服务返回 200 并带回文本），可以开始转写"
                                    : "连接正常（服务返回 200），但静音样本没有文本输出；"
                                    + "若真实录音仍无结果，请检查模型是否支持该语言");
                            toast("连接正常");
                        }
                    });
                } catch (final Throwable e) {
                    final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    final boolean reachable = isSilenceRejected(msg);
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            if (reachable) {
                                // 本地 ASR（SenseVoice 等）对静音样本回 422 no_speech：服务其实是通的
                                setRunning(false, "连接正常（服务已连通；静音样本被判定为无人声，属正常现象，"
                                        + "可直接开始转写）");
                                toast("连接正常");
                            } else {
                                setRunning(false, "连接失败：" + msg);
                                toast("连接失败");
                            }
                        }
                    });
                } finally {
                    currentCall = null;
                }
            }
        }, "cb08-asr-test").start();
    }

    private void cancelRunning() {
        final AsrClient.Call c = currentCall;
        if (c != null) {
            c.cancel(); // 同时断开连接，让等待响应阶段也能立即退出（A-S03）
        }
        onStatus("正在取消…");
        WorkService.update(appCtx(), WorkService.TASK_ASR, WorkService.percent(), "正在取消…");
        // 兜底：底层阻塞读偶发不返回时，3 秒后强制复位，避免 UI 永远卡在“正在取消…”；
        // 用 currentCall 标识判断，防止误杀 3 秒内新发起的任务。
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (running && currentCall == c) {
                    onFailed("已取消（等待超时，已强制结束）");
                }
            }
        }, 3000L);
    }

    private void onResult(AsrClient.Result r, LocalAudio audio) {
        if (!alive()) {
            running = false;
            return;
        }
        setRunning(false, null);
        WorkService.setCancelHandler(WorkService.TASK_ASR, null);
        lastModel = r.model == null ? "" : r.model;
        lastEngine = r.engine == null ? "" : r.engine;
        lastElapsedMs = r.serverMs > 0 ? r.serverMs : r.elapsedMs;
        lastText = r.text == null ? "" : r.text.trim();
        if (lastText.length() == 0) {
            rememberJob("empty");
            tvAsrResult.setText("");
            onStatus("识别完成，但没有返回文本（可能是静音或服务未识别）");
            btnCopy.setVisibility(View.GONE);
            btnSaveTxt.setVisibility(View.GONE);
            WorkService.finish(appCtx(), WorkService.TASK_ASR, "转写完成，但服务没有返回文本");
            return;
        }
        rememberJob("done");
        if (lastText.length() > MAX_DISPLAY_CHARS) {
            tvAsrResult.setText(lastText.substring(0, MAX_DISPLAY_CHARS));
            onStatus("转写完成 · 共 " + lastText.length() + " 字 · 仅显示前 "
                    + MAX_DISPLAY_CHARS + " 字，点「复制文本」可获取全文");
        } else {
            tvAsrResult.setText(lastText);
            onStatus("转写完成 · 共 " + lastText.length() + " 字 · 已识别 " + audio.name);
        }
        btnCopy.setVisibility(View.VISIBLE);
        btnSaveTxt.setVisibility(View.VISIBLE);
        String meta = r.metaText();
        if (meta != null && meta.length() > 0) {
            tvAsrResultMeta.setText(meta);
            tvAsrResultMeta.setVisibility(View.VISIBLE);
        } else {
            tvAsrResultMeta.setVisibility(View.GONE);
        }
        WorkService.finish(appCtx(), WorkService.TASK_ASR, "转写完成 · 共 " + lastText.length() + " 字");
    }

    private void onFailed(String msg) {
        if (!alive()) {
            running = false;
            return;
        }
        boolean cancelled = msg != null && msg.contains("已取消");
        setRunning(false, cancelled ? "已取消" : ("转写失败：" + msg));
        WorkService.setCancelHandler(WorkService.TASK_ASR, null);
        if (cancelled) {
            WorkService.finish(appCtx(), WorkService.TASK_ASR, "已取消转写");
        } else {
            WorkService.fail(appCtx(), WorkService.TASK_ASR, "转写失败：" + msg);
        }
    }

    private void setRunning(boolean r, String status) {
        running = r;
        if (!alive()) {
            return;
        }
        pbAsr.setVisibility(r ? View.VISIBLE : View.GONE);
        btnCancel.setVisibility(r ? View.VISIBLE : View.GONE);
        btnStart.setEnabled(!r && !audioList.isEmpty());
        btnTest.setEnabled(!r);
        btnSave.setEnabled(!r);
        btnRefresh.setEnabled(!r);
        btnPick.setEnabled(!r);
        btnScanDir.setEnabled(!r);
        btnLocal.setEnabled(!r);
        btnHealth.setEnabled(!r);
        spAudio.setEnabled(!r);
        if (status != null) {
            onStatus(status);
        }
        if (host != null) {
            host.onAsrBusy(r);
        }
    }

    private void updateButtons() {
        if (running) {
            return;
        }
        btnStart.setEnabled(!audioList.isEmpty());
    }

    private void onStatus(String s) {
        if (alive()) {
            tvAsrStatus.setText(s);
        }
    }

    private void copyResult() {
        if (lastText.length() == 0) {
            return;
        }
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    act.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                toast("剪贴板不可用");
                return;
            }
            cm.setPrimaryClip(android.content.ClipData.newPlainText("CB08 ASR", lastText));
            toast("已复制 " + lastText.length() + " 字");
        } catch (Exception e) {
            toast("复制失败：" + e.getMessage());
        }
    }

    private boolean alive() {
        return !act.isFinishing() && !act.isDestroyed();
    }

    /**
     * 「测试连接」用的是 0.5 秒静音样本；本地 ASR（SenseVoice 等）会按 VAD 判成无人声并回
     * HTTP 422（body 含 no_speech / 静音 / 无声）。这恰好证明服务可达，不应报「连接失败」。
     */
    static boolean isSilenceRejected(String msg) {
        if (msg == null) {
            return false;
        }
        String lower = msg.toLowerCase(Locale.US);
        return lower.contains("http 422")
                && (lower.contains("no_speech") || msg.contains("静音") || msg.contains("无声"));
    }

    private void toast(String s) {
        if (alive()) {
            Toast.makeText(act, s, Toast.LENGTH_SHORT).show();
        }
    }
}
