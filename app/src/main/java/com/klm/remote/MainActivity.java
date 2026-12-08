package com.klm.remote;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.hardware.ConsumerIrManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public class MainActivity extends Activity {

    private WebView web;
    private ConsumerIrManager ir;
    private OkHttpClient http;
    private final Map<String, WebSocket> sockets = new ConcurrentHashMap<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean volKeys = true;
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final ExecutorService bgHttp = Executors.newCachedThreadPool();
    private Broadlink bl;

    private void cb(String id, boolean ok, String data) {
        js("window.__klmHub&&window.__klmHub(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(data == null ? "" : data) + ")");
    }

    private static String err(Exception e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m;
    }

    private static int[] toIntArray(String json) throws Exception {
        JSONArray a = new JSONArray(json);
        int[] r = new int[a.length()];
        for (int i = 0; i < r.length; i++) r[i] = Math.max(1, a.getInt(i));
        return r;
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        try {
            ir = (ConsumerIrManager) getSystemService(Context.CONSUMER_IR_SERVICE);
        } catch (Exception e) {
            ir = null;
        }
        http = buildClient();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new IrBridge(), "AndroidIR");
        web.addJavascriptInterface(new NetBridge(), "KLMNet");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    /* Klien HTTP/WebSocket untuk TV di jaringan lokal (sertifikat TV Samsung self-signed) */
    private OkHttpClient buildClient() {
        try {
            X509TrustManager tm = new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) { }
                public void checkServerTrusted(X509Certificate[] c, String a) { }
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{tm}, new SecureRandom());
            return new OkHttpClient.Builder()
                    .sslSocketFactory(ctx.getSocketFactory(), tm)
                    .hostnameVerifier((h, ss) -> true)
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .pingInterval(20, TimeUnit.SECONDS)
                    .build();
        } catch (Exception e) {
            return new OkHttpClient();
        }
    }

    private void js(String code) {
        ui.post(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    private void wsEvent(String id, String ev, String data) {
        js("window.__klmWs&&window.__klmWs(" + JSONObject.quote(id) + "," + JSONObject.quote(ev) + "," + JSONObject.quote(data == null ? "" : data) + ")");
    }

    /* ===== Infra merah (IR blaster bawaan HP) ===== */
    public class IrBridge {
        @JavascriptInterface
        public boolean has() {
            try { return ir != null && ir.hasIrEmitter(); } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public String freqs() {
            try {
                if (!has()) return "[]";
                JSONArray a = new JSONArray();
                ConsumerIrManager.CarrierFrequencyRange[] r = ir.getCarrierFrequencies();
                if (r != null) for (ConsumerIrManager.CarrierFrequencyRange x : r)
                    a.put(x.getMinFrequency() + "-" + x.getMaxFrequency());
                return a.toString();
            } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface
        public String transmit(int freq, String json) {
            try {
                if (!has()) return "ERR HP ini tidak punya IR blaster";
                JSONArray a = new JSONArray(json);
                int n = a.length();
                if (n % 2 == 0) n--; // pola harus diakhiri nyala (mark)
                if (n < 1) return "ERR pola kosong";
                int[] p = new int[n];
                long total = 0;
                for (int i = 0; i < n; i++) {
                    p[i] = Math.max(1, a.getInt(i));
                    total += p[i];
                }
                if (total > 1900000) return "ERR sinyal terlalu panjang";
                ir.transmit(freq, p);
                return "OK";
            } catch (Exception e) {
                return "ERR " + e.getMessage();
            }
        }
    }

    /* ===== Jaringan (Smart TV) ===== */
    public class NetBridge {
        @JavascriptInterface
        public void setVolKeys(boolean on) { volKeys = on; }

        /* HTTP umum (untuk ESP32 KLM IR Hub) dengan hasil dikembalikan */
        @JavascriptInterface
        public void httpReq(final String id, final String method, final String url, final String body, final String ctype) {
            bgHttp.execute(() -> {
                try {
                    Request.Builder b = new Request.Builder().url(url);
                    if ("POST".equalsIgnoreCase(method))
                        b.post(RequestBody.create(body == null ? "" : body, MediaType.parse(ctype == null ? "application/x-www-form-urlencoded" : ctype)));
                    OkHttpClient c = http.newBuilder().readTimeout(6, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build();
                    try (Response r = c.newCall(b.build()).execute()) {
                        String t = r.body() != null ? r.body().string() : "";
                        if (r.isSuccessful()) cb(id, true, t);
                        else cb(id, false, "HTTP " + r.code() + " " + t);
                    }
                } catch (Exception e) {
                    cb(id, false, err(e));
                }
            });
        }

        /* ===== BroadLink RM ===== */
        @JavascriptInterface
        public void blDiscover(final String id, final String target) {
            bg.execute(() -> {
                try { cb(id, true, Broadlink.discover(target, target == null || target.isEmpty() ? 3500 : 2500).toString()); }
                catch (Exception e) { cb(id, false, err(e)); }
            });
        }

        @JavascriptInterface
        public void blConnect(final String id, final String ip, final String macHex, final int devtype) {
            bg.execute(() -> {
                try {
                    Broadlink d = new Broadlink();
                    d.ip = ip;
                    d.mac = Broadlink.hex(macHex);
                    d.devtype = devtype;
                    d.auth();
                    bl = d;
                    cb(id, true, "ok");
                } catch (Exception e) { cb(id, false, err(e)); }
            });
        }

        @JavascriptInterface
        public void blSend(final String id, final String patternJson, final int repeat) {
            bg.execute(() -> {
                try {
                    if (bl == null) throw new Exception("BroadLink belum terhubung");
                    int[] p = toIntArray(patternJson);
                    try { bl.sendIr(p, repeat); }
                    catch (Exception first) { bl.authed = false; bl.sendIr(p, repeat); }
                    cb(id, true, "ok");
                } catch (Exception e) { cb(id, false, err(e)); }
            });
        }

        @JavascriptInterface
        public void blLearn(final String id) {
            bg.execute(() -> {
                try {
                    if (bl == null) throw new Exception("BroadLink belum terhubung");
                    cb(id, true, bl.learn(20).toString());
                } catch (Exception e) { cb(id, false, err(e)); }
            });
        }

        @JavascriptInterface
        public void wsOpen(final String id, String url) {
            try {
                Request req = new Request.Builder().url(url).build();
                WebSocket w = http.newWebSocket(req, new WebSocketListener() {
                    @Override public void onOpen(WebSocket ws, Response r) { wsEvent(id, "open", ""); }
                    @Override public void onMessage(WebSocket ws, String text) { wsEvent(id, "message", text); }
                    @Override public void onClosed(WebSocket ws, int code, String reason) { sockets.remove(id); wsEvent(id, "close", reason); }
                    @Override public void onFailure(WebSocket ws, Throwable t, Response r) {
                        sockets.remove(id);
                        wsEvent(id, "error", t.getMessage());
                        wsEvent(id, "close", "");
                    }
                });
                sockets.put(id, w);
            } catch (Exception e) {
                wsEvent(id, "error", e.getMessage());
                wsEvent(id, "close", "");
            }
        }

        @JavascriptInterface
        public void wsSend(String id, String text) {
            WebSocket w = sockets.get(id);
            if (w != null) w.send(text);
        }

        @JavascriptInterface
        public void wsClose(String id) {
            WebSocket w = sockets.remove(id);
            if (w != null) w.close(1000, "bye");
        }

        @JavascriptInterface
        public void httpPost(String url, String body, String ctype) {
            try {
                RequestBody rb = RequestBody.create(body == null ? "" : body, MediaType.parse(ctype == null ? "text/plain" : ctype));
                http.newCall(new Request.Builder().url(url).post(rb).build()).enqueue(new Callback() {
                    @Override public void onFailure(Call c, java.io.IOException e) {
                        js("window.__klmHttpErr&&window.__klmHttpErr(" + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
                    }
                    @Override public void onResponse(Call c, Response r) { r.close(); }
                });
            } catch (Exception e) {
                js("window.__klmHttpErr&&window.__klmHttpErr(" + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
            }
        }
    }

    /* Tombol volume fisik HP mengatur volume TV */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (volKeys && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            js("window.__klmPress&&window.__klmPress('" + (keyCode == KeyEvent.KEYCODE_VOLUME_UP ? "volup" : "voldn") + "')");
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (volKeys && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) return true;
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        for (WebSocket w : sockets.values()) w.cancel();
        sockets.clear();
        bg.shutdownNow();
        bgHttp.shutdownNow();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
