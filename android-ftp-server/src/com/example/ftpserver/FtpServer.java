package com.example.ftpserver;

import java.io.*;
import java.net.*;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 极简 FTP 服务器（纯 FTP，不加密）。支持相机上传所需的命令集。
 * Client 用静态嵌套类（不捕获外层 this），规避 d8/JDK27 的内部类兼容问题。
 */
public class FtpServer {
    private final int port;
    private final String user, pass, saveDir;
    private final Callback cb;
    private ServerSocket server;
    private static volatile boolean running = false;

    public interface Callback {
        void log(String s);
        void onFile(String path, long bytes);
        void onClientState(boolean connected, String peer);
    }

    public FtpServer(int port, String user, String pass, String saveDir, Callback cb) {
        this.port = port; this.user = user; this.pass = pass;
        this.saveDir = saveDir; this.cb = cb;
    }

    public int getBoundPort() { return server != null ? server.getLocalPort() : port; }

    public void logBg(String s) { cb.log(s); }

    public void start() throws IOException {
        server = new ServerSocket(port);
        running = true;
        cb.log("✓ FTP 监听端口 " + server.getLocalPort());
        final ServerSocket bound = server;
        final String u = user, p = pass, d = saveDir;
        final Callback acceptCb = cb;
        new Thread(new AcceptLoop(bound, u, p, d, acceptCb), "ftp-accept").start();
    }

    static class AcceptLoop implements Runnable {
        final ServerSocket server;
        final String user, pass, saveDir;
        final Callback cb;
        AcceptLoop(ServerSocket server, String user, String pass, String saveDir, Callback cb) {
            this.server = server; this.user = user; this.pass = pass;
            this.saveDir = saveDir; this.cb = cb;
        }
        public void run() {
            while (running) {
                try {
                    Socket c = server.accept();
                    new Client(c, user, pass, saveDir, cb).start();
                } catch (IOException e) {
                    if (running) cb.log("accept 异常: " + e.getMessage());
                }
            }
        }
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
    }

    static String clean(String name) {
        String base = name.replace('\\', '/');
        int i = base.lastIndexOf('/');
        if (i >= 0) base = base.substring(i + 1);
        return base.isEmpty() ? "upload.bin" : base;
    }

    static String localIp() {
        try {
            java.util.Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                java.util.Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }

    /** 静态客户端，不持有 FtpServer 外层引用 */
    static class Client extends Thread {
        Socket ctrl;
        BufferedReader in;
        PrintWriter out;
        boolean logged = false;
        boolean binary = true;
        ServerSocket pasv;
        String cwd = "/";
        final String user, pass, saveDir;
        final Callback cb;

        Client(Socket s, String user, String pass, String saveDir, Callback cb) {
            this.ctrl = s; this.user = user; this.pass = pass;
            this.saveDir = saveDir; this.cb = cb;
        }

        public void run() {
            String peer = ctrl.getInetAddress() != null ? ctrl.getInetAddress().getHostAddress() : "?";
            cb.onClientState(true, peer);
            try {
                ctrl.setSoTimeout(0);
                in = new BufferedReader(new InputStreamReader(ctrl.getInputStream(), "ISO-8859-1"));
                out = new PrintWriter(new OutputStreamWriter(ctrl.getOutputStream(), "ISO-8859-1"), true);
                reply(220, "FTP Server Ready");
                String line;
                while ((line = in.readLine()) != null) {
                    cb.log("C> " + line);
                    handle(line);
                }
            } catch (Exception e) {
                cb.log("相机连接关闭: " + e.getMessage());
            } finally {
                cb.onClientState(false, peer);
                try { if (ctrl != null) ctrl.close(); } catch (Exception ignored) {}
            }
        }

        void handle(String line) {
            int sp = line.indexOf(' ');
            String cmd = (sp < 0 ? line : line.substring(0, sp)).toUpperCase(Locale.US);
            String arg = sp < 0 ? "" : line.substring(sp + 1).trim();
            if (cmd.equals("USER")) {
                if (user.equals(arg)) reply(331, "Password required");
                else reply(530, "User unknown");
            } else if (cmd.equals("PASS")) {
                if (pass.equals(arg)) { logged = true; reply(230, "Login successful"); }
                else reply(530, "Incorrect password");
            } else if (cmd.equals("SYST")) {
                reply(215, "UNIX Type: L8");
            } else if (cmd.equals("FEAT")) {
                out.println("211-Features:");
                out.println(" UTF8");
                out.println(" SIZE");
                out.println(" MDTM");
                out.println(" REST STREAM");
                out.println("211 End"); out.flush();
                cb.log("S> 211 FEAT");
            } else if (cmd.equals("OPTS")) {
                reply(200, "OK");
            } else if (cmd.equals("TYPE")) {
                binary = !"A".equalsIgnoreCase(arg);
                reply(200, "Type set to " + (binary ? "I" : "A"));
            } else if (cmd.equals("PWD")) {
                reply(257, "\"" + cwd + "\" is current directory");
            } else if (cmd.equals("CWD")) {
                cwd = "/" + arg.replaceAll("^/+|/+$", ""); reply(250, "Directory changed");
            } else if (cmd.equals("CDUP")) {
                cwd = "/"; reply(250, "Directory changed");
            } else if (cmd.equals("MKD")) {
                reply(257, "\"" + arg + "\" created");
            } else if (cmd.equals("NOOP")) {
                reply(200, "OK");
            } else if (cmd.equals("SIZE")) {
                File f = new File(saveDir, clean(arg));
                if (f.exists()) reply(213, String.valueOf(f.length()));
                else reply(550, "Not found");
            } else if (cmd.equals("MDTM")) {
                File f = new File(saveDir, clean(arg));
                if (f.exists()) reply(213, new SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
                        .format(new Date(f.lastModified())));
                else reply(550, "Not found");
            } else if (cmd.equals("PASV")) {
                openPasv(false);
            } else if (cmd.equals("EPSV")) {
                openPasv(true);
            } else if (cmd.equals("STOR")) {
                store(arg);
            } else if (cmd.equals("QUIT")) {
                reply(221, "Goodbye");
                try { ctrl.close(); } catch (Exception ignored) {}
            } else {
                reply(502, "Command not implemented");
            }
        }

        void openPasv(boolean extended) {
            try {
                pasv = new ServerSocket(0);
                int p = pasv.getLocalPort();
                if (extended) {
                    reply(229, "Entering Extended Passive Mode (|||" + p + "|)");
                } else {
                    String ip = localIp().replace('.', ',');
                    reply(227, "Entering Passive Mode (" + ip + "," + (p >> 8) + "," + (p & 255) + ")");
                }
            } catch (Exception e) {
                reply(425, "Cannot open passive connection");
            }
        }

        void store(String name) {
            if (!logged) { reply(530, "Not logged in"); return; }
            if (pasv == null) { reply(425, "Use PASV first"); return; }
            reply(150, "Opening data connection");
            try {
                Socket data = pasv.accept();
                pasv.close(); pasv = null;
                String clean = clean(name);
                File dir = new File(saveDir);
                if (!dir.exists()) dir.mkdirs();
                File target = new File(dir, clean);
                long total = 0;
                InputStream is = null; OutputStream os = null;
                try {
                    is = data.getInputStream();
                    os = new FileOutputStream(target);
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) > 0) { os.write(buf, 0, n); total += n; }
                } finally {
                    if (os != null) try { os.close(); } catch (Exception ignored) {}
                    if (is != null) try { is.close(); } catch (Exception ignored) {}
                }
                data.close();
                cb.log("✓ 收到文件 " + clean + " (" + total + " B)");
                cb.onFile(target.getAbsolutePath(), total);
                reply(226, "Transfer complete");
            } catch (Exception e) {
                cb.log("✗ STOR 失败: " + e.getMessage());
                reply(426, "Transfer failed");
            }
        }

        void reply(int code, String msg) {
            out.println(code + " " + msg); out.flush();
            cb.log("S> " + code + " " + msg);
        }
    }
}
