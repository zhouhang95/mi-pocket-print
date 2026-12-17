package com.example.ftpserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 前台服务：承载 FTP 监听、自动打印、状态轮询。切后台/锁屏后持续工作。
 * 全部后台逻辑在这里，Activity 只负责 UI。
 */
public class WorkService extends Service {
    static final String CHANNEL_ID = "ftp_print";
    static final int NOTIFY_ID = 1;

    FtpServer server;
    PrinterClient printer;
    final LinkedBlockingQueue<String> printQueue = new LinkedBlockingQueue<String>();
    final ExecutorService printWorker = Executors.newSingleThreadExecutor();
    PowerManager.WakeLock cpuLock;
    WifiManager.WifiLock wifiLock;
    volatile boolean stopped = false;

    static final AppState ST = AppState.I;

    @Override
    public void onCreate() {
        super.onCreate();
        Holder.current = this;
        ST.log("=== 后台服务启动 ===");
        startAsForeground();
        acquireLocks();

        printer = new PrinterClient(new SvcPrinterLog());
        server = new FtpServer(ST.port, "sony", "password", ST.saveDir, new SvcFtpCb());
        new Thread(new StartServerTask(server), "ftp-start").start();
        if (ST.autoPrint) printWorker.execute(new PrintLoop(this));
        new Thread(new BatteryLoop(this), "battery-poll").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY; // 被系统回收后自动重建
    }

    @Override
    public void onDestroy() {
        stopped = true;
        Holder.current = null;
        if (server != null) server.stop();
        printWorker.shutdownNow();
        releaseLocks();
        ST.log("后台服务已停止");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    void startAsForeground() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "打印服务", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("FTP 接收与自动打印后台运行");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(ch);
        }
        Notification n;
        if (Build.VERSION.SDK_INT >= 26) {
            n = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("打印服务运行中")
                    .setContentText("FTP 接收 · 自动打印 · 后台常驻")
                    .setOngoing(true)
                    .build();
        } else {
            n = new Notification.Builder(this)
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("打印服务运行中")
                    .setContentText("FTP 接收 · 自动打印 · 后台常驻")
                    .setOngoing(true)
                    .build();
        }
        startForeground(NOTIFY_ID, n);
    }

    void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ftpserver:work");
            cpuLock.acquire();
            ST.log("✓ CPU 唤醒锁已获取");
        } catch (Exception e) { ST.log("✗ WakeLock: " + e.getMessage()); }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ftpserver:work");
            wifiLock.acquire();
            ST.log("✓ WiFi 高性能锁已获取");
        } catch (Exception e) { ST.log("✗ WiFiLock: " + e.getMessage()); }
    }

    void releaseLocks() {
        if (cpuLock != null && cpuLock.isHeld()) cpuLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    }

    void onReceived(String path) {
        ST.log("★★ 收到照片: " + path);
        if (ST.autoPrint) {
            printQueue.offer(path);
            ST.queueSize = printQueue.size();
            ST.log("已加入打印队列（等待 " + ST.queueSize + " 张）");
        }
    }

    // ---- 命名静态类（规避 d8/JDK27 匿名类 NPE）----
    static class StartServerTask implements Runnable {
        final FtpServer s;
        StartServerTask(FtpServer s) { this.s = s; }
        public void run() {
            try { s.start(); }
            catch (Exception e) { s.logBg("✗ FTP 启动失败: " + e.getMessage()); }
        }
    }

    static class SvcFtpCb implements FtpServer.Callback {
        public void log(String s) { ST.log(s); }
        public void onFile(String path, long bytes) {
            // 回调不持有 Service 引用，用静态广播/状态通知；此处直接写队列需 Service 实例
            WorkService w = Holder.current;
            if (w != null) w.onReceived(path);
        }
        public void onClientState(boolean connected, String peer) {
            ST.cameraOn = connected;
            ST.cameraPeer = connected ? peer : "";
            ST.log(connected ? ("相机已连接: " + peer) : "相机已断开");
        }
    }

    /** 保存当前 Service 实例供静态回调使用（单实例） */
    static class Holder { static volatile WorkService current; }

    static class SvcPrinterLog implements PrinterClient.Log {
        public void say(String s) { ST.log("[打印] " + s); }
        public void onPrinterState(boolean connected, String detail) {
            ST.printerOn = connected;
            ST.printerDetail = detail;
        }
        public void onPrintProgress(String stage) { ST.printStage = stage; }
        public void onPrintDone(boolean success, String detail) {
            ST.log((success ? "✓ 打印完成: " : "✗ 打印失败: ") + detail);
        }
    }

    static class PrintLoop implements Runnable {
        final WorkService w;
        PrintLoop(WorkService w) { this.w = w; }
        public void run() {
            while (!w.stopped) {
                try {
                    String path = w.printQueue.take();
                    ST.queueSize = w.printQueue.size();
                    ST.printStage = "打印中";
                    ST.log("▶ 开始打印: " + path);
                    w.printer.printImage(w, path);
                    ST.queueSize = w.printQueue.size();
                    ST.printStage = w.printQueue.isEmpty() ? "空闲" : "等待中";
                    ST.log("✓ 队列完成，剩余 " + ST.queueSize + " 张");
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    ST.log("[打印] 异常: " + e.getMessage());
                }
            }
        }
    }

    /** 轮询等待锁：按钮切换开关后 notify 立即触发下一轮 */
    static final Object POLL_WAIT = new Object();
    static void wakePoll() {
        synchronized (POLL_WAIT) { POLL_WAIT.notifyAll(); }
    }

    /** 每分钟读一次打印机状态与电量（受 collectStatus 开关控制） */
    static class BatteryLoop implements Runnable {
        final WorkService w;
        BatteryLoop(WorkService w) { this.w = w; }
        public void run() {
            while (!w.stopped) {
                if (ST.collectStatus) {
                    PrinterClient.Status st = w.printer.readStatus();
                    boolean ok = st != null;
                    ST.battery = ok ? st.battery : -1;
                    ST.timeLeftMs = ok ? st.timeLeftMs : -1;
                    ST.timeLeftBase = System.currentTimeMillis();
                    if (ok) { ST.printerOn = true; ST.printerDetail = ""; }
                    else { ST.printerOn = false; ST.printerDetail = "未开机或未连接"; }
                } else {
                    // 关闭收集：清空状态，避免显示过期数据
                    ST.battery = -1;
                    ST.timeLeftMs = -1;
                    ST.printerOn = false;
                    ST.printerDetail = "状态收集已关闭";
                }
                synchronized (POLL_WAIT) {
                    try { POLL_WAIT.wait(60000); } catch (InterruptedException e) { return; }
                }
            }
        }
    }
}
