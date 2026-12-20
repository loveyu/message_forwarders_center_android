package info.loveyu.bench.server;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 极简 HTTP 测速服务端 App（支持 /ping、/download?mb=N、/upload）。
 * 内置 127.0.0.1:18091 远程控制接口：
 * - GET  /ctrl/status
 * - POST /ctrl/start?port=18080
 * - POST /ctrl/stop
 * - POST /ctrl/reset
 */
public class MainActivity extends Activity {
    private static final int BUF_SIZE = 64 * 1024;
    private static final int CTRL_PORT = 18091;
    private static final int MAX_SERVER_WORKERS = 64;
    private static final int MAX_CTRL_WORKERS = 4;
    private static final byte[] ZERO_BUF = new byte[BUF_SIZE];

    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static final AtomicBoolean ctrlRunning = new AtomicBoolean(false);
    private static final AtomicInteger activeConns = new AtomicInteger(0);
    private static final AtomicInteger currentPort = new AtomicInteger(18080);
    private static final AtomicLong totalRequests = new AtomicLong(0);
    private static final AtomicLong totalTxBytes = new AtomicLong(0);
    private static final AtomicLong totalRxBytes = new AtomicLong(0);

    private static volatile ServerSocket serverSocket;
    private static volatile ServerSocket ctrlSocket;
    private static volatile ExecutorService pool;
    private static volatile ExecutorService ctrlPool;
    private static volatile String cachedLocalIps = "正在获取...";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private EditText portInput;
    private TextView ipView;
    private TextView statusView;
    private Button toggleBtn;

    private final Runnable statsTask = new Runnable() {
        @Override
        public void run() {
            updateStatusText();
            mainHandler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, dp(40), pad, pad);

        TextView title = new TextView(this);
        title.setText("BenchServer (m2m/VPN 测速服务端)");
        title.setTextSize(18);
        root.addView(title);

        ipView = new TextView(this);
        ipView.setPadding(0, dp(12), 0, dp(12));
        ipView.setTextIsSelectable(true);
        ipView.setText("本机 IPv4:\n" + cachedLocalIps);
        root.addView(ipView);
        refreshLocalIpsAsync();

        LinearLayout portRow = new LinearLayout(this);
        portRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView portLabel = new TextView(this);
        portLabel.setText("端口: ");
        portRow.addView(portLabel);
        portInput = new EditText(this);
        portInput.setText(String.valueOf(currentPort.get()));
        portInput.setLayoutParams(new LinearLayout.LayoutParams(dp(120), ViewGroup.LayoutParams.WRAP_CONTENT));
        portRow.addView(portInput);
        root.addView(portRow);

        toggleBtn = new Button(this);
        toggleBtn.setText(running.get() ? "停止服务" : "启动服务");
        toggleBtn.setOnClickListener(v -> {
            if (running.get()) {
                stopServer();
            } else {
                int p = parsePort(portInput.getText().toString().trim(), 18080);
                startServer(p);
            }
            updateStatusText();
        });
        root.addView(toggleBtn);

        TextView tip = new TextView(this);
        tip.setPadding(0, dp(12), 0, dp(12));
        tip.setText("远程控制接口: http://127.0.0.1:" + CTRL_PORT
            + "\n  GET  /ctrl/status\n  POST /ctrl/start?port=18080\n  POST /ctrl/stop\n  POST /ctrl/reset"
            + "\n\n测速接口: /ping, /download?mb=64, /upload");
        tip.setTextSize(13);
        root.addView(tip);

        statusView = new TextView(this);
        statusView.setTextSize(14);
        root.addView(statusView);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        mainHandler.post(statsTask);
        startControlServer();
        if (!running.get()) {
            startServer(currentPort.get());
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(statsTask);
        super.onDestroy();
    }

    // ── 远程控制服务 (127.0.0.1:18091) ──

    private void refreshLocalIpsAsync() {
        new Thread(() -> {
            String ips = listLocalIps();
            cachedLocalIps = ips;
            mainHandler.post(() -> {
                if (ipView != null) {
                    ipView.setText("本机 IPv4:\n" + ips);
                }
            });
        }, "bench-srv-ip").start();
    }

    private void startControlServer() {
        if (!ctrlRunning.compareAndSet(false, true)) return;
        ctrlPool = Executors.newFixedThreadPool(MAX_CTRL_WORKERS);
        new Thread(() -> {
            try {
                ctrlSocket = new ServerSocket(CTRL_PORT, 16, InetAddress.getByName("127.0.0.1"));
                while (ctrlRunning.get()) {
                    Socket sock = ctrlSocket.accept();
                    ExecutorService p = ctrlPool;
                    if (p != null && !p.isShutdown()) {
                        p.execute(() -> handleCtrl(sock));
                    } else {
                        sock.close();
                    }
                }
            } catch (IOException ignored) {
            } finally {
                ctrlRunning.set(false);
            }
        }, "bench-srv-ctrl").start();
    }

    private void handleCtrl(Socket sock) {
        try {
            sock.setSoTimeout(5000);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            BufferedOutputStream out = new BufferedOutputStream(sock.getOutputStream());
            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String rawPath = parts[1];
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                // skip headers
            }

            String json;
            if (rawPath.startsWith("/ctrl/start")) {
                int p = parseQueryInt(rawPath, "port", currentPort.get());
                stopServer();
                startServer(p);
                json = buildStatusJson();
            } else if (rawPath.startsWith("/ctrl/stop")) {
                stopServer();
                json = buildStatusJson();
            } else if (rawPath.startsWith("/ctrl/reset")) {
                totalRequests.set(0);
                totalTxBytes.set(0);
                totalRxBytes.set(0);
                json = buildStatusJson();
            } else {
                json = buildStatusJson();
            }
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        } catch (IOException ignored) {
        } finally {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    private String buildStatusJson() {
        return String.format(
            Locale.US,
            "{\"running\":%s,\"port\":%d,\"activeConns\":%d,\"totalRequests\":%d,\"totalTxBytes\":%d,\"totalRxBytes\":%d,\"ips\":\"%s\"}",
            running.get(),
            currentPort.get(),
            activeConns.get(),
            totalRequests.get(),
            totalTxBytes.get(),
            totalRxBytes.get(),
            listLocalIps().replace("\n", ",")
        );
    }

    // ── 测速 HTTP 服务 ──

    private static synchronized void startServer(int port) {
        if (!running.compareAndSet(false, true)) return;
        currentPort.set(port);
        pool = Executors.newFixedThreadPool(MAX_SERVER_WORKERS);
        Thread acceptThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(port, 128);
                while (running.get()) {
                    Socket sock = serverSocket.accept();
                    sock.setTcpNoDelay(true);
                    ExecutorService p = pool;
                    if (p != null && !p.isShutdown()) {
                        p.execute(() -> handleClient(sock));
                    } else {
                        sock.close();
                    }
                }
            } catch (IOException ignored) {
            } finally {
                running.set(false);
            }
        }, "bench-accept");
        acceptThread.start();
    }

    private static synchronized void stopServer() {
        running.set(false);
        try {
            if (serverSocket != null) {
                serverSocket.close();
                serverSocket = null;
            }
        } catch (IOException ignored) {
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private static void handleClient(Socket sock) {
        activeConns.incrementAndGet();
        try {
            sock.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), BUF_SIZE);
            BufferedOutputStream out = new BufferedOutputStream(sock.getOutputStream(), BUF_SIZE);

            while (running.get()) {
                String reqLine = readLine(in);
                if (reqLine == null || reqLine.isEmpty()) break;
                String[] parts = reqLine.split(" ");
                if (parts.length < 2) break;
                String method = parts[0];
                String rawPath = parts[1];

                long contentLength = 0;
                boolean chunked = false;
                boolean keepAlive = true;
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    String lower = line.toLowerCase(Locale.US);
                    if (lower.startsWith("content-length:")) {
                        try {
                            contentLength = Long.parseLong(line.substring(15).trim());
                        } catch (NumberFormatException ignored) {
                        }
                    } else if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) {
                        chunked = true;
                    } else if (lower.startsWith("connection:") && lower.contains("close")) {
                        keepAlive = false;
                    }
                }

                totalRequests.incrementAndGet();
                String connHdr = keepAlive ? "Connection: keep-alive\r\n" : "Connection: close\r\n";

                if (rawPath.startsWith("/ping")) {
                    byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                    String hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: "
                        + body.length + "\r\n" + connHdr + "\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.flush();
                    totalTxBytes.addAndGet(body.length);
                } else if (rawPath.startsWith("/download")) {
                    int mb = Math.max(1, Math.min(parseQueryInt(rawPath, "mb", 64), 2048));
                    long total = (long) mb * 1024L * 1024L;
                    String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                        + total + "\r\n" + connHdr + "\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    long rem = total;
                    while (rem > 0 && running.get()) {
                        int chunk = (int) Math.min(rem, ZERO_BUF.length);
                        out.write(ZERO_BUF, 0, chunk);
                        rem -= chunk;
                        totalTxBytes.addAndGet(chunk);
                    }
                    out.flush();
                } else if (rawPath.startsWith("/upload") && "POST".equalsIgnoreCase(method)) {
                    if (chunked) {
                        byte[] body = "chunked not supported".getBytes(StandardCharsets.UTF_8);
                        String hdr = "HTTP/1.1 411 Length Required\r\nContent-Type: text/plain\r\nContent-Length: "
                            + body.length + "\r\nConnection: close\r\n\r\n";
                        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                        break;
                    }
                    byte[] buf = new byte[BUF_SIZE];
                    long rem = contentLength;
                    long readTotal = 0;
                    while (rem > 0 && running.get()) {
                        int n = in.read(buf, 0, (int) Math.min(rem, buf.length));
                        if (n < 0) break;
                        rem -= n;
                        readTotal += n;
                    }
                    totalRxBytes.addAndGet(readTotal);
                    byte[] body = String.valueOf(readTotal).getBytes(StandardCharsets.UTF_8);
                    String hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: "
                        + body.length + "\r\n" + connHdr + "\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.flush();
                } else {
                    byte[] body = "not found".getBytes(StandardCharsets.UTF_8);
                    String hdr = "HTTP/1.1 404 Not Found\r\nContent-Length: " + body.length + "\r\n" + connHdr + "\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.flush();
                }

                if (!keepAlive) break;
            }
        } catch (IOException ignored) {
        } finally {
            activeConns.decrementAndGet();
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static int parseQueryInt(String rawPath, String key, int def) {
        String token = key + "=";
        int idx = rawPath.indexOf(token);
        if (idx < 0) return def;
        int end = rawPath.indexOf('&', idx + token.length());
        String val = end > 0 ? rawPath.substring(idx + token.length(), end) : rawPath.substring(idx + token.length());
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int parsePort(String s, int def) {
        try {
            int p = Integer.parseInt(s);
            return (p > 0 && p < 65536) ? p : def;
        } catch (Exception e) {
            return def;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
            if (bos.size() > 8192) break;
        }
        if (b == -1 && bos.size() == 0) return null;
        return bos.toString("US-ASCII");
    }

    private static String listLocalIps() {
        StringBuilder sb = new StringBuilder();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        sb.append(nif.getName()).append(": ").append(addr.getHostAddress()).append('\n');
                    }
                }
            }
        } catch (Exception e) {
            sb.append("读取失败: ").append(e.getMessage());
        }
        if (sb.length() == 0) sb.append("无非回环 IPv4");
        return sb.toString().trim();
    }

    private void updateStatusText() {
        String state = running.get() ? "运行中 (:" + currentPort.get() + ")" : "已停止";
        double txMb = totalTxBytes.get() / (1024.0 * 1024.0);
        double rxMb = totalRxBytes.get() / (1024.0 * 1024.0);
        toggleBtn.setText(running.get() ? "停止服务" : "启动服务");
        statusView.setText(String.format(
            Locale.US,
            "状态: %s\n控制端口: 127.0.0.1:%d (%s)\n活跃连接: %d\n累计请求: %d\n累计发送(DL): %.2f MB\n累计接收(UL): %.2f MB",
            state, CTRL_PORT, ctrlRunning.get() ? "ON" : "OFF",
            activeConns.get(), totalRequests.get(), txMb, rxMb
        ));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
