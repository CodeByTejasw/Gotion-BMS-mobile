package com.bajaj.gotionbms;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String ACTION_USB_PERMISSION = "com.bajaj.gotionbms.USB_PERMISSION";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final int REQ_BT_PERM = 1001;

    private WebView webView;
    private final ExecutorService txExecutor = Executors.newSingleThreadExecutor();

    private UsbSerialPort usbPort = null;
    private UsbDeviceConnection usbConnection = null;
    private volatile boolean usbRunning = false;
    private UsbSerialDriver pendingUsbDriver = null;

    private BluetoothSocket btSocket = null;
    private OutputStream btOut = null;
    private volatile boolean btRunning = false;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                UsbSerialDriver driver = pendingUsbDriver;
                pendingUsbDriver = null;
                if (granted && driver != null) {
                    openUsbDriver(driver);
                } else {
                    notifyJsError("USB permission deny ho gayi.");
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }

        webView = new WebView(this);
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setAllowFileAccessFromFileURLs(true);
        ws.setAllowUniversalAccessFromFileURLs(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);

        webView.addJavascriptInterface(new AndroidFileBridge(), "AndroidFileBridge");
        webView.addJavascriptInterface(new AndroidSerialBridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Gotion BMS")
                        .setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setCancelable(false)
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Confirm")
                        .setMessage(message)
                        .setPositiveButton("Yes", (d, w) -> result.confirm())
                        .setNegativeButton("No", (d, w) -> result.cancel())
                        .setCancelable(false)
                        .show();
                return true;
            }
        });

        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        disconnectAll(false);
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        txExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private void evalJs(final String script) {
        if (webView == null) return;
        webView.post(() -> webView.evaluateJavascript(script, null));
    }

    private void notifyJsLine(String line) {
        evalJs("if(window.onAndroidSerialLine) window.onAndroidSerialLine(" + JSONObject.quote(line) + ");");
    }

    private void notifyJsConnected(String type, String name) {
        evalJs("if(window.onAndroidConnected) window.onAndroidConnected(" + JSONObject.quote(type) + "," + JSONObject.quote(name) + ");");
    }

    private void notifyJsDisconnected() {
        evalJs("if(window.onAndroidDisconnected) window.onAndroidDisconnected();");
    }

    private void notifyJsError(String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
        evalJs("if(window.onAndroidConnectError) window.onAndroidConnectError(" + JSONObject.quote(msg) + ");");
    }

    private synchronized void disconnectAll(boolean notify) {
        usbRunning = false;
        btRunning = false;
        try { if (usbPort != null) usbPort.close(); } catch (Exception ignored) {}
        try { if (usbConnection != null) usbConnection.close(); } catch (Exception ignored) {}
        usbPort = null;
        usbConnection = null;

        try { if (btOut != null) btOut.close(); } catch (Exception ignored) {}
        try { if (btSocket != null) btSocket.close(); } catch (Exception ignored) {}
        btOut = null;
        btSocket = null;

        if (notify) notifyJsDisconnected();
    }

    private void openUsbDriver(UsbSerialDriver driver) {
        disconnectAll(false);
        UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
        if (manager == null) { notifyJsError("USB service unavailable."); return; }

        UsbDeviceConnection conn = manager.openDevice(driver.getDevice());
        if (conn == null) { notifyJsError("USB device open nahi ho paya."); return; }

        UsbSerialPort port = driver.getPorts().get(0);
        try {
            port.open(conn);
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            try { port.setRTS(false); port.setDTR(false); } catch (Exception ignored) {}
        } catch (Exception e) {
            try { port.close(); } catch (Exception ignored) {}
            try { conn.close(); } catch (Exception ignored) {}
            notifyJsError("USB port open fail: " + e.getMessage());
            return;
        }

        usbConnection = conn;
        usbPort = port;
        usbRunning = true;

        String devName = driver.getDevice().getProductName();
        if (devName == null || devName.trim().isEmpty()) devName = "USB Dongle";
        notifyJsConnected("usb", devName);

        new Thread(() -> {
            byte[] buf = new byte[512];
            StringBuilder sb = new StringBuilder();
            while (usbRunning && usbPort != null) {
                try {
                    int len = usbPort.read(buf, 200);
                    if (len > 0) {
                        sb.append(new String(buf, 0, len, StandardCharsets.UTF_8));
                        int idx;
                        while ((idx = sb.indexOf("\n")) >= 0) {
                            String line = sb.substring(0, idx).replace("\r", "").trim();
                            sb.delete(0, idx + 1);
                            if (!line.isEmpty()) notifyJsLine(line);
                        }
                    }
                } catch (Exception e) {
                    if (usbRunning) {
                        disconnectAll(true);
                    }
                    break;
                }
            }
        }, "UsbReadThread").start();
    }

    @SuppressLint("MissingPermission")
    private void startBluetoothPicker() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}, REQ_BT_PERM);
                Toast.makeText(this, "Bluetooth permission allow karein, phir Bluetooth button dobara dabayein.", Toast.LENGTH_LONG).show();
                return;
            }
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) { notifyJsError("Is phone mein Bluetooth nahi hai."); return; }
        if (!adapter.isEnabled()) { notifyJsError("Pehle phone ka Bluetooth ON karein."); return; }

        Set<BluetoothDevice> paired = adapter.getBondedDevices();
        if (paired == null || paired.isEmpty()) {
            notifyJsError("Koi paired Bluetooth device nahi mila. Phone Settings mein pehle 'Bajaj_EV_XXXX' pair karein.");
            return;
        }

        final List<BluetoothDevice> devices = new ArrayList<>(paired);
        Collections.sort(devices, (a, b) -> {
            String na = a.getName() != null ? a.getName() : "";
            String nb = b.getName() != null ? b.getName() : "";
            boolean ba = na.toLowerCase().contains("bajaj") || na.toLowerCase().contains("esp");
            boolean bb = nb.toLowerCase().contains("bajaj") || nb.toLowerCase().contains("esp");
            if (ba != bb) return ba ? -1 : 1;
            return na.compareToIgnoreCase(nb);
        });

        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            String n = devices.get(i).getName();
            labels[i] = (n != null && !n.isEmpty() ? n : "Unknown") + " (" + devices.get(i).getAddress() + ")";
        }

        new AlertDialog.Builder(this)
                .setTitle("Bluetooth Dongle Chunein")
                .setItems(labels, (d, which) -> connectBluetoothDevice(adapter, devices.get(which)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    @SuppressLint("MissingPermission")
    private void connectBluetoothDevice(final BluetoothAdapter adapter, final BluetoothDevice device) {
        disconnectAll(false);
        Toast.makeText(this, "Connecting to " + device.getName() + "...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                try { adapter.cancelDiscovery(); } catch (Exception ignored) {}
                BluetoothSocket socket = device.createRfcommSocketToServiceRecord(SPP_UUID);
                socket.connect();
                btSocket = socket;
                btOut = socket.getOutputStream();
                btRunning = true;
                String name = device.getName() != null ? device.getName() : device.getAddress();
                notifyJsConnected("bt", name);

                InputStream in = socket.getInputStream();
                byte[] buf = new byte[512];
                StringBuilder sb = new StringBuilder();
                while (btRunning && btSocket != null) {
                    int len = in.read(buf);
                    if (len < 0) break;
                    if (len > 0) {
                        sb.append(new String(buf, 0, len, StandardCharsets.UTF_8));
                        int idx;
                        while ((idx = sb.indexOf("\n")) >= 0) {
                            String line = sb.substring(0, idx).replace("\r", "").trim();
                            sb.delete(0, idx + 1);
                            if (!line.isEmpty()) notifyJsLine(line);
                        }
                    }
                }
            } catch (Exception e) {
                notifyJsError("Bluetooth connect fail: " + e.getMessage());
            } finally {
                if (btRunning) disconnectAll(true);
            }
        }, "BtReadThread").start();
    }

    private class AndroidSerialBridge {
        @JavascriptInterface
        public void connectUsb() {
            runOnUiThread(() -> {
                UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
                if (manager == null) { notifyJsError("USB service unavailable."); return; }
                List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager);
                if (drivers.isEmpty()) {
                    notifyJsError("Koi USB OTG serial device nahi mila. OTG cable aur ESP32 check karein.");
                    return;
                }
                UsbSerialDriver driver = drivers.get(0);
                UsbDevice dev = driver.getDevice();
                if (!manager.hasPermission(dev)) {
                    pendingUsbDriver = driver;
                    Intent intent = new Intent(ACTION_USB_PERMISSION);
                    intent.setPackage(getPackageName());
                    int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
                    PendingIntent pi = PendingIntent.getBroadcast(MainActivity.this, 0, intent, flags);
                    manager.requestPermission(dev, pi);
                } else {
                    openUsbDriver(driver);
                }
            });
        }

        @JavascriptInterface
        public void connectBluetooth() {
            runOnUiThread(MainActivity.this::startBluetoothPicker);
        }

        @JavascriptInterface
        public void disconnect() {
            disconnectAll(true);
        }

        @JavascriptInterface
        public void sendLine(final String line) {
            if (line == null) return;
            txExecutor.execute(() -> {
                byte[] data = line.getBytes(StandardCharsets.UTF_8);
                try {
                    if (usbRunning && usbPort != null) {
                        usbPort.write(data, 1000);
                    } else if (btRunning && btOut != null) {
                        btOut.write(data);
                        btOut.flush();
                    }
                } catch (Exception ignored) {}
            });
        }
    }

    private class AndroidFileBridge {
        @JavascriptInterface
        public void saveFile(final String fileName, final String content, final String mimeType) {
            runOnUiThread(() -> {
                try {
                    byte[] data = content.getBytes(StandardCharsets.UTF_8);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ContentValues values = new ContentValues();
                        values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                        values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                        if (uri != null) {
                            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                                if (out != null) out.write(data);
                            }
                        }
                    } else {
                        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        if (!dir.exists()) dir.mkdirs();
                        File file = new File(dir, fileName);
                        try (FileOutputStream fos = new FileOutputStream(file)) {
                            fos.write(data);
                        }
                    }
                    Toast.makeText(MainActivity.this, "Saved to Downloads: " + fileName, Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        }
    }
}
