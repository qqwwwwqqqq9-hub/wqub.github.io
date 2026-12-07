package com.kuroluxury.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class MainActivity extends AppCompatActivity {
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private WebView webView;
    private BluetoothSocket btSocket;
    private OutputStream btOut;
    private volatile boolean btRunning = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        requestAppPermissions();
        try {
            Intent svc = new Intent(this, KuroCompanionService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
            else startService(svc);
        } catch (Exception ignored) {}

        webView = findViewById(R.id.kuroWebView);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setGeolocationEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        webView.addJavascriptInterface(new NativeObdBridge(), "KuroAndroid");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                view.evaluateJavascript(
                    "if (window.KuroAndroid) { window.connectBle = function() { window.KuroAndroid.connectClassicObd(); }; }",
                    null
                );
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, true, false);
            }
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
        });

        webView.loadUrl("file:///android_asset/index.html");
    }

    private void requestAppPermissions() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        perms.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN);
            perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            perms.add(Manifest.permission.BLUETOOTH);
            perms.add(Manifest.permission.BLUETOOTH_ADMIN);
        }
        List<String> needed = new ArrayList<>();
        for (String p : perms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) needed.add(p);
        }
        if (!needed.isEmpty()) ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), 101);
    }

    public class NativeObdBridge {
        @JavascriptInterface
        public void connectClassicObd() { runOnUiThread(() -> startClassicObdConnection()); }
    }

    @SuppressLint("MissingPermission")
    private void startClassicObdConnection() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            Toast.makeText(this, "الجهاز لا يدعم البلوتوث", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!adapter.isEnabled()) {
            try { adapter.enable(); } catch (Exception ignored) {}
        }
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        BluetoothDevice target = null;
        if (bonded != null) {
            for (BluetoothDevice d : bonded) {
                String name = d.getName() != null ? d.getName().toUpperCase() : "";
                if (name.contains("OBD") || name.contains("ELM") || name.contains("VLINK") || name.contains("CHX")) {
                    target = d;
                    break;
                }
            }
            if (target == null && !bonded.isEmpty()) target = bonded.iterator().next();
        }
        if (target == null) {
            Toast.makeText(this, "قم بإقران قطعة OBD2 أولاً من إعدادات البلوتوث", Toast.LENGTH_LONG).show();
            return;
        }
        final BluetoothDevice devToConnect = target;
        stopObdThread();
        btRunning = true;
        new Thread(() -> {
            try {
                btSocket = devToConnect.createRfcommSocketToServiceRecord(SPP_UUID);
                btSocket.connect();
                btOut = btSocket.getOutputStream();
                InputStream in = btSocket.getInputStream();
                runOnUiThread(() -> {
                    Toast.makeText(MainActivity.this, "متصل بـ " + devToConnect.getName(), Toast.LENGTH_SHORT).show();
                    webView.evaluateJavascript(
                        "bleOk = true; document.getElementById('obdBtn')?.classList.add('live'); document.getElementById('obdTxt')?.innerText = '" + devToConnect.getName().replace("'", "") + "';",
                        null
                    );
                });
                for (String c : new String[]{"ATZ\r", "ATE0\r", "ATSP0\r"}) {
                    btOut.write(c.getBytes());
                    btOut.flush();
                    Thread.sleep(250);
                }
                String[] pids = {"010D\r", "010C\r", "0105\r", "ATRV\r", "03\r"};
                int idx = 0;
                byte[] buf = new byte[256];
                StringBuilder lineBuf = new StringBuilder();
                while (btRunning) {
                    btOut.write(pids[idx++ % pids.length].getBytes());
                    btOut.flush();
                    Thread.sleep(220);
                    int avail = in.available();
                    if (avail > 0) {
                        int n = in.read(buf, 0, Math.min(avail, buf.length));
                        if (n > 0) {
                            lineBuf.append(new String(buf, 0, n));
                            String chunk = lineBuf.toString();
                            if (chunk.contains(">") || chunk.contains("\r") || chunk.contains("\n")) {
                                for (String part : chunk.split("[>\r\n]+")) {
                                    final String clean = part.trim().replace("'", "");
                                    if (!clean.isEmpty()) {
                                        runOnUiThread(() -> webView.evaluateJavascript(
                                            "if (typeof parseElmFrame === 'function') parseElmFrame('" + clean + "');",
                                            null
                                        ));
                                    }
                                }
                                lineBuf.setLength(0);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "تعذر الاتصال بالقطعة، تأكد من السويتش والبلوتوث", Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    private void stopObdThread() {
        btRunning = false;
        try { if (btSocket != null) btSocket.close(); } catch (Exception ignored) {}
        btSocket = null;
        btOut = null;
    }

    @Override
    protected void onDestroy() {
        stopObdThread();
        super.onDestroy();
    }
}
