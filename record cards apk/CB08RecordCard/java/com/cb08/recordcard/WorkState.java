package com.cb08.recordcard;

/**
 * 长任务（批量下载 / 批量转写）状态机。
 *
 * 抽成纯 Java 类的原因：android.jar 在离线 JVM 里是桩实现，无法直接测 Service；
 * 把「哪些状态之间允许迁移、进度如何钳制」这类易错逻辑独立出来即可单测。
 */
public final class WorkState {

    public static final int IDLE = 0;
    public static final int RUNNING = 1;
    public static final int DONE = 2;
    public static final int CANCELLED = 3;
    public static final int FAILED = 4;

    private int status = IDLE;
    private int percent = 0;

    public synchronized int status() {
        return status;
    }

    public synchronized boolean isRunning() {
        return status == RUNNING;
    }

    public synchronized int percent() {
        return percent;
    }

    /** 开始任务：仅在非运行态可开始（重复调用返回 false，避免「取消后又被旧回调拉回运行」）。 */
    public synchronized boolean begin() {
        if (status == RUNNING) {
            return false;
        }
        status = RUNNING;
        percent = 0;
        return true;
    }

    /**
     * 更新进度：仅运行态有效；钳制到 0~100 且单调不减
     * （BLE 分片到达顺序、多任务汇总都可能让百分比回退）。
     */
    public synchronized int progress(int p) {
        if (status != RUNNING) {
            return percent;
        }
        int n = p < 0 ? 0 : (p > 100 ? 100 : p);
        if (n > percent) {
            percent = n;
        }
        return percent;
    }

    public synchronized boolean finish() {
        if (status != RUNNING) {
            return false;
        }
        status = DONE;
        percent = 100;
        return true;
    }

    public synchronized boolean fail() {
        if (status != RUNNING) {
            return false;
        }
        status = FAILED;
        return true;
    }

    public synchronized boolean cancel() {
        if (status != RUNNING) {
            return false;
        }
        status = CANCELLED;
        return true;
    }

    /** 收尾后回到空闲，允许开始下一个任务。 */
    public synchronized void reset() {
        if (status == RUNNING) {
            return;
        }
        status = IDLE;
        percent = 0;
    }

    public static String name(int s) {
        switch (s) {
            case RUNNING:
                return "运行中";
            case DONE:
                return "已完成";
            case CANCELLED:
                return "已取消";
            case FAILED:
                return "已失败";
            default:
                return "空闲";
        }
    }
}
