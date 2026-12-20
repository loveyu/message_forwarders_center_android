package info.loveyu.bench.client;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 极简 HTTP/SOCKS5 压测客户端 App。
 * 内置 127.0.0.1:18092 远程控制接口：
 * - GET  /ctrl/status
 * - GET  /ctrl/logs
 * - POST /ctrl/start?target=...&mode=direct|http|socks5&proxy=...&mb=64&c=16&n=500&rounds=5&cooldown=15
 * - POST /ctrl/stop
 */
public class MainActivity extends Activity {
    private static final int BUF_SIZE = 64 * 1024;
    private static final int CTRL_PORT = 18092;
    private static final int MAX_CTRL_WORKERS = 4;
    private static final int MAX_CONCURRENCY = 128;
    private static final int MAX_LOG_CHARS = 64 * 1024;
    private static final byte[] ZERO_BUF = new byte[BUF_SIZE];

    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static final AtomicBoolean ctrlRunning = new AtomicBoolean(false);
    private static final StringBuilder logBuffer = new StringBuilder();
    private static volatile String lastLine = "";
    private static volatile ServerSocket ctrlSocket;
    private static volatile ExecutorService ctrlPool;
    private static volatile MainActivity currentUi;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private EditText targetInput;
    private Spinner modeSpinner;
    private EditText proxyInput;
    private EditText mbInput;
    private EditText concInput;
    private EditText reqsInput;
    private EditText roundsInput;
    private EditText cooldownInput;
    private Button runBtn;
    private TextView logView;
    private ScrollView logScroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        currentUi = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        int pad = dp(14);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, dp(36), pad, pad);

        TextView title = new TextView(this);
        title.setText("BenchClient (真实 App 压测客户端)");
        title.setTextSize(18);
        root.addView(title);

        targetInput = addLabeledInput(root, "目标 URL", "http://10.11.11.117:18080");

        TextView modeLabel = new TextView(this);
        modeLabel.setText("代理模式");
        modeLabel.setPadding(0, dp(6), 0, 0);
        root.addView(modeLabel);
        modeSpinner = new Spinner(this);
        String[] modes = new String[]{"DIRECT (直连 / 走 TUN)", "HTTP 代理", "SOCKS5 代理"};
        modeSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, modes));
        root.addView(modeSpinner);

        proxyInput = addLabeledInput(root, "代理地址 (HTTP/SOCKS5)", "127.0.0.1:47890");

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        mbInput = addSmallInput(row1, "MB", "64");
        concInput = addSmallInput(row1, "并发C", "16");
        reqsInput = addSmallInput(row1, "短连N", "500");
        root.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        roundsInput = addSmallInput(row2, "轮数", "3");
        cooldownInput = addSmallInput(row2, "冷却s", "15");
        root.addView(row2);

        runBtn = new Button(this);
        runBtn.setText(running.get() ? "停止压测" : "开始压测");
        runBtn.setOnClickListener(v -> {
            if (running.get()) {
                running.set(false);
                runBtn.setText("正在停止...");
            } else {
                String target = targetInput.getText().toString().trim().replaceAll("/+$", "");
                int modeIdx = modeSpinner.getSelectedItemPosition();
                String mode = modeIdx == 1 ? "http" : (modeIdx == 2 ? "socks5" : "direct");
                String proxyStr = proxyInput.getText().toString().trim();
                startBench(target, mode, proxyStr,
                    parseInt(mbInput, 64),
                    parseInt(concInput, 16),
                    parseInt(reqsInput, 500),
                    parseInt(roundsInput, 3),
                    parseIntNonNeg(cooldownInput, 15));
            }
        });
        root.addView(runBtn);

        TextView tip = new TextView(this);
        tip.setText("远程控制: http://127.0.0.1:" + CTRL_PORT + " (/ctrl/status, /ctrl/logs, /ctrl/start, /ctrl/stop)");
        tip.setTextSize(12);
        tip.setPadding(0, dp(4), 0, dp(8));
        root.addView(tip);

        logScroll = new ScrollView(this);
        logScroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(360)));
        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTextIsSelectable(true);
        synchronized (logBuffer) {
            logView.setText(logBuffer.toString());
        }
        logScroll.addView(logView);
        root.addView(logScroll);

        ScrollView outer = new ScrollView(this);
        outer.addView(root);
        setContentView(outer);

        startControlServer();
        handleIntentParams();
    }

    @Override
    protected void onDestroy() {
        if (currentUi == this) currentUi = null;
        super.onDestroy();
    }

    // ── 远程控制服务 (127.0.0.1:18092) ──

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
        }, "bench-cli-ctrl").start();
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

            String contentType = "application/json; charset=utf-8";
            String bodyStr;
            if (rawPath.startsWith("/ctrl/start")) {
                Map<String, String> q = parseQuery(rawPath);
                String target = q.getOrDefault("target", "http://10.11.11.117:18080").replaceAll("/+$", "");
                String mode = q.getOrDefault("mode", "direct").toLowerCase(Locale.US);
                String proxyStr = q.getOrDefault("proxy", "127.0.0.1:47890");
                int mb = parseIntSafe(q.get("mb"), 64, 1);
                int conc = parseIntSafe(q.get("c"), 16, 1);
                int reqs = parseIntSafe(q.get("n"), 500, 1);
                int rounds = parseIntSafe(q.get("rounds"), 3, 1);
                int cooldown = parseIntSafe(q.get("cooldown"), 15, 0);
                boolean started = startBench(target, mode, proxyStr, mb, conc, reqs, rounds, cooldown);
                bodyStr = String.format(Locale.US, "{\"started\":%s,\"running\":%s}", started, running.get());
            } else if (rawPath.startsWith("/ctrl/stop")) {
                running.set(false);
                bodyStr = "{\"stopping\":true}";
            } else if (rawPath.startsWith("/ctrl/logs")) {
                contentType = "text/plain; charset=utf-8";
                synchronized (logBuffer) {
                    bodyStr = logBuffer.toString();
                }
            } else {
                bodyStr = String.format(Locale.US, "{\"running\":%s,\"lastLog\":\"%s\"}",
                    running.get(), escapeJson(lastLine));
            }
            byte[] body = bodyStr.getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: " + contentType
                + "\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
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

    private void handleIntentParams() {
        Bundle extras = getIntent().getExtras();
        if (extras == null) return;
        if (extras.containsKey("target")) targetInput.setText(extras.getString("target"));
        if (extras.containsKey("proxy")) proxyInput.setText(extras.getString("proxy"));
        if (extras.containsKey("mode")) {
            String m = extras.getString("mode", "direct").toLowerCase(Locale.US);
            if ("http".equals(m)) modeSpinner.setSelection(1);
            else if ("socks5".equals(m)) modeSpinner.setSelection(2);
            else modeSpinner.setSelection(0);
        }
        if (extras.containsKey("mb")) mbInput.setText(String.valueOf(extras.getInt("mb", 64)));
        if (extras.containsKey("c")) concInput.setText(String.valueOf(extras.getInt("c", 16)));
        if (extras.containsKey("n")) reqsInput.setText(String.valueOf(extras.getInt("n", 500)));
        if (extras.containsKey("rounds")) roundsInput.setText(String.valueOf(extras.getInt("rounds", 3)));
        if (extras.containsKey("cooldown")) cooldownInput.setText(String.valueOf(extras.getInt("cooldown", 15)));
        if (extras.getBoolean("autorun", false)) {
            final String target = targetInput.getText().toString().trim().replaceAll("/+$", "");
            final int modeIdx = modeSpinner.getSelectedItemPosition();
            final String mode = modeIdx == 1 ? "http" : (modeIdx == 2 ? "socks5" : "direct");
            final String proxyStr = proxyInput.getText().toString().trim();
            mainHandler.postDelayed(() -> startBench(
                target, mode, proxyStr,
                parseInt(mbInput, 64),
                parseInt(concInput, 16),
                parseInt(reqsInput, 500),
                parseInt(roundsInput, 3),
                parseIntNonNeg(cooldownInput, 15)), 400);
        }
    }

    // ── 压测逻辑 ──

    private static boolean startBench(
        String target, String mode, String proxyStr,
        int mb, int conc, int reqs, int rounds, int cooldown
    ) {
        if (!running.compareAndSet(false, true)) return false;
        synchronized (logBuffer) {
            logBuffer.setLength(0);
        }
        lastLine = "";
        MainActivity ui = currentUi;
        if (ui != null) {
            ui.mainHandler.post(() -> {
                ui.runBtn.setText("停止压测");
                ui.logView.setText("");
            });
        }

        new Thread(() -> {
            Proxy proxy = Proxy.NO_PROXY;
            String modeName = "DIRECT";
            try {
                if ("http".equals(mode) || "socks5".equals(mode)) {
                    String[] hp = proxyStr.split(":");
                    String host = hp[0];
                    int port = Integer.parseInt(hp[1]);
                    proxy = new Proxy("http".equals(mode) ? Proxy.Type.HTTP : Proxy.Type.SOCKS,
                        new InetSocketAddress(host, port));
                    modeName = mode.toUpperCase(Locale.US);
                }
            } catch (Exception e) {
                appendLog("代理参数错误: " + e.getMessage());
                finishRun();
                return;
            }

            appendLog(String.format(Locale.US, "开始压测: mode=%s target=%s proxy=%s mb=%d c=%d n=%d rounds=%d cooldown=%ds",
                modeName, target, "DIRECT".equals(modeName) ? "none" : proxyStr, mb, conc, reqs, rounds, cooldown));

            for (int r = 1; r <= rounds && running.get(); r++) {
                double dl = 0, ul = 0;
                try {
                    dl = runDownload(target + "/download?mb=" + mb, proxy);
                } catch (Exception e) {
                    appendLog("[r=" + r + "] DL 失败: " + e.getMessage());
                }
                if (!running.get()) break;
                try {
                    ul = runUpload(target + "/upload", mb, proxy);
                } catch (Exception e) {
                    appendLog("[r=" + r + "] UL 失败: " + e.getMessage());
                }
                if (!running.get()) break;
                String shortSummary = runShortReqs(target + "/ping", conc, reqs, proxy);
                appendLog(String.format(Locale.US, "[round %d/%d %s] DL=%.2f MB/s | UL=%.2f MB/s | %s",
                    r, rounds, modeName, dl, ul, shortSummary));

                if (r < rounds && cooldown > 0 && running.get()) {
                    appendLog("  冷却静置 " + cooldown + "s...");
                    try {
                        for (int s = 0; s < cooldown && running.get(); s++) {
                            Thread.sleep(1000);
                        }
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            appendLog("压测结束。");
            finishRun();
        }, "bench-runner").start();
        return true;
    }

    private static double runDownload(String urlStr, Proxy proxy) throws IOException {
        long t0 = System.nanoTime();
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection(proxy);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(120000);
        conn.setRequestProperty("Connection", "close");
        long total = 0;
        try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[BUF_SIZE];
            int n;
            while (running.get() && (n = in.read(buf)) != -1) {
                total += n;
            }
        } finally {
            conn.disconnect();
        }
        double sec = (System.nanoTime() - t0) / 1e9;
        return (total / (1024.0 * 1024.0)) / Math.max(sec, 0.001);
    }

    private static double runUpload(String urlStr, int mb, Proxy proxy) throws IOException {
        long total = (long) mb * 1024L * 1024L;
        long t0 = System.nanoTime();
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection(proxy);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(120000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(total);
        conn.setRequestProperty("Connection", "close");
        try (OutputStream out = conn.getOutputStream()) {
            long rem = total;
            while (rem > 0 && running.get()) {
                int chunk = (int) Math.min(rem, ZERO_BUF.length);
                out.write(ZERO_BUF, 0, chunk);
                rem -= chunk;
            }
            out.flush();
        }
        try (InputStream in = conn.getInputStream()) {
            byte[] tmp = new byte[256];
            while (in.read(tmp) != -1) {
                // drain
            }
        } finally {
            conn.disconnect();
        }
        double sec = (System.nanoTime() - t0) / 1e9;
        return (total / (1024.0 * 1024.0)) / Math.max(sec, 0.001);
    }

    private static String runShortReqs(String urlStr, int conc, int totalReqs, Proxy proxy) {
        int safeConc = Math.max(1, Math.min(conc, MAX_CONCURRENCY));
        ExecutorService pool = Executors.newFixedThreadPool(safeConc);
        AtomicInteger next = new AtomicInteger(0);
        AtomicInteger ok = new AtomicInteger(0);
        AtomicInteger err = new AtomicInteger(0);
        List<Double> lats = Collections.synchronizedList(new ArrayList<>(totalReqs));
        CountDownLatch latch = new CountDownLatch(safeConc);
        long startAll = System.nanoTime();
        for (int i = 0; i < safeConc; i++) {
            pool.execute(() -> {
                byte[] buf = new byte[64];
                try {
                    while (running.get() && next.getAndIncrement() < totalReqs) {
                        long t0 = System.nanoTime();
                        HttpURLConnection conn = null;
                        try {
                            conn = (HttpURLConnection) new URL(urlStr).openConnection(proxy);
                            conn.setConnectTimeout(5000);
                            conn.setReadTimeout(10000);
                            conn.setRequestProperty("Connection", "close");
                            int code = conn.getResponseCode();
                            try (InputStream in = conn.getInputStream()) {
                                while (in.read(buf) != -1) {
                                    // drain
                                }
                            }
                            if (code == 200) {
                                ok.incrementAndGet();
                                lats.add((System.nanoTime() - t0) / 1e6);
                            } else {
                                err.incrementAndGet();
                            }
                        } catch (Exception e) {
                            err.incrementAndGet();
                        } finally {
                            if (conn != null) conn.disconnect();
                        }
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            latch.await();
        } catch (InterruptedException ignored) {
        }
        pool.shutdownNow();
        double elapsed = Math.max((System.nanoTime() - startAll) / 1e9, 0.001);
        double qps = ok.get() / elapsed;
        double p50 = 0, p95 = 0, p99 = 0;
        if (!lats.isEmpty()) {
            Collections.sort(lats);
            p50 = pct(lats, 0.50);
            p95 = pct(lats, 0.95);
            p99 = pct(lats, 0.99);
        }
        return String.format(Locale.US, "QPS=%.1f (P50=%.2f P95=%.2f P99=%.2f ms err=%d)", qps, p50, p95, p99, err.get());
    }

    private static double pct(List<Double> sorted, double p) {
        int idx = (int) ((sorted.size() - 1) * p);
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }

    private static void finishRun() {
        running.set(false);
        MainActivity ui = currentUi;
        if (ui != null) {
            ui.mainHandler.post(() -> ui.runBtn.setText("开始压测"));
        }
    }

    private static void appendLog(String msg) {
        android.util.Log.i("BenchClient", msg);
        lastLine = msg;
        synchronized (logBuffer) {
            logBuffer.append(msg).append('\n');
            if (logBuffer.length() > MAX_LOG_CHARS) {
                int drop = logBuffer.length() - (MAX_LOG_CHARS / 2);
                logBuffer.delete(0, drop);
            }
        }
        MainActivity ui = currentUi;
        if (ui != null) {
            ui.mainHandler.post(() -> {
                ui.logView.append(msg + "\n");
                ui.logScroll.post(() -> ui.logScroll.fullScroll(ScrollView.FOCUS_DOWN));
            });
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

    private static Map<String, String> parseQuery(String rawPath) {
        Map<String, String> map = new HashMap<>();
        int qIdx = rawPath.indexOf('?');
        if (qIdx < 0) return map;
        String[] pairs = rawPath.substring(qIdx + 1).split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } catch (Exception ignored) {
                }
            }
        }
        return map;
    }

    private static int parseIntSafe(String s, int def, int min) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Math.max(min, Integer.parseInt(s));
        } catch (Exception e) {
            return def;
        }
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    private EditText addLabeledInput(LinearLayout parent, String label, String def) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setPadding(0, dp(6), 0, 0);
        parent.addView(tv);
        EditText et = new EditText(this);
        et.setText(def);
        et.setSingleLine(true);
        parent.addView(et);
        return et;
    }

    private EditText addSmallInput(LinearLayout row, String label, String def) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView tv = new TextView(this);
        tv.setText(label);
        col.addView(tv);
        EditText et = new EditText(this);
        et.setText(def);
        et.setSingleLine(true);
        col.addView(et);
        row.addView(col);
        return et;
    }

    private int parseInt(EditText et, int def) {
        try {
            return Math.max(1, Integer.parseInt(et.getText().toString().trim()));
        } catch (Exception e) {
            return def;
        }
    }

    private int parseIntNonNeg(EditText et, int def) {
        try {
            return Math.max(0, Integer.parseInt(et.getText().toString().trim()));
        } catch (Exception e) {
            return def;
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
