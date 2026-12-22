package com.cb08.recordcard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * 长任务前台服务：批量下载 / 批量转写。
 *
 * 为什么需要它：批量下载要跑几分钟，只靠 FLAG_KEEP_SCREEN_ON 锁不住进程，
 * 手动锁屏或切到其它应用时 Android 会回收进程导致任务中断（v1.1.2 已知限制 3）。
 * Android 8+ 规定后台长时间运行必须挂前台服务，通知栏会显示进度并支持取消。
 *
 * 与界面的关系：服务只负责「保活 + 通知栏」，真正的下载/转写仍由页面驱动，
 * 这样 BLE 回调切主线程等既有约束不变；页面通过静态方法汇报进度，
 * 用户在通知栏点「取消」时通过 {@link CancelHandler} 回调到页面。
 *
 * v1.3.0：任务 id 化（AUD-09）。批量下载与转写可以并存，各自带 id 调用
 * start/update/finish/fail，不匹配当前任务 id 的调用一律忽略，避免一方结束
 * 时把另一方的通知撤掉、或页面关闭时误杀另一任务。
 */
public class WorkService extends Service {

    public static final String CHANNEL_ID = "cb08_work";
    public static final int NOTIFICATION_ID = 3301;

    /** 批量下载任务 id */
    public static final String TASK_DOWNLOAD = "download";
    /** 语音转写任务 id */
    public static final String TASK_ASR = "asr";
    /** 未指定 id 的旧调用方（向后兼容） */
    public static final String TASK_DEFAULT = "default";

    private static final String ACTION_START = "com.cb08.recordcard.work.START";
    private static final String ACTION_UPDATE = "com.cb08.recordcard.work.UPDATE";
    private static final String ACTION_FINISH = "com.cb08.recordcard.work.FINISH";
    private static final String ACTION_CANCEL = "com.cb08.recordcard.work.CANCEL";

    private static final String EXTRA_TASK = "task";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_TEXT = "text";
    private static final String EXTRA_PERCENT = "percent";
    private static final String EXTRA_FAILED = "failed";

    public interface CancelHandler {
        /** 用户点了通知栏「取消」 */
        void onCancelRequested();
    }

    private static volatile WorkService instance;
    private static volatile CancelHandler cancelHandler;
    /** 当前取消回调所属任务 id（防止 A 任务的取消回调打到 B 任务） */
    private static volatile String cancelTask = "";
    private static final WorkState STATE = new WorkState();
    private static volatile String taskId = "";
    private static volatile String title = "";
    private static volatile String text = "";

    private final Handler main = new Handler(Looper.getMainLooper());

    /* ---------------- 对外静态 API（页面调用） ---------------- */

    /** 向后兼容：不带任务 id 的启动（等价于 TASK_DEFAULT）。 */
    public static void start(Context ctx, String taskTitle, String taskText) {
        start(ctx, TASK_DEFAULT, taskTitle, taskText);
    }

    /**
     * 启动/切换当前长任务。
     *
     * @return false 表示已有**另一个**任务在跑（调用方应提示“请先等待当前任务结束”
     *         或先取消），此时不会抢占前台服务。
     */
    public static boolean start(Context ctx, String task, String taskTitle,
                                String taskText) {
        String id = task == null || task.length() == 0 ? TASK_DEFAULT : task;
        String runningId = taskId;
        if (STATE.isRunning() && runningId.length() > 0 && !runningId.equals(id)) {
            return false;
        }
        taskId = id;
        title = taskTitle == null ? "正在处理" : taskTitle;
        text = taskText == null ? "" : taskText;
        STATE.begin();
        dispatch(ctx, ACTION_START, id, 0, false);
        return true;
    }

    public static void update(Context ctx, int percent, String taskText) {
        update(ctx, taskId, percent, taskText);
    }

    public static void update(Context ctx, String task, int percent, String taskText) {
        if (!STATE.isRunning() || !owns(task)) {
            return;
        }
        text = taskText == null ? "" : taskText;
        STATE.progress(percent);
        applyAsync(percent, false);
    }

    /** 任务正常结束（成功或部分失败，由调用方在文案里说明） */
    public static void finish(Context ctx, String summary) {
        finish(ctx, taskId, summary);
    }

    public static void finish(Context ctx, String task, String summary) {
        if (!STATE.isRunning() || !owns(task)) {
            return;
        }
        if (STATE.finish()) {
            text = summary == null ? "已完成" : summary;
            dispatch(ctx, ACTION_FINISH, taskId, 100, false);
        }
    }

    public static void fail(Context ctx, String summary) {
        fail(ctx, taskId, summary);
    }

    public static void fail(Context ctx, String task, String summary) {
        if (!STATE.isRunning() || !owns(task)) {
            return;
        }
        if (STATE.fail()) {
            text = summary == null ? "已终止" : summary;
            dispatch(ctx, ACTION_FINISH, taskId, 0, true);
        }
    }

    public static boolean isRunning() {
        return STATE.isRunning();
    }

    public static boolean isRunning(String task) {
        return STATE.isRunning() && owns(task);
    }

    /** 当前长任务 id（无任务时为空串） */
    public static String currentTask() {
        return STATE.isRunning() ? taskId : "";
    }

    public static int percent() {
        return STATE.percent();
    }

    public static String title() {
        return title;
    }

    public static String text() {
        return text;
    }

    public static void setCancelHandler(CancelHandler h) {
        setCancelHandler(taskId, h);
    }

    /** 只为指定任务注册取消回调；任务 id 不匹配时忽略。 */
    public static void setCancelHandler(String task, CancelHandler h) {
        if (h != null && !owns(task)) {
            return;
        }
        cancelHandler = h;
        cancelTask = h == null ? "" : (task == null ? "" : task);
    }

    public static int status() {
        return STATE.status();
    }

    private static boolean owns(String task) {
        String id = task == null || task.length() == 0 ? TASK_DEFAULT : task;
        return taskId.equals(id);
    }

    /** 通知栏「取消」在本进程内直接回调（服务已存在时不必再启动一次服务） */
    private static void applyAsync(final int percent, final boolean failed) {
        final WorkService svc = instance;
        if (svc != null) {
            svc.main.post(new Runnable() {
                @Override
                public void run() {
                    svc.updateNotification(percent, failed);
                }
            });
        }
    }

    private static void dispatch(Context ctx, String action, String task,
                                 int percent, boolean failed) {
        try {
            Intent i = new Intent(ctx, WorkService.class)
                    .setAction(action)
                    .putExtra(EXTRA_TASK, task)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TEXT, text)
                    .putExtra(EXTRA_PERCENT, percent)
                    .putExtra(EXTRA_FAILED, failed);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable ignored) {
            // Android 12+ 在后台启动前台服务会抛异常；已有实例时仍会走 applyAsync 更新通知
        }
    }

    /* ---------------- Service 生命周期 ---------------- */

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (action == null) {
            action = ACTION_START;
        }
        String t = intent == null ? null : intent.getStringExtra(EXTRA_TITLE);
        String s = intent == null ? null : intent.getStringExtra(EXTRA_TEXT);
        String task = intent == null ? null : intent.getStringExtra(EXTRA_TASK);
        int percent = intent == null ? 0 : intent.getIntExtra(EXTRA_PERCENT, 0);
        boolean failed = intent != null && intent.getBooleanExtra(EXTRA_FAILED, false);
        if (task == null || task.length() == 0) {
            task = taskId.length() > 0 ? taskId : TASK_DEFAULT;
        }
        if (t != null && t.length() > 0) {
            title = t;
        }
        if (s != null) {
            text = s;
        }

        if (ACTION_CANCEL.equals(action)) {
            text = "正在取消…";
            updateNotification(STATE.percent(), false);
            requestCancel(task);
            return START_NOT_STICKY;
        }

        if (ACTION_FINISH.equals(action)) {
            updateNotification(percent, failed);
            stopForeground(false);
            stopSelf();
            return START_NOT_STICKY;
        }

        // ACTION_START / ACTION_UPDATE：确保进入前台态（Android 8+ 硬性要求）
        try {
            startForeground(NOTIFICATION_ID, buildNotification(percent, true, false));
        } catch (Throwable e) {
            // 进不了前台必须立刻自停：否则 Android 12+ 会因
            // “startForegroundService 后 5s 未进前台”抛异常，比降级更糟。
            try {
                stopSelf();
            } catch (Throwable ignored) {
            }
            return START_NOT_STICKY;
        }
        if (ACTION_UPDATE.equals(action)) {
            updateNotification(percent, false);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void requestCancel(String task) {
        // 只有当前任务自己的通知按钮才生效（避免旧任务残留通知取消新任务）
        if (!owns(task)) {
            return;
        }
        final CancelHandler h = cancelHandler;
        if (h != null) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    h.onCancelRequested();
                }
            });
        }
    }

    /* ---------------- 通知 ---------------- */

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "录音任务",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("批量下载与语音转写的进度通知");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    private void updateNotification(int percent, boolean failed) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification(percent, false, failed));
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification(int percent, boolean ongoing, boolean failed) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_download);
        b.setContentTitle(title == null || title.length() == 0 ? "正在处理" : title);
        b.setContentText(text == null ? "" : text);
        b.setCategory(Notification.CATEGORY_PROGRESS);
        b.setOngoing(ongoing);
        b.setAutoCancel(!ongoing);
        b.setOnlyAlertOnce(true);
        if (ongoing) {
            int p = percent <= 0 ? 0 : (percent > 100 ? 100 : percent);
            b.setProgress(100, p, p <= 0);
        } else if (failed) {
            b.setProgress(0, 0, false);
        }

        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.setContentIntent(content);

        if (ongoing) {
            Intent cancel = new Intent(this, WorkService.class)
                    .setAction(ACTION_CANCEL)
                    .putExtra(EXTRA_TASK, taskId);
            PendingIntent cp = PendingIntent.getService(this, 3, cancel,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.addAction(0, "取消", cp);
        }
        return b.build();
    }
}
