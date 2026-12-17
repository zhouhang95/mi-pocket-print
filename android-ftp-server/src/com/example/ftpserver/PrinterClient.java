package com.example.ftpserver;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/** 打印客户端：连打印机 SPP → DH 握手 → print_job → 分块传图 → job_info 轮询。 */
final class PrinterClient {
    static final String MAC = "F0:13:C1:5B:EF:EB";
    static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    /** 打印与读状态共用一条 SPP 连接通道，串行化避免抢连接 */
    static final Object LOCK = new Object();

    /** mixed_status 读出的状态：电量百分比 + 距自动关机剩余毫秒 */
    static class Status {
        final int battery;
        final long timeLeftMs;
        Status(int battery, long timeLeftMs) { this.battery = battery; this.timeLeftMs = timeLeftMs; }
    }

    interface Log {
        void say(String s);
        void onPrinterState(boolean connected, String detail);
        void onPrintProgress(String stage);
        void onPrintDone(boolean success, String detail);
    }

    final Log log;

    PrinterClient(Log log) { this.log = log; }

    /** 读一次状态：连接→握手→mixed_status→取电量与 time_left→断开。失败返回 null。 */
    Status readStatus() {
        synchronized (LOCK) {
            BluetoothSocket s = null;
            try {
                BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
                if (ba == null || !ba.isEnabled()) return null;
                BluetoothDevice dev = ba.getRemoteDevice(MAC);
                try { if (ba.isDiscovering()) ba.cancelDiscovery(); } catch (Exception ignored) {}
                s = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                s.connect();
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                byte[] key = handshake(in, out);
                if (key == null) return null;
                Protocol.Frame m = command(in, out, key, "mixed_status", "{}", 101);
                String dec = decrypt(m, key);
                int lvl = (int) extractLong(dec, "battery-level");
                long tl = extractLong(dec, "time_left");
                if (lvl < 0 || lvl > 100) return null;
                return new Status(lvl, tl);
            } catch (Exception e) {
                return null;
            } finally {
                if (s != null) try { s.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** 打印一张图片（会耗纸）。成功返回 true。与读状态串行化。 */
    boolean printImage(android.content.Context ctx, String path) {
        synchronized (LOCK) { return printImageInner(ctx, path); }
    }

    boolean printImageInner(android.content.Context ctx, String path) {
        BluetoothSocket s = null;
        try {
            BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
            if (ba == null || !ba.isEnabled()) {
                log.say("✗ 蓝牙不可用"); log.onPrinterState(false, "蓝牙关闭");
                log.onPrintDone(false, "蓝牙关闭"); return false;
            }
            BluetoothDevice dev = ba.getRemoteDevice(MAC);
            log.say("打印机: " + dev.getName());
            try { if (ba.isDiscovering()) ba.cancelDiscovery(); } catch (Exception ignored) {}
            s = dev.createRfcommSocketToServiceRecord(SPP_UUID);
            s.connect();
            log.say("✓ 打印机 SPP 已连接");
            log.onPrinterState(true, "SPP已连接");

            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            byte[] key = handshake(in, out);
            if (key == null) {
                log.say("✗ 打印机握手失败（机器可能关机/未唤醒）");
                log.onPrinterState(false, "握手失败");
                log.onPrintDone(false, "握手失败:机器可能关机");
                return false;
            }
            log.say("✓ 打印机 DH 握手成功");
            log.onPrinterState(true, "已认证");

            log.onPrintProgress("准备图片");
            byte[] jpeg = ImageUtil.prepare(ctx, path, "cover", 90);
            log.say("图片: " + ImageUtil.lastInfo + " (" + jpeg.length + " B)");

            String pj = "{\"file_size\":" + jpeg.length + ",\"copies\":1,\"job_type\":0,\"channel\":"
                    + Protocol.CHANNEL_PRINT + "}";
            Protocol.Frame pr = command(in, out, key, "print_job", pj, 400);
            String dec = decrypt(pr, key);
            log.say("print_job: " + dec);
            int jobId = (int) extractLong(dec, "job_id");
            if (jobId <= 0) { log.say("✗ 无 job_id"); log.onPrintDone(false, "无job_id"); return false; }
            log.say("✓ job_id=" + jobId);

            int total = (jpeg.length + Protocol.BODY_MESSAGE_LENGTH - 1) / Protocol.BODY_MESSAGE_LENGTH;
            log.onPrintProgress("传图 " + total + " 块");
            log.say("传图 " + total + " 块...");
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
            }
            log.say("✓ 图片传输完成，等待打印机出片");

            for (int k = 0; k < 120; k++) {
                Protocol.Frame ji = command(in, out, key, "job_info",
                        "{\"job_id\":" + jobId + "}", 600 + k);
                String state = extractStr(decrypt(ji, key), "job_state");
                if (!state.isEmpty() && !state.equals("downloading") && !state.equals("printing")
                        && !state.equals("queued") && !state.equals("waiting")) {
                    log.say("=== 打印完成: " + state + " ===");
                    log.onPrintDone(true, fileName(path) + " · job " + jobId);
                    return true;
                }
                Thread.sleep(2000);
            }
            log.say("打印轮询超时（数据已全部送达，设备可能仍在出片）");
            log.onPrintDone(true, fileName(path) + " · 已送出");
            return true;
        } catch (Exception e) {
            log.say("✗ 打印异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            log.onPrinterState(false, "连接失败");
            log.onPrintDone(false, e.getClass().getSimpleName());
            return false;
        } finally {
            if (s != null) try { s.close(); } catch (Exception ignored) {}
            log.onPrinterState(false, "已断开");
        }
    }

    byte[] handshake(InputStream in, OutputStream out) throws Exception {
        int sn = 1;
        out.write(Protocol.buildHello(sn)); out.flush();
        Protocol.Frame sh = readFrame(in, 12000, "server-hello");
        if (sh == null || sh.body.length < 36) return null;
        Protocol.ConfirmResult cr = Protocol.computeConfirm(Arrays.copyOf(sh.body, 36), ++sn);
        out.write(cr.frame); out.flush();
        Protocol.Frame cf = readFrame(in, 12000, "server-confirm");
        if (cf == null) return null;
        String ok = new String(cf.body, StandardCharsets.ISO_8859_1).replace("\0", "").trim();
        return ok.toLowerCase().startsWith("ok") ? cr.key : null;
    }

    Protocol.Frame command(InputStream in, OutputStream out, byte[] key,
                           String method, String params, int sn) throws Exception {
        String json = "{\"method\":\"" + method + "\",\"id\":" + sn + ",\"params\":" + params + "}";
        byte[] frame = Protocol.commandFrame(key, json, sn);
        out.write(frame); out.flush();
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < 15000) {
            Protocol.Frame f = readFrame(in, 3000, method);
            if (f != null && f.ch == Protocol.CH_DATA_ENC) return f;
        }
        throw new Exception(method + " 超时");
    }

    String decrypt(Protocol.Frame f, byte[] key) {
        try {
            return new String(Protocol.decryptEcbStripZeros(key, f.body), StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }

    Protocol.Frame readFrame(InputStream in, int timeoutMs, String label) {
        long t0 = System.currentTimeMillis();
        try {
            while (System.currentTimeMillis() - t0 < timeoutMs) {
                int h = in.read(); if (h != 0x7E) continue;
                int v = in.read(); if (v != 0x64) continue;
                byte[] head = new byte[20]; head[0] = 0x7E; head[1] = 0x64;
                int got = 0;
                while (got < 18) {
                    int n = in.read(head, 2 + got, 18 - got);
                    if (n < 0) return null;
                    got += n;
                }
                int bodyLen = Protocol.bodyLenFromAttr(Protocol.le16(head, 18));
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
                if (((sum - 126) & 0xFF) != (full[full.length - 2] & 0xFF)) continue;
                return Protocol.parseFrame(full);
            }
        } catch (Exception e) { log.say("读帧异常(" + label + "): " + e.getMessage()); }
        return null;
    }

    static String fileName(String path) {
        if (path == null) return "?";
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }

    static long extractLong(String json, String key) {
        String needle = "\"" + key + "\":";
        int i = json.indexOf(needle); if (i < 0) return -1;
        i += needle.length(); int j = i;
        while (j < json.length() && (Character.isDigit(json.charAt(j)) || json.charAt(j) == '-')) j++;
        try { return Long.parseLong(json.substring(i, j)); } catch (Exception e) { return -1; }
    }

    static String extractStr(String json, String key) {
        String needle = "\"" + key + "\":\"";
        int i = json.indexOf(needle); if (i < 0) return "";
        i += needle.length(); int j = json.indexOf('"', i);
        return j < 0 ? "" : json.substring(i, j);
    }
}
