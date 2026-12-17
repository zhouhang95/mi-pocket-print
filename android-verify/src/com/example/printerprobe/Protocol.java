package com.example.printerprobe;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * ricott 0x7E 帧协议（从 protocol.py 逐函数翻译）。
 * 传输：经典蓝牙 SPP/RFCOMM；认证：DH + AES-128-ECB(零填充)。
 */
final class Protocol {
    static final int FRAME_HEAD = 0x7E;
    static final int VERSION = 0x64;
    static final int CH_DATA_ENC = 3, CH_FILE_ENC = 4, CH_AUTH = 255;
    static final int IT_REQUEST = 6, IT_RESPONSE = 7;
    static final int CHANNEL_PRINT = 576;          // print_job 里的 channel 参数
    static final int BODY_MESSAGE_LENGTH = 988;   // 每块原始字节
    static final int MAX_FRAMES_PER_WRITE = 3;    // 一次 write 合并几帧
    static final int IT_CLI_HELLO = 16, IT_SRV_HELLO = 17,
                     IT_CLI_CONFIRM = 18, IT_SRV_CONFIRM = 19;
    static final int ENC_BINARY = 1, ENC_HEX = 2, ENC_JSON = 3;
    static final int ENCRYPT_ECB_OFFSET = 5120;

    private static final SecureRandom RNG = new SecureRandom();

    // ---- AES-128-ECB zero padding ----
    static byte[] encryptEcb(byte[] key, byte[] data) throws Exception {
        int pad = (16 - data.length % 16) % 16;
        byte[] in = Arrays.copyOf(data, data.length + pad);
        Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        return c.doFinal(in);
    }

    static byte[] decryptEcb(byte[] key, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
        return c.doFinal(data);
    }

    static byte[] decryptEcbStripZeros(byte[] key, byte[] data) throws Exception {
        byte[] out = decryptEcb(key, data);
        int len = out.length;
        while (len > 0 && out[len - 1] == 0) len--;
        return Arrays.copyOf(out, len);
    }

    // ---- DH: 大数按 "ASCII 字符串 -> 十六进制" 解析 ----
    static byte[] handleTailZero(byte[] a) {
        for (int i = 0; i < a.length; i++) if (a[i] == 0) return Arrays.copyOf(a, i);
        return a;
    }

    static BigInteger bytesToInt(byte[] buf) {
        String s = new String(handleTailZero(buf), StandardCharsets.ISO_8859_1);
        return new BigInteger(s.trim(), 16);
    }

    static byte[] intToBytes(BigInteger n) {
        return n.toString(16).toUpperCase().getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] pack16Front(byte[] src) {
        byte[] t = new byte[16];
        Arrays.fill(t, (byte) '0');
        System.arraycopy(src, 0, t, 16 - src.length, src.length);
        return t;
    }

    static byte[] pack16End(byte[] buf) {
        byte[] t = new byte[16];
        System.arraycopy(buf, 0, t, 0, buf.length);
        return t;
    }

    static BigInteger randomBelow(BigInteger n) {
        // r in (2, n)
        BigInteger span = n.subtract(BigInteger.valueOf(3)); // [0, n-4]
        BigInteger r;
        do {
            r = new BigInteger(span.bitLength(), RNG).mod(span).add(BigInteger.valueOf(2));
        } while (r.compareTo(BigInteger.valueOf(2)) <= 0 || r.compareTo(n) >= 0);
        return r;
    }

    // ---- 帧构造 / 解析 ----
    static byte[] buildFrame(int ch, int it, int enc, int arcSn, int msgSn,
                             boolean ecb, byte[] body, int pkgTotal, int pkgNum) {
        int n = body.length;
        byte[] f = new byte[22 + n];
        f[0] = (byte) FRAME_HEAD;
        f[1] = (byte) VERSION;
        f[2] = 0;
        f[3] = (byte) ch;
        f[4] = (byte) it;
        f[5] = (byte) enc;
        le32(f, 6, arcSn);
        le32(f, 10, msgSn);
        int attr = n + (ecb ? ENCRYPT_ECB_OFFSET : 0);
        if (pkgTotal > 1) attr += 8192;
        le16(f, 14, pkgTotal);
        le16(f, 16, pkgNum);
        le16(f, 18, attr);
        System.arraycopy(body, 0, f, 20, n);
        int sum = 0;
        for (int i = 0; i < f.length; i++) sum += (f[i] & 0xFF);
        f[f.length - 2] = (byte) ((sum - 126) & 0xFF);
        f[f.length - 1] = (byte) FRAME_HEAD;
        return f;
    }

    static byte[] buildFrame(int ch, int it, int enc, int sn, boolean ecb, byte[] body) {
        return buildFrame(ch, it, enc, sn, sn, ecb, body, 0, 0);
    }

    static class Frame {
        int ch, it, enc, arcSn, msgSn, pkgTotal, pkgNum, attr;
        byte[] body;
    }

    static Frame parseFrame(byte[] f) {
        if (f.length < 22) return null;
        Frame r = new Frame();
        r.ch = f[3] & 0xFF;
        r.it = f[4] & 0xFF;
        r.enc = f[5] & 0xFF;
        r.arcSn = le32(f, 6);
        r.msgSn = le32(f, 10);
        r.pkgTotal = le16(f, 14);
        r.pkgNum = le16(f, 16);
        r.attr = le16(f, 18);
        int bodyLen = r.attr % 1024;
        if (20 + bodyLen + 2 > f.length) return null;
        r.body = Arrays.copyOfRange(f, 20, 20 + bodyLen);
        return r;
    }

    static int bodyLenFromAttr(int attr) {
        return attr < 8192 ? attr % 1024 : (attr - 8192) % 1024;
    }

    // ---- hello / confirm ----
    static byte[] buildHello(int sn) {
        return buildFrame(CH_AUTH, IT_CLI_HELLO, ENC_JSON, sn, true,
                          "hello".getBytes(StandardCharsets.US_ASCII));
    }

    static class ConfirmResult {
        byte[] frame;
        byte[] key;
        BigInteger g, p, ra, rb, k, b;
    }

    /** server hello body 36B = G(4)|P(16)|RA(16) */
    static ConfirmResult computeConfirm(byte[] srvBody, int sn) throws Exception {
        byte[] G = Arrays.copyOfRange(srvBody, 0, 4);
        byte[] Pf = Arrays.copyOfRange(srvBody, 4, 20);
        byte[] RAf = Arrays.copyOfRange(srvBody, 20, 36);
        BigInteger g = bytesToInt(G);
        BigInteger p = bytesToInt(Pf);
        BigInteger ra = bytesToInt(RAf);
        BigInteger b = randomBelow(p.subtract(BigInteger.valueOf(2)));
        BigInteger rb = g.modPow(b, p);
        byte[] rbBytes = intToBytes(rb);
        if (rbBytes.length < 16) rbBytes = pack16Front(rbBytes);
        BigInteger k = ra.modPow(b, p);
        byte[] kBytes = intToBytes(k);
        if (kBytes.length < 16) kBytes = pack16End(kBytes);
        byte[] key = Arrays.copyOf(kBytes, 16);
        byte[] encP = Arrays.copyOf(encryptEcb(key, Pf), 16);
        byte[] body = new byte[32];
        System.arraycopy(rbBytes, 0, body, 0, 16);
        System.arraycopy(encP, 0, body, 16, 16);
        ConfirmResult res = new ConfirmResult();
        res.frame = buildFrame(CH_AUTH, IT_CLI_CONFIRM, ENC_JSON, sn, true, body);
        res.key = key;
        res.g = g; res.p = p; res.ra = ra; res.rb = rb; res.k = k; res.b = b;
        return res;
    }

    // ---- 打印命令（channel 3 JSON-RPC）----
    /** 构造一条加密 JSON-RPC 请求帧（print_job / job_info 等） */
    static byte[] commandFrame(byte[] key, String json, int sn) throws Exception {
        byte[] enc = encryptEcb(key, json.getBytes(StandardCharsets.UTF_8));
        return buildFrame(CH_DATA_ENC, IT_REQUEST, ENC_JSON, sn, true, enc);
    }

    /** 构造文件分块帧（channel 4）：body = jobId(4 LE) + chunk，整体加密 */
    static byte[] fileChunkFrame(byte[] key, byte[] chunk, int jobId,
                                 int sn, int pkgTotal, int pkgNum) throws Exception {
        byte[] body = new byte[4 + chunk.length];
        le32(body, 0, jobId);
        System.arraycopy(chunk, 0, body, 4, chunk.length);
        byte[] enc = encryptEcb(key, body);
        return buildFrame(CH_FILE_ENC, IT_REQUEST, ENC_HEX, sn, sn,
                          true, enc, pkgTotal, pkgNum);
    }

    // ---- little endian helpers ----
    private static void le16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }
    private static void le32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }
    static int le16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }
    static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
             | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02X", x & 0xFF));
        return s.toString();
    }
}
