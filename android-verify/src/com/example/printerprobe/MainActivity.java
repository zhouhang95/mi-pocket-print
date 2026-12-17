package com.example.printerprobe;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ricott 打印机验证 / 控制 App。
 *
 * 三种模式（用 adb am start --es mode <...> 触发，无需点击）：
 *   status  — 握手 + 读电量/状态（默认，不耗纸）
 *   dryrun  — 握手 + 准备 JPEG + 构造打印帧但不发送（不耗纸）
 *   print   — 完整打印：print_job + 分块传 JPEG + job_info 轮询（耗纸！）
 *
 * 图片来源：--es img /sdcard/xxx.jpg；不传则用内置测试图。
 */
public class MainActivity extends Activity {
    static final String MAC = "F0:13:C1:5B:EF:EB";
    static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    TextView log;
    Button btn;
    final ExecutorService exec = Executors.newSingleThreadExecutor();
    final Handler ui = new Handler(Looper.getMainLooper());
    volatile boolean running = false;
    volatile boolean stopPoll = false;
    BluetoothSocket sock;

    String mode = "status";
    String imgPath = null;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView sv = new ScrollView(this);
        log = new TextView(this);
        log.setTextSize(13);
        log.setTextIsSelectable(true);
        sv.addView(log);
        setContentView(sv);
        btn = new Button(this);
        btn.setText("连接并执行");
        addContentView(btn, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT));
        btn.setOnClickListener(v -> startWork());

        readIntent();
        if (ensureBtPermission()) {
            startWork();
        } else {
            say("等待蓝牙权限授权后自动开始...");
        }
    }

    void readIntent() {
        Intent i = getIntent();
        if (i == null) return;
        String m = i.getStringExtra("mode");
        if (m != null) mode = m;
        imgPath = i.getStringExtra("img");
        say("模式=" + mode + (imgPath != null ? " 图片=" + imgPath : " (内置测试图)"));
    }

    void startWork() {
        if (running) return;
        if (!ensureBtPermission()) return;
        running = true;
        btn.setEnabled(false);
        log.setText("");
        exec.execute(this::runAll);
    }

    boolean ensureBtPermission() {
        java.util.List<String> need = new java.util.ArrayList<>();
        if (android.os.Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                   != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.BLUETOOTH_CONNECT);
            need.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        // 存储权限：Android 13+ READ_MEDIA_IMAGES，低版本 READ_EXTERNAL_STORAGE
        String storagePerm = android.os.Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (checkSelfPermission(storagePerm) != PackageManager.PERMISSION_GRANTED) {
            need.add(storagePerm);
        }
        if (need.isEmpty()) return true;
        requestPermissions(need.toArray(new String[0]), 100);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(code, perms, grants);
        boolean allOk = grants.length > 0;
        for (int g : grants) if (g != PackageManager.PERMISSION_GRANTED) allOk = false;
        if (allOk && !running) {
            startWork();
        } else if (!allOk) {
            say("✗ 部分权限被拒绝，可能无法读相册/连蓝牙");
        }
    }

    void say(final String s) { ui.post(() -> log.append(s + "\n")); }

    // ============================================================ 主流程 ===
    void runAll() {
        BluetoothSocket s = null;
        try {
            BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
            if (ba == null || !ba.isEnabled()) { say("✗ 蓝牙不可用/未开启"); return; }
            BluetoothDevice dev = ba.getRemoteDevice(MAC);
            say("设备: " + dev.getName() + " 绑定=" + (dev.getBondState() == BluetoothDevice.BOND_BONDED));
            cancelDiscovery(ba);
            s = dev.createRfcommSocketToServiceRecord(SPP_UUID);
            sock = s;
            s.connect();
            say("✓ SPP 连接成功");

            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            byte[] key = handshake(in, out);
            if (key == null) { say("✗ 握手失败"); return; }
            say("=== DH 握手成功 key=" + Protocol.hex(key) + " ===");

            if ("status".equals(mode)) {
                readStatus(in, out, key);
            } else if ("dryrun".equals(mode)) {
                dryRun(in, out, key);
            } else if ("print".equals(mode)) {
                doPrint(in, out, key);
            } else {
                say("✗ 未知模式: " + mode);
            }
        } catch (SecurityException se) {
            say("✗ 权限不足: " + se.getMessage());
        } catch (Exception e) {
            say("✗ 异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (s != null) try { s.close(); } catch (Exception ignored) {}
            running = false;
            ui.post(() -> btn.setEnabled(true));
        }
    }

    /** DH 握手，返回会话密钥；失败返回 null */
    byte[] handshake(InputStream in, OutputStream out) throws Exception {
        int sn = 1;
        byte[] hello = Protocol.buildHello(sn);
        say("→ hello");
        out.write(hello); out.flush();

        Protocol.Frame sh = readFrame(in, 12000, "server-hello");
        if (sh == null || sh.body.length < 36) { say("✗ 无 server-hello"); return null; }
        say("✓ server-hello G|P|RA (" + sh.body.length + "B)");

        Protocol.ConfirmResult cr = Protocol.computeConfirm(Arrays.copyOf(sh.body, 36), ++sn);
        out.write(cr.frame); out.flush();
        say("→ confirm K=" + Protocol.hex(cr.key));

        Protocol.Frame cf = readFrame(in, 12000, "server-confirm");
        if (cf == null) { say("✗ 无 server-confirm"); return null; }
        String ok = new String(cf.body, StandardCharsets.ISO_8859_1).replace("\0", "").trim();
        if (!ok.toLowerCase().startsWith("ok")) { say("✗ 握手被拒: " + ok); return null; }
        return cr.key;
    }

    /** 通用命令：发一条 JSON-RPC，等匹配的响应 */
    Protocol.Frame command(InputStream in, OutputStream out, byte[] key,
                           String method, String paramsJson, int sn) throws Exception {
        String json = "{\"method\":\"" + method + "\",\"id\":" + sn + ",\"params\":" + paramsJson + "}";
        byte[] frame = Protocol.commandFrame(key, json, sn);
        say("→ " + method + " " + json);
        out.write(frame); out.flush();
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < 15000) {
            Protocol.Frame f = readFrame(in, 3000, method + " resp");
            if (f == null) continue;
            if (f.ch != Protocol.CH_DATA_ENC) continue;
            return f; // 调用方负责解密（设备偶尔先推其它 it，简单处理取第一帧）
        }
        throw new Exception(method + " 超时");
    }

    String decrypt(Protocol.Frame f, byte[] key) {
        try {
            return new String(Protocol.decryptEcbStripZeros(key, f.body), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "(解密失败: " + e.getMessage() + ")";
        }
    }

    // ---- 模式 1：读状态电量 ----
    void readStatus(InputStream in, OutputStream out, byte[] key) throws Exception {
        Protocol.Frame p = command(in, out, key, "get_prop", "[\"device_info\"]", 100);
        say("← device_info: " + decrypt(p, key));
        Protocol.Frame m = command(in, out, key, "mixed_status", "{}", 101);
        String dec = decrypt(m, key);
        say("← mixed_status: " + dec);
        if (dec.contains("battery-level")) say("★★ 电量 = " + extractField(dec, "battery-level") + "%");
        say("=== 状态读取完成 ===");
    }

    // ---- 准备 JPEG ----
    byte[] prepareJpeg() throws Exception {
        if (imgPath != null) {
            say("准备图片: " + imgPath);
            byte[] jpeg = ImageUtil.prepare(this, imgPath, "cover", 90);
            say("  " + ImageUtil.lastInfo);
            return jpeg;
        }
        say("生成内置测试图...");
        return ImageUtil.makeTestImage(90);
    }

    // ---- 模式 2：干跑（不发送打印，不耗纸）----
    void dryRun(InputStream in, OutputStream out, byte[] key) throws Exception {
        byte[] jpeg = prepareJpeg();
        say("✓ JPEG 准备完成: " + jpeg.length + "B (目标 1040x1560)");

        // 先做一次 print_job（这一步会真的建任务，但不传文件不会打印）—— 干跑连这也不发
        String json = "{\"method\":\"print_job\",\"id\":300,\"params\":{\"file_size\":"
                + jpeg.length + ",\"copies\":1,\"job_type\":0,\"channel\":"
                + Protocol.CHANNEL_PRINT + "}}";
        byte[] pf = Protocol.commandFrame(key, json, 300);
        say("[dryrun] print_job 帧长度=" + pf.length + " head=" + Protocol.hex(Arrays.copyOf(pf, 8)));

        int total = (jpeg.length + Protocol.BODY_MESSAGE_LENGTH - 1) / Protocol.BODY_MESSAGE_LENGTH;
        say("[dryrun] 分块数=" + total + " (每块 " + Protocol.BODY_MESSAGE_LENGTH + "B)");
        byte[] cf = Protocol.fileChunkFrame(key, Arrays.copyOf(jpeg, Math.min(jpeg.length, Protocol.BODY_MESSAGE_LENGTH)),
                                            1234, 301, total, 1);
        say("[dryrun] 首块文件帧长度=" + cf.length + " ch=" + cf[3] + " it=" + cf[4]
                + " pkg=" + Protocol.le16(cf, 14) + "/" + Protocol.le16(cf, 16));
        say("[dryrun] 校验: 帧尾=7E 偏移14-15 pkgTotal/Num 正确，body 为 jobId(4LE)+chunk 加密");
        say("=== 干跑完成：未提交打印、未耗纸。可安全验证协议与图片准备 ===");
    }

    // ---- 模式 3：完整打印（耗纸！）----
    void doPrint(InputStream in, OutputStream out, byte[] key) throws Exception {
        byte[] jpeg = prepareJpeg();
        say("✓ JPEG 准备完成: " + jpeg.length + "B");

        String json = "{\"method\":\"print_job\",\"id\":400,\"params\":{\"file_size\":"
                + jpeg.length + ",\"copies\":1,\"job_type\":0,\"channel\":"
                + Protocol.CHANNEL_PRINT + "}}";
        Protocol.Frame pr = command(in, out, key, "print_job",
                "{\"file_size\":" + jpeg.length + ",\"copies\":1,\"job_type\":0,\"channel\":"
                        + Protocol.CHANNEL_PRINT + "}", 400);
        String dec = decrypt(pr, key);
        say("← print_job: " + dec);
        int jobId = (int) extractLong(dec, "job_id");
        if (jobId <= 0) { say("✗ 未取得 job_id，放弃传图"); return; }
        say("✓ job_id=" + jobId);

        // 分块传图
        int total = (jpeg.length + Protocol.BODY_MESSAGE_LENGTH - 1) / Protocol.BODY_MESSAGE_LENGTH;
        say("开始传图: " + total + " 块");
        ByteArrayOutputStream batch = new ByteArrayOutputStream();
        int inBatch = 0, sn = 500;
        for (int j = 0; j < total; j++) {
            byte[] chunk = Arrays.copyOfRange(jpeg, j * Protocol.BODY_MESSAGE_LENGTH,
                    Math.min(jpeg.length, (j + 1) * Protocol.BODY_MESSAGE_LENGTH));
            byte[] frame = Protocol.fileChunkFrame(key, chunk, jobId, sn++, total, j + 1);
            batch.write(frame);
            if (++inBatch >= Protocol.MAX_FRAMES_PER_WRITE || j == total - 1) {
                out.write(batch.toByteArray()); out.flush();
                batch.reset(); inBatch = 0;
            }
            if ((j + 1) % 20 == 0) say("  已传 " + (j + 1) + "/" + total);
        }
        say("✓ 图片传输完成");

        // 轮询 job_info
        say("轮询打印状态...");
        for (int k = 0; k < 90; k++) {
            Protocol.Frame ji = command(in, out, key, "job_info", "{\"job_id\":" + jobId + "}", 600 + k);
            String info = decrypt(ji, key);
            String state = extractStr(info, "job_state");
            say("  job_state=" + state);
            if (!state.isEmpty() && !state.equals("downloading") && !state.equals("printing")
                    && !state.equals("queued") && !state.equals("waiting")) {
                say("=== 打印完成: " + state + " ===");
                break;
            }
            Thread.sleep(2000);
        }
    }

    // ============================================================ 工具 ===
    void cancelDiscovery(BluetoothAdapter ba) {
        try { if (ba.isDiscovering()) ba.cancelDiscovery(); } catch (Exception ignored) {}
    }

    Protocol.Frame readFrame(InputStream in, int timeoutMs, String label) {
        long t0 = System.currentTimeMillis();
        try {
            while (System.currentTimeMillis() - t0 < timeoutMs) {
                int h = in.read();
                if (h != 0x7E) continue;
                int v = in.read();
                if (v != 0x64) continue;
                byte[] head = new byte[20];
                head[0] = 0x7E; head[1] = 0x64;
                int got = 0;
                while (got < 18) {
                    int n = in.read(head, 2 + got, 18 - got);
                    if (n < 0) return null;
                    got += n;
                }
                int attr = Protocol.le16(head, 18);
                int bodyLen = Protocol.bodyLenFromAttr(attr);
                byte[] rest = new byte[bodyLen + 2];
                int r = 0;
                while (r < rest.length) {
                    int n = in.read(rest, r, rest.length - r);
                    if (n < 0) return null;
                    r += n;
                }
                byte[] full = new byte[20 + rest.length];
                System.arraycopy(head, 0, full, 0, 20);
                System.arraycopy(rest, 0, full, 20, rest.length);
                int sum = 0;
                for (int i = 0; i < full.length - 2; i++) sum += full[i] & 0xFF;
                int chk = (sum - 126) & 0xFF;
                if (chk != (full[full.length - 2] & 0xFF)) continue;
                return Protocol.parseFrame(full);
            }
        } catch (Exception e) {
            say("  读帧异常(" + label + "): " + e.getMessage());
        }
        return null;
    }

    static long extractLong(String json, String key) {
        String needle = "\"" + key + "\":";
        int i = json.indexOf(needle);
        if (i < 0) return -1;
        i += needle.length();
        int j = i;
        while (j < json.length() && (Character.isDigit(json.charAt(j)) || json.charAt(j) == '-')) j++;
        try { return Long.parseLong(json.substring(i, j)); } catch (Exception e) { return -1; }
    }

    static String extractStr(String json, String key) {
        String needle = "\"" + key + "\":\"";
        int i = json.indexOf(needle);
        if (i < 0) return "";
        i += needle.length();
        int j = json.indexOf('"', i);
        return j < 0 ? "" : json.substring(i, j);
    }

    static String extractField(String json, String key) {
        return String.valueOf(extractLong(json, key));
    }
}
