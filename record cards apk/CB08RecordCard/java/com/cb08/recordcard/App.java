package com.cb08.recordcard;

import android.app.Application;

/**
 * 应用入口：安装全局未捕获异常兜底。
 *
 * 用 Application 而不是 Activity 安装，保证连启动阶段（Activity 还没创建）的异常也能落日志。
 */
public class App extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            if (!CrashHandler.installed()) {
                CrashHandler.install(this);
            }
        } catch (Throwable ignored) {
        }
    }
}
