package com.example.ftpserver;

/**
 * 进程内共享状态：WorkService 在后台线程写，MainActivity 在主线程读。
 * 把 UI 与后台工作彻底解耦，Activity 退出销毁也不影响后台服务。
 */
final class AppState {
    static final AppState I = new AppState();

    volatile boolean cameraOn = false;
    volatile String cameraPeer = "";
    volatile boolean printerOn = false;
    volatile String printerDetail = "待机";
    volatile String printStage = "空闲";
    volatile int battery = -1;          // -1 未知
    volatile long timeLeftMs = -1;      // 最近一次读到的距关机剩余毫秒
    volatile long timeLeftBase;         // 读到 timeLeftMs 的时刻，本地每秒递减用
    volatile int queueSize = 0;
    volatile boolean collectStatus = true;  // 是否每分钟收集打印机状态（按钮控制）

    // 配置（MainActivity 从 intent extra 写入，Service 启动时读取）
    volatile int port = 2121;
    volatile String saveDir = "/sdcard/DCIM/FtpRecv";
    volatile boolean autoPrint = true;

    private final StringBuilder logBuf = new StringBuilder();
    private int logVersion = 0;

    synchronized void log(String s) {
        logBuf.append(s).append('\n');
        if (logBuf.length() > 16000) logBuf.delete(0, logBuf.length() - 12000);
        logVersion++;
    }

    synchronized String logs() { return logBuf.toString(); }
    synchronized int logVersion() { return logVersion; }

    /** 实时剩余毫秒：读到的值减去自读取以来流逝的时间 */
    long currentLeftMs() {
        if (timeLeftMs < 0) return -1;
        long left = timeLeftMs - (System.currentTimeMillis() - timeLeftBase);
        return left > 0 ? left : 0;
    }

    private AppState() {}
}
