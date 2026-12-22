package com.cb08.recordcard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/** 文件页面：查看 / 删除录音卡内文件，并下载到手机 */
public class FilesPage {

    private final Activity act;
    private final RecordCard card;
    private final View root;

    private final TextView tvFileSummary;
    private final Button btnReload;
    private final Button btnDownloadAll;
    private final Button btnDeleteAll;
    private final ProgressBar pbList;
    private final ListView lvFiles;
    private final TextView tvEmpty;

    private final View downloadBar;
    private final TextView tvDlName;
    private final TextView tvDlPct;
    private final ProgressBar pbDownload;
    private final TextView tvDlStat;
    private final Button btnCancelDl;

    private final FileAdapter adapter = new FileAdapter();
    private final List<FileEntry> files = new ArrayList<>();

    private boolean connected = false;
    private boolean busy = false;

    /* 批量下载队列 */
    private final List<FileEntry> queue = new ArrayList<>();
    private final List<FileEntry> failedEntries = new ArrayList<>();
    private boolean batching = false;
    private int batchTotal = 0;
    private int batchDone = 0;
    private int batchFailed = 0;

    /* 当前下载 */
    private FileEntry current;
    private int currentPercent = 0;
    private long lastProgressAt = 0;
    private int lastProgressPct = -1;

    public FilesPage(Activity act, final RecordCard card) {
        this.act = act;
        this.card = card;
        this.root = LayoutInflater.from(act).inflate(R.layout.page_files, null, false);

        tvFileSummary = root.findViewById(R.id.tvFileSummary);
        btnReload = root.findViewById(R.id.btnReload);
        btnDownloadAll = root.findViewById(R.id.btnDownloadAll);
        btnDeleteAll = root.findViewById(R.id.btnDeleteAll);
        pbList = root.findViewById(R.id.pbList);
        lvFiles = root.findViewById(R.id.lvFiles);
        tvEmpty = root.findViewById(R.id.tvEmpty);

        downloadBar = root.findViewById(R.id.downloadBar);
        tvDlName = root.findViewById(R.id.tvDlName);
        tvDlPct = root.findViewById(R.id.tvDlPct);
        pbDownload = root.findViewById(R.id.pbDownload);
        tvDlStat = root.findViewById(R.id.tvDlStat);
        btnCancelDl = root.findViewById(R.id.btnCancelDl);

        lvFiles.setAdapter(adapter);
        tvFileSummary.setText("未连接设备"); // 与断开态文案统一（DEF-03）

        btnReload.setOnClickListener(v -> card.loadFiles());
        btnDownloadAll.setOnClickListener(v -> startBatch());
        btnDeleteAll.setOnClickListener(v -> confirmDeleteAll());
        btnCancelDl.setOnClickListener(v -> cancelBatch("已取消批量下载"));
        refreshEmptyState();
    }

    public View root() {
        return root;
    }

    /** 是否处于批量下载中（MainActivity 据此决定是否保持屏幕常亮） */
    public boolean isBatching() {
        return batching;
    }

    /** Activity 是否仍然可以安全弹窗（C-02：销毁后 show() 会抛 BadTokenException） */
    private boolean alive() {
        return !act.isFinishing() && !act.isDestroyed();
    }

    private void showSafe(AlertDialog.Builder b) {
        if (alive()) {
            b.show();
        }
    }

    /** 队列推进放到下一帧，避免"立即失败"时同步递归导致 StackOverflow（M-01） */
    private void postNext() {
        root.post(new Runnable() {
            @Override
            public void run() {
                nextInQueue();
            }
        });
    }

    /* ---------------- 状态更新 ---------------- */

    public void onLinkState(int state) {
        connected = state == BleLink.ST_CONNECTED;
        if (!connected) {
            if (batching) {
                clearBatchState();
                WorkService.fail(ctx(), WorkService.TASK_DOWNLOAD, "设备已断开，批量下载已中止");
            }
            files.clear();
            adapter.notifyDataSetChanged();
            tvFileSummary.setText("未连接设备");
            downloadBar.setVisibility(View.GONE);
            // RecordCard.onState 的断连分支不会回调 onFilesBusy(false)，
            // 只能由本页自己复位「加载中」，否则进度条常驻、空态永不显示（FIX-3）
            resetBusy();
        }
        updateButtons();
        refreshEmptyState();
    }

    private android.content.Context ctx() {
        return act.getApplicationContext();
    }

    public void onReady() {
        connected = true;
        updateButtons();
        card.loadFiles();
    }

    /**
     * 页面重新可见时的兜底（由 MainActivity.select(2) 调用，FIX-3）。
     * 断连后 RecordCard 不会再回调 onFilesBusy(false)，若此时列表还停在「加载中」，
     * 进度条与空态都会卡死；这里主动复位一次。
     */
    public void onShown() {
        if (card.isReady()) {
            return;
        }
        connected = false;
        if (!files.isEmpty()) {
            files.clear();
            adapter.notifyDataSetChanged();
        }
        tvFileSummary.setText("未连接设备");
        downloadBar.setVisibility(View.GONE);
        resetBusy();
    }

    private void updateButtons() {
        boolean r = rowActionEnabled();
        btnReload.setEnabled(r);
        btnDownloadAll.setEnabled(r && !files.isEmpty());
        btnDeleteAll.setEnabled(r && !files.isEmpty());
    }

    /**
     * 行内按钮与顶部按钮同源的可用条件（FIX-4）。
     * 之前行内按钮只判 isDownloading，批量下载中仍可点击 startSingle：
     * 会把 batching 置回 false 并清空队列 → finishBatch 永不执行 → 前台服务通知常驻。
     */
    private boolean rowActionEnabled() {
        return connected && card.isReady() && !card.isDownloading() && !batching;
    }

    /**
     * 统一重置「加载中」骨架：收起进度条、刷新空态、恢复按钮（FIX-3）。
     * onFilesBusy(false, "") 与断连/页面重新可见兜底共用这一份逻辑。
     */
    private void resetBusy() {
        busy = false;
        pbList.setVisibility(View.GONE);
        refreshEmptyState();
        updateButtons();
    }

    /** 批量任务收尾：统一清队列与通知栏「取消」回调，避免前台服务通知常驻（FIX-3/FIX-4） */
    private void clearBatchState() {
        batching = false;
        queue.clear();
        WorkService.setCancelHandler(WorkService.TASK_DOWNLOAD, null);
    }

    public void onFilesBusy(boolean isBusy, String message) {
        if (!isBusy) {
            // 复用 resetBusy：断连/加载结束都走同一套复位，避免漏掉空态与按钮恢复
            resetBusy();
            return;
        }
        busy = true;
        pbList.setVisibility(View.VISIBLE);
        if (message != null && message.length() > 0) {
            tvFileSummary.setText(message);
        }
        // 加载中不应显示「暂无文件」空态（FIX-3）
        refreshEmptyState();
    }

    public void onFileList(List<FileEntry> list, boolean complete) {
        files.clear();
        files.addAll(list);
        adapter.notifyDataSetChanged();
        long total = 0;
        long dur = 0;
        for (FileEntry e : list) {
            total += e.size;
            dur += e.time;
        }
        if (complete && list.isEmpty()) {
            tvFileSummary.setText("设备内暂无录音文件");
        } else {
            tvFileSummary.setText(list.size() + " 个文件 · 设备内共 "
                    + Protocol.formatSize(total) + " · 录音时长 " + Protocol.formatDuration(dur));
        }
        updateButtons();
        refreshEmptyState();
    }

    public void onDeleteResult(boolean ok, String message) {
        Toast.makeText(act, message, Toast.LENGTH_SHORT).show();
        if (ok) {
            card.loadFiles();
        }
    }

    private void refreshEmptyState() {
        boolean showEmpty = files.isEmpty() && !busy;
        tvEmpty.setVisibility(showEmpty ? View.VISIBLE : View.GONE);
        lvFiles.setVisibility(showEmpty ? View.GONE : View.VISIBLE);
        if (showEmpty) {
            tvEmpty.setText(connected
                    ? "设备内暂无文件\n点击「刷新列表」重新获取"
                    : "暂无文件\n请先到「状态」页面连接录音卡");
        }
    }

    /* ---------------- 删除 ---------------- */

    private void confirmDelete(final FileEntry e) {
        // 批量任务期间禁止行内删除，避免与批量下载流程竞争（FIX-4）
        if (batching || card.isDownloading()) {
            Toast.makeText(act, "批量下载进行中，暂时不能删除文件", Toast.LENGTH_SHORT).show();
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(act)
                .setTitle("删除设备内录音")
                .setMessage("确定删除「" + e.displayName() + "」吗？\n\n"
                        + "提示：本固件实测不支持删除单个文件（会返回失败）。\n"
                        + "如需保留其它录音，推荐：磁吸 USB 连电脑，用桌面端管理（桌面端已支持 USB 自动导入）；"
                        + "也可用「清空设备文件」一次性清空。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        card.deleteEntry(e);
                    }
                })
                ;
        showSafe(builder);
    }

    private void confirmDeleteAll() {
        AlertDialog.Builder builder = new AlertDialog.Builder(act)
                .setTitle("清空设备文件")
                .setMessage("确定删除录音卡内全部 " + files.size() + " 个录音文件吗？\n\n该操作具有破坏性，删除后无法恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("全部删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        card.deleteAll();
                    }
                })
                ;
        showSafe(builder);
    }

    /* ---------------- 下载 ---------------- */

    public void startSingle(FileEntry e) {
        // 批量/单文件下载进行中一律拒绝行内单下（FIX-4）：
        // 旧实现会在此清空批量队列且把 batching 置 false，导致 finishBatch 永不执行、
        // 前台服务通知常驻、屏幕常亮不释放。
        if (batching || card.isDownloading()) {
            Toast.makeText(act,
                    batching ? "批量下载进行中，请等待完成或点下方「取消」"
                            : "已有下载任务在进行中",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        card.download(e);
    }

    private void startBatch() {
        if (files.isEmpty()) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(act)
                .setTitle("全部下载到手机")
                .setMessage("将依次把设备内 " + files.size() + " 个录音下载到手机「下载/RecordCard」目录，"
                        + "中途不需要操作，可随时用下方「取消」按钮中止。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开始下载", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        queue.clear();
                        queue.addAll(files);
                        failedEntries.clear();
                        batching = true;
                        batchTotal = queue.size();
                        batchDone = 0;
                        batchFailed = 0;
                        WorkService.setCancelHandler(WorkService.TASK_DOWNLOAD,
                                new WorkService.CancelHandler() {
                            @Override
                            public void onCancelRequested() {
                                cancelBatch("已取消批量下载（来自通知栏）");
                            }
                        });
                        if (!WorkService.start(ctx(), WorkService.TASK_DOWNLOAD,
                                "批量下载录音", "准备下载 " + batchTotal + " 个文件…")) {
                            // 转写任务正在占用前台服务：不抢占，保持队列未启动
                            clearBatchState();
                            Toast.makeText(act, "语音转写进行中，请等它结束或先取消后再批量下载",
                                    Toast.LENGTH_LONG).show();
                            updateButtons();
                            return;
                        }
                        nextInQueue();
                    }
                })
                ;
        showSafe(builder);
    }

    private void nextInQueue() {
        if (!batching) {
            updateButtons();
            return;
        }
        if (queue.isEmpty()) {
            finishBatch();
            return;
        }
        FileEntry e = queue.remove(0);
        tvDlStat.setText("批量下载 " + (batchDone + batchFailed + 1) + " / " + batchTotal
                + "（成功 " + batchDone + (batchFailed > 0 ? "，失败 " + batchFailed : "") + "）");
        if (e != null) {
            WorkService.update(ctx(), WorkService.TASK_DOWNLOAD, overallPercent(), batchText(e.displayName()));
        }
        card.download(e);
    }

    /** 批量整体进度：已完成文件数 + 当前文件内进度，避免进度条卡住不动 */
    private int overallPercent() {
        if (batchTotal <= 0) {
            return 0;
        }
        int done = batchDone + batchFailed;
        int p = (done * 100 + currentPercent) / batchTotal;
        return p < 0 ? 0 : (p > 100 ? 100 : p);
    }

    private String batchText(String name) {
        StringBuilder sb = new StringBuilder();
        sb.append("批量下载 ").append(batchDone + batchFailed + 1).append('/').append(batchTotal);
        if (batchFailed > 0) {
            sb.append("（失败 ").append(batchFailed).append("）");
        }
        if (name != null && name.length() > 0) {
            sb.append(" · ").append(name);
        }
        return sb.toString();
    }

    /** 批量结束：只弹一次汇总，避免每个文件都要手动点一次「继续下一个」 */
    private void finishBatch() {
        clearBatchState();
        updateButtons();
        StringBuilder sb = new StringBuilder();
        sb.append("成功 ").append(batchDone).append(" 个");
        if (batchFailed > 0) {
            sb.append("，失败 ").append(batchFailed).append(" 个");
        }
        sb.append("\n\n保存位置：下载/RecordCard");
        WorkService.finish(ctx(), WorkService.TASK_DOWNLOAD, "批量下载结束：成功 " + batchDone
                + (batchFailed > 0 ? "，失败 " + batchFailed : ""));
        AlertDialog.Builder builder = new AlertDialog.Builder(act)
                .setTitle("批量下载结束")
                .setMessage(sb.toString())
                .setNegativeButton("知道了", null);
        if (!failedEntries.isEmpty()) {
            builder.setPositiveButton("重试失败的 " + failedEntries.size() + " 个",
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            retryFailed();
                        }
                    });
        }
        showSafe(builder);
    }

    /** 只重试上次失败的文件（失败可恢复） */
    private void retryFailed() {
        if (failedEntries.isEmpty() || card.isDownloading()) {
            return;
        }
        queue.clear();
        queue.addAll(failedEntries);
        failedEntries.clear();
        batching = true;
        batchTotal = queue.size();
        batchDone = 0;
        batchFailed = 0;
        WorkService.setCancelHandler(WorkService.TASK_DOWNLOAD,
                new WorkService.CancelHandler() {
            @Override
            public void onCancelRequested() {
                cancelBatch("已取消重试（来自通知栏）");
            }
        });
        if (!WorkService.start(ctx(), WorkService.TASK_DOWNLOAD,
                "批量下载录音", "重试 " + batchTotal + " 个文件…")) {
            clearBatchState();
            Toast.makeText(act, "语音转写进行中，请等它结束或先取消后再重试",
                    Toast.LENGTH_LONG).show();
            updateButtons();
            return;
        }
        nextInQueue();
    }

    /** 取消批量（页面按钮与通知栏共用）：安全地停下队列并结束前台服务 */
    private void cancelBatch(String reason) {
        boolean was = batching;
        clearBatchState();
        card.cancelDownload();
        downloadBar.setVisibility(View.GONE);
        WorkService.finish(ctx(), WorkService.TASK_DOWNLOAD, reason == null ? "已取消批量下载" : reason);
        updateButtons();
        if (was) {
            Toast.makeText(act, reason == null ? "已取消批量下载" : reason, Toast.LENGTH_SHORT).show();
        }
    }

    /** Activity 销毁时中止在跑的批量任务，避免后台服务挂着没人收尾 */
    public void onDestroy() {
        if (batching) {
            clearBatchState();
            WorkService.fail(ctx(), WorkService.TASK_DOWNLOAD, "页面已关闭，批量下载中止");
        }
    }

    public void onDownloadStart(FileEntry entry, String requestName, long estimated) {
        current = entry;
        currentPercent = 0;
        lastProgressAt = 0;
        lastProgressPct = -1;
        downloadBar.setVisibility(View.VISIBLE);
        tvDlName.setText(entry.displayName());
        tvDlPct.setText("0%");
        pbDownload.setProgress(0);
        tvDlStat.setText("准备中…");
        adapter.notifyDataSetChanged();
        updateButtons();
        if (batching) {
            WorkService.update(ctx(), WorkService.TASK_DOWNLOAD, overallPercent(), batchText(entry.displayName()));
        }
    }

    /**
     * 进度回调节流（S-01）：每个 244B 数据帧一次回调、一次全列表重绑会拖满主线程。
     * 只在百分比变化或距上次刷新 ≥200ms 时更新界面。
     */
    public void onDownloadProgress(String name, long received, long estimated, int percent, String phase) {
        long now = android.os.SystemClock.elapsedRealtime();
        boolean pctChanged = percent != lastProgressPct;
        if (!pctChanged && now - lastProgressAt < 200L) {
            return;
        }
        boolean listing = pctChanged;
        lastProgressAt = now;
        lastProgressPct = percent;
        currentPercent = percent;
        pbDownload.setProgress(percent);
        tvDlPct.setText(percent + "%");
        String head = batching ? ("[" + (batchDone + batchFailed + 1) + "/" + batchTotal + "] ") : "";
        tvDlStat.setText(head + phase + "  " + Protocol.formatSize(received)
                + (estimated > 0 ? " / 约 " + Protocol.formatSize(estimated) : ""));
        if (listing) {
            adapter.notifyDataSetChanged();
        }
        if (batching) {
            WorkService.update(ctx(), WorkService.TASK_DOWNLOAD, overallPercent(),
                    batchText(current == null ? name : current.displayName()) + " · " + percent + "%");
        }
    }

    public void onDownloadFinished(String name, String savedPath, long bytes, boolean riffWav) {
        downloadBar.setVisibility(View.GONE);
        current = null;
        if (batching) {
            // 批量模式：不逐个弹窗，累积结果后在结束时统一汇总
            batchDone++;
            adapter.notifyDataSetChanged();
            WorkService.update(ctx(), WorkService.TASK_DOWNLOAD, overallPercent(), batchText(null));
            postNext();
            return;
        }
        // 单文件任务收尾：清掉可能残留的通知栏「取消」回调（批量异常中止时遗留，FIX-3）
        WorkService.setCancelHandler(WorkService.TASK_DOWNLOAD, null);
        String msg = "已保存 " + name + "\n" + savedPath + "\n" + Protocol.formatSize(bytes);
        if (!riffWav && name.toLowerCase().endsWith(".wav")) {
            msg += "\n注意：文件头不是标准 RIFF/WAVE，可能未完成转码。";
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(act)
                .setTitle("下载完成")
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                ;
        showSafe(builder);
        updateButtons();
        adapter.notifyDataSetChanged();
    }

    public void onDownloadFailed(String name, String reason) {
        FileEntry failedEntry = current;
        downloadBar.setVisibility(View.GONE);
        current = null;
        if (batching) {
            batchFailed++;
            if (failedEntry != null) {
                failedEntries.add(failedEntry);
            }
            adapter.notifyDataSetChanged();
            WorkService.update(ctx(), WorkService.TASK_DOWNLOAD, overallPercent(), batchText(name) + " · 失败");
            postNext();
            return;
        }
        // 单文件失败收尾：同样清一次通知栏回调，避免前台服务通知常驻（FIX-3）
        WorkService.setCancelHandler(WorkService.TASK_DOWNLOAD, null);
        Toast.makeText(act, "下载失败：" + reason, Toast.LENGTH_LONG).show();
        updateButtons();
        adapter.notifyDataSetChanged();
    }

    /* ---------------- 列表适配器 ---------------- */

    private class FileAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return files.size();
        }

        @Override
        public FileEntry getItem(int position) {
            return files.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = LayoutInflater.from(act).inflate(R.layout.item_file, parent, false);
            }
            final FileEntry e = files.get(position);
            ((TextView) v.findViewById(R.id.itemIndex)).setText(String.valueOf(position + 1));
            ((TextView) v.findViewById(R.id.itemName)).setText(e.displayName());
            ((TextView) v.findViewById(R.id.itemMeta)).setText(e.metaText());

            boolean isCurrent = current != null && current == e;
            ProgressBar pb = v.findViewById(R.id.itemProgress);
            pb.setVisibility(isCurrent ? View.VISIBLE : View.GONE);
            pb.setProgress(isCurrent ? currentPercent : 0);

            Button dl = v.findViewById(R.id.itemDownload);
            dl.setEnabled(rowActionEnabled());
            dl.setText(isCurrent ? "下载中 " + currentPercent + "%" : "下载到手机");
            dl.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startSingle(e);
                }
            });

            Button del = v.findViewById(R.id.itemDelete);
            del.setEnabled(rowActionEnabled());
            del.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    confirmDelete(e);
                }
            });
            return v;
        }
    }
}
