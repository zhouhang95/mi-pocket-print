package com.example.ftpserver;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import static android.widget.LinearLayout.LayoutParams.MATCH_PARENT;
import static android.widget.LinearLayout.LayoutParams.WRAP_CONTENT;

/**
 * UI 层：卡片仪表盘 + 运行日志。所有后台工作由 WorkService 承担，
 * 这里只从 AppState 读状态、每秒刷新显示。
 */
public class MainActivity extends Activity {
    static final int BG       = 0xFFF5F6F8;
    static final int CARD     = 0xFFFFFFFF;
    static final int DIVIDER  = 0xFFF0F0F3;
    static final int TEXT     = 0xFF212124;
    static final int SUBTEXT  = 0xFF96969B;
    static final int TITLE    = 0xFF8C7CB0;
    static final int BLUE     = 0xFF2979FF;
    static final int GREEN    = 0xFF00B478;
    static final int GREENBG  = 0xFFE6F7EF;
    static final int RED      = 0xFFF05050;
    static final int REDBG    = 0xFFFFEBEE;
    static final int ORANGE   = 0xFFFFA500;
    static final int PURPLE   = 0xFF7E6BC0;

    TextView log;
    ScrollView logScroll;
    View viewDashboard, viewLog;
    TextView tabDashboard, tabLog;

    TextView stFtpAddr, stFtpAccount, stFtpPill;
    TextView stCameraValue, stCameraSub, stCameraPill;
    TextView stPrinterValue, stPrinterSub, stPrinterPill;
    Button btnCollect;
    TextView stPrintValue, stPrintSub, stPrintPill;

    final Handler ui = new Handler(Looper.getMainLooper());
    final AppState ST = AppState.I;
    int port = 2121;
    String saveDir = "/sdcard/DCIM/FtpRecv";
    boolean autoPrint = true;
    int lastLogVersion = -1;
    boolean bound = false;

    final ServiceConnection conn = new UiServiceConn(this);

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (getActionBar() != null) getActionBar().hide();

        // 读配置（intent extra 可覆盖）
        Intent i = getIntent();
        if (i != null) {
            String p = i.getStringExtra("port");
            if (p != null) try { port = Integer.parseInt(p); } catch (Exception ignored) {}
            String s = i.getStringExtra("save");
            if (s != null) saveDir = s;
            String a = i.getStringExtra("autoprint");
            if (a != null) autoPrint = !a.equals("0");
            String c = i.getStringExtra("collect");
            if (c != null) ST.collectStatus = !c.equals("0");
        }
        ST.port = port; ST.saveDir = saveDir; ST.autoPrint = autoPrint;
        WorkService.wakePoll();

        buildUi();

        String t = i != null ? i.getStringExtra("tab") : null;
        if ("log".equals(t)) selectTab(false);

        askPerms();
        startWorkService();
        ui.post(new TickTask(this));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && "log".equals(intent.getStringExtra("tab"))) selectTab(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        bindService(new Intent(this, WorkService.class), conn, Context.BIND_AUTO_CREATE);
        bound = true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (bound) { unbindService(conn); bound = false; }
    }

    void startWorkService() {
        Intent si = new Intent(this, WorkService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(si);
        else startService(si);
    }

    void buildUi() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(BG);
        setContentView(screen);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(26), dp(18), 0);
        tabDashboard = new TextView(this);
        tabDashboard.setText("打印中心");
        tabDashboard.setTextSize(30);
        tabDashboard.setTextColor(TEXT);
        tabDashboard.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tabDashboard.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        tabDashboard.setOnClickListener(new TabClick(this, "打印中心"));
        header.addView(tabDashboard);
        tabLog = new TextView(this);
        tabLog.setText("运行日志");
        tabLog.setTextSize(13);
        tabLog.setGravity(Gravity.CENTER);
        tabLog.setPadding(dp(12), dp(8), dp(12), dp(8));
        tabLog.setOnClickListener(new TabClick(this, "运行日志"));
        header.addView(tabLog);
        screen.addView(header);

        TextView subtitle = new TextView(this);
        subtitle.setText("相机 FTP → 手机 → 自动打印");
        subtitle.setTextSize(14);
        subtitle.setTextColor(SUBTEXT);
        subtitle.setPadding(dp(18), dp(2), dp(18), dp(14));
        screen.addView(subtitle);

        FrameLayout host = new FrameLayout(this);
        host.setLayoutParams(new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f));
        screen.addView(host);

        ScrollView dashScroll = new ScrollView(this);
        dashScroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(6), dp(18), dp(26));
        dashScroll.addView(root);
        host.addView(viewDashboard = dashScroll);

        LinearLayout logPage = new LinearLayout(this);
        logPage.setOrientation(LinearLayout.VERTICAL);
        logPage.setBackgroundColor(BG);
        logPage.setPadding(dp(18), dp(10), dp(18), dp(18));
        log = new TextView(this);
        log.setTextSize(13);
        log.setTextColor(Color.rgb(70, 70, 76));
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(log);
        logPage.addView(logScroll, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f));
        host.addView(viewLog = logPage);
        viewLog.setVisibility(View.GONE);
        selectTab(true);

        LinearLayout c0 = card("相机连接 · FTP 服务");
        stFtpPill = headerPill(c0, "监听中");
        setPill(stFtpPill, true);
        LinearLayout r0 = row();
        r0.addView(icon("🌐", BLUE));
        LinearLayout col0 = col();
        col0.addView(sub("FTP服务器地址"));
        stFtpAddr = new TextView(this);
        stFtpAddr.setTextSize(16);
        stFtpAddr.setTextColor(BLUE);
        stFtpAddr.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        stFtpAddr.setPadding(0, dp(2), 0, 0);
        col0.addView(stFtpAddr);
        r0.addView(col0);
        c0.addView(r0);
        stFtpAccount = new TextView(this);
        stFtpAccount.setTextSize(13);
        stFtpAccount.setTextColor(TEXT);
        stFtpAccount.setPadding(dp(56), dp(10), 0, 0);
        c0.addView(stFtpAccount);
        root.addView(c0);

        LinearLayout c1 = card("相机 · FTP 接收");
        stCameraPill = headerPill(c1, "离线");
        LinearLayout r1 = row();
        r1.addView(icon("📷", GREEN));
        LinearLayout col1 = col();
        stCameraValue = value("等待上传");
        stCameraSub = sub("相机连热点后传图到此");
        col1.addView(stCameraValue); col1.addView(stCameraSub);
        r1.addView(col1); c1.addView(r1); root.addView(c1);

        LinearLayout c2 = card("打印机 · 蓝牙 SPP");
        stPrinterPill = headerPill(c2, "离线");
        LinearLayout r2 = row();
        r2.addView(icon("🖨", BLUE));
        LinearLayout col2 = col();
        stPrinterValue = value("未连接");
        stPrinterSub = sub("待机");
        col2.addView(stPrinterValue); col2.addView(stPrinterSub);
        r2.addView(col2);
        btnCollect = new Button(this);
        btnCollect.setTextSize(11);
        btnCollect.setPadding(dp(4), dp(2), dp(4), dp(2));
        btnCollect.setMinimumWidth(0);
        btnCollect.setMinimumHeight(0);
        android.view.ViewGroup.LayoutParams bp = new LinearLayout.LayoutParams(dp(52), dp(34));
        btnCollect.setLayoutParams(bp);
        btnCollect.setOnClickListener(new CollectClick(this));
        r2.addView(btnCollect);
        c2.addView(r2); root.addView(c2);

        LinearLayout c3 = card("打印进度");
        stPrintPill = headerPill(c3, "0 张");
        LinearLayout r3 = row();
        r3.addView(icon("🖼", ORANGE));
        LinearLayout col3 = col();
        stPrintValue = value("空闲");
        stPrintSub = sub("队列剩余 0 张");
        col3.addView(stPrintValue); col3.addView(stPrintSub);
        r3.addView(col3); c3.addView(r3); root.addView(c3);
    }

    // ---------- UI 构件 ----------
    int dp(float v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    void selectTab(boolean dashboard) {
        viewDashboard.setVisibility(dashboard ? View.VISIBLE : View.GONE);
        viewLog.setVisibility(dashboard ? View.GONE : View.VISIBLE);
        tabDashboard.setTextColor(dashboard ? TEXT : SUBTEXT);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(!dashboard ? BLUE : CARD);
        gd.setCornerRadius(dp(14));
        gd.setStroke(1, 0xFFEBEBEE);
        tabLog.setBackground(gd);
        tabLog.setTextColor(!dashboard ? Color.WHITE : SUBTEXT);
        tabLog.setTypeface(Typeface.DEFAULT, !dashboard ? Typeface.BOLD : Typeface.NORMAL);
        if (!dashboard) ui.post(new ScrollLogBottom(this));
    }

    LinearLayout card(String name) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(CARD); gd.setCornerRadius(dp(16)); gd.setStroke(1, 0xFFEBEBEE);
        c.setBackground(gd);
        c.setPadding(dp(16), dp(14), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        c.setLayoutParams(lp);
        if (Build.VERSION.SDK_INT >= 21) c.setElevation(dp(2));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(10));
        TextView t = new TextView(this);
        t.setText(name); t.setTextSize(13); t.setTextColor(TITLE);
        t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        head.addView(t, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        c.addView(head, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        View line = new View(this);
        line.setBackgroundColor(DIVIDER);
        c.addView(line, new LinearLayout.LayoutParams(MATCH_PARENT, 1));
        return c;
    }

    TextView headerPill(LinearLayout card, String text) {
        LinearLayout head = (LinearLayout) card.getChildAt(0);
        TextView p = pill(text);
        head.addView(p);
        return p;
    }

    LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(12), 0, 0);
        return r;
    }

    LinearLayout col() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setLayoutParams(new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
        return c;
    }

    TextView icon(String glyph, int bg) {
        TextView t = new TextView(this);
        t.setText(glyph); t.setTextSize(21); t.setTextColor(Color.WHITE);
        t.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg); gd.setCornerRadius(dp(12));
        t.setBackground(gd);
        int s = dp(44);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s);
        lp.rightMargin = dp(12);
        t.setLayoutParams(lp);
        return t;
    }

    TextView value(String s) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(21); t.setTextColor(TEXT);
        t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        t.setSingleLine(true); t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    TextView sub(String s) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(13); t.setTextColor(SUBTEXT);
        t.setSingleLine(true); t.setEllipsize(TextUtils.TruncateAt.END);
        t.setPadding(0, dp(2), 0, 0);
        return t;
    }

    TextView pill(String s) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(12); t.setGravity(Gravity.CENTER);
        t.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        lp.leftMargin = dp(8);
        t.setLayoutParams(lp);
        setPill(t, false);
        return t;
    }

    void setPill(TextView t, boolean ok) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(ok ? GREENBG : REDBG); gd.setCornerRadius(dp(12));
        t.setBackground(gd);
        t.setTextColor(ok ? GREEN : RED);
    }

    void askPerms() {
        java.util.List<String> need = new java.util.ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 31) {
            need.add(Manifest.permission.BLUETOOTH_CONNECT);
            need.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
            need.add(Manifest.permission.READ_MEDIA_IMAGES);
        } else if (Build.VERSION.SDK_INT >= 23) {
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }

    String fmtLeft(long ms) {
        long sec = (ms + 999) / 1000;
        return (sec / 60) + ":" + (sec % 60 < 10 ? "0" : "") + (sec % 60);
    }

    void refreshStatus() {
        stFtpAddr.setText(FtpServer.localIp() + ":" + ST.port);
        stFtpAccount.setText("账号  sony     密码  password");

        stCameraValue.setText(ST.cameraOn ? "已连接" : "等待上传");
        stCameraValue.setTextColor(ST.cameraOn ? GREEN : TEXT);
        stCameraSub.setText(ST.cameraOn ? ST.cameraPeer : "相机连热点后传图到此");
        stCameraPill.setText(ST.cameraOn ? "在线" : "离线");
        setPill(stCameraPill, ST.cameraOn);

        stPrinterValue.setText(ST.printerOn ? "已连接" : "未连接");
        stPrinterValue.setTextColor(ST.printerOn ? GREEN : TEXT);
        if (ST.battery >= 0) {
            long leftMs = ST.currentLeftMs();
            String left = ST.timeLeftMs > 0 ? ("  ·  距关机 " + fmtLeft(leftMs)) : "";
            stPrinterSub.setText("电量 " + ST.battery + "%" + left);
        } else {
            stPrinterSub.setText(ST.printerDetail);
        }
        stPrinterPill.setText(ST.printerOn ? "在线" : "离线");
        setPill(stPrinterPill, ST.printerOn);
        btnCollect.setText(ST.collectStatus ? "断开" : "连接");
        btnCollect.setBackgroundColor(ST.collectStatus ? RED : BLUE);
        btnCollect.setTextColor(Color.WHITE);

        stPrintValue.setText(ST.printStage);
        stPrintSub.setText("队列剩余 " + ST.queueSize + " 张");
        stPrintPill.setText(ST.queueSize + " 张");
        setPill(stPrintPill, ST.queueSize > 0);

        // 日志有更新才重绘，避免每秒无谓滚动
        int v = ST.logVersion();
        if (v != lastLogVersion) {
            lastLogVersion = v;
            log.setText(ST.logs());
            ui.post(new ScrollLogBottom(this));
        }
    }

    // ---- 命名静态类（规避 d8/JDK27 匿名类 NPE）----
    static class UiServiceConn implements ServiceConnection {
        final MainActivity a;
        UiServiceConn(MainActivity a) { this.a = a; }
        public void onServiceConnected(ComponentName n, IBinder b) { a.refreshStatus(); }
        public void onServiceDisconnected(ComponentName n) {}
    }

    static class TabClick implements View.OnClickListener {
        final MainActivity a; final String name;
        TabClick(MainActivity a, String name) { this.a = a; this.name = name; }
        public void onClick(View v) { a.selectTab(name.equals("打印中心")); }
    }

    static class CollectClick implements View.OnClickListener {
        final MainActivity a;
        CollectClick(MainActivity a) { this.a = a; }
        public void onClick(View v) {
            a.ST.collectStatus = !a.ST.collectStatus;
            a.ST.log(a.ST.collectStatus ? "▶ 已开启打印机状态收集" : "⏸ 已关闭打印机状态收集");
            WorkService.wakePoll(); // 立即触发下一轮，不必等满 1 分钟
            a.refreshStatus();
        }
    }

    static class ScrollLogBottom implements Runnable {
        final MainActivity a;
        ScrollLogBottom(MainActivity a) { this.a = a; }
        public void run() { a.logScroll.fullScroll(View.FOCUS_DOWN); }
    }

    /** 每秒刷新界面，让关机倒计时本地连续递减 */
    static class TickTask implements Runnable {
        final MainActivity a;
        TickTask(MainActivity a) { this.a = a; }
        public void run() {
            a.refreshStatus();
            a.ui.postDelayed(this, 1000);
        }
    }
}
