package com.labelprinter.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * يعرض صفحة label_tool.html داخل WebView ويوفّر جسراً (AndroidBT) لإرسال بيانات الطباعة
 * إلى طابعة بلوتوث كلاسيكي (SPP/RFCOMM) أو BLE مقترنة مسبقاً.
 */
public class MainActivity extends Activity {

    private static final int REQ_FILE = 1;
    private static final int REQ_PERM = 2;
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final String HOME = "https://appassets.androidplatform.net/assets/label_tool.html";

    private WebView web;
    private ValueCallback<Uri[]> filePathCallback;
    private SharedPreferences prefs;

    private BluetoothSocket socket;
    private OutputStream out;

    private BluetoothGatt bleGatt;
    private BluetoothGattCharacteristic bleChar;
    private int bleChunkSize = 20;
    private volatile CountDownLatch bleWriteLatch;

    private String deviceName = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("lp", MODE_PRIVATE);

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "اختر ملف الأسعار"), REQ_FILE);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("حسناً", (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.confirm())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("نعم", (d, w) -> result.confirm())
                        .setNegativeButton("لا", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                                      final JsPromptResult result) {
                final EditText input = new EditText(MainActivity.this);
                if (defaultValue != null) {
                    input.setText(defaultValue);
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setView(input)
                        .setPositiveButton("موافق", (d, w) -> result.confirm(input.getText().toString()))
                        .setNegativeButton("إلغاء", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidBT");
        web.loadUrl(HOME);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && filePathCallback != null) {
            Uri[] r = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            filePathCallback.onReceiveValue(r);
            filePathCallback = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERM) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                showPicker();
            } else {
                jsStatus("تم رفض صلاحية البلوتوث. فعّل إذن الأجهزة القريبة من إعدادات التطبيق.");
            }
        }
    }

    @Override
    protected void onDestroy() {
        closeSocket();
        super.onDestroy();
    }

    /* ------------------------------ البلوتوث ------------------------------ */

    private boolean hasBtPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void jsStatus(final String msg) {
        runOnUiThread(() -> web.evaluateJavascript(
                "window.btNativeStatus&&window.btNativeStatus(" + JSONObject.quote(msg) + ")", null));
    }

    private synchronized void closeSocket() {
        try {
            if (out != null) out.close();
        } catch (Exception ignored) {
        }
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        try {
            if (bleGatt != null) {
                bleGatt.disconnect();
                bleGatt.close();
            }
        } catch (Exception ignored) {
        }
        out = null;
        socket = null;
        bleGatt = null;
        bleChar = null;
    }

    private synchronized String connectBle(BluetoothDevice dev) {
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] bleErr = new String[]{""};
        bleChunkSize = 20;

        BluetoothGattCallback cb = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    try {
                        if (!g.requestMtu(247)) {
                            g.discoverServices();
                        }
                    } catch (SecurityException e) {
                        bleErr[0] = "صلاحية البلوتوث غير ممنوحة";
                        latch.countDown();
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (bleChar == null) {
                        bleErr[0] = "تعذر الاتصال بـ BLE (الحالة: " + status + ")";
                        latch.countDown();
                    }
                    bleChar = null;
                }
            }

            @Override
            public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                    bleChunkSize = Math.min(200, mtu - 3);
                }
                try {
                    g.discoverServices();
                } catch (SecurityException e) {
                    bleErr[0] = "صلاحية البلوتوث غير ممنوحة";
                    latch.countDown();
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    bleErr[0] = "فشل قراءة خدمات BLE (" + status + ")";
                    latch.countDown();
                    return;
                }
                BluetoothGattCharacteristic best = null;
                BluetoothGattCharacteristic fallback = null;
                for (BluetoothGattService svc : g.getServices()) {
                    for (BluetoothGattCharacteristic ch : svc.getCharacteristics()) {
                        int p = ch.getProperties();
                        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 && best == null) {
                            best = ch;
                        }
                        if ((p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                                | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0 && fallback == null) {
                            fallback = ch;
                        }
                    }
                }
                bleChar = (best != null) ? best : fallback;
                if (bleChar == null) {
                    bleErr[0] = "لم يتم العثور على قناة كتابة BLE في الطابعة";
                }
                latch.countDown();
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
                if (bleWriteLatch != null) {
                    bleWriteLatch.countDown();
                }
            }
        };

        try {
            BluetoothGatt g;
            if (Build.VERSION.SDK_INT >= 23) {
                g = dev.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE);
            } else {
                g = dev.connectGatt(this, false, cb);
            }
            if (g == null) return "تعذر بدء اتصال BLE";
            bleGatt = g;
            boolean ok = latch.await(10, TimeUnit.SECONDS);
            if (!ok || bleChar == null) {
                closeSocket();
                return bleErr[0].isEmpty() ? "انتهى وقت الاتصال بالطابعة (BLE)" : bleErr[0];
            }
            String n = dev.getName();
            deviceName = ((n != null) ? n : dev.getAddress()) + " (BLE)";
            prefs.edit().putString("addr", dev.getAddress()).apply();
            return "ok";
        } catch (SecurityException e) {
            return "صلاحية البلوتوث غير ممنوحة";
        } catch (InterruptedException e) {
            closeSocket();
            return "تم إلغاء الاتصال";
        }
    }

    private synchronized String connectTo(String addr) {
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (ad == null) return "الجهاز لا يدعم البلوتوث";
        if (!hasBtPermission()) return "صلاحية البلوتوث غير ممنوحة";
        if (!ad.isEnabled()) return "فعّل البلوتوث من إعدادات الجهاز";
        closeSocket();
        String err = "";
        try {
            ad.cancelDiscovery();
            BluetoothDevice dev = ad.getRemoteDevice(addr);
            int devType = dev.getType();
            if (devType != BluetoothDevice.DEVICE_TYPE_LE) {
                for (int attempt = 0; attempt < 3; attempt++) {
                    BluetoothSocket s = null;
                    try {
                        if (attempt == 0) {
                            s = dev.createRfcommSocketToServiceRecord(SPP);
                        } else if (attempt == 1) {
                            s = dev.createInsecureRfcommSocketToServiceRecord(SPP);
                        } else {
                            Method m = dev.getClass().getMethod("createRfcommSocket", new Class[]{int.class});
                            s = (BluetoothSocket) m.invoke(dev, 1);
                        }
                        s.connect();
                        socket = s;
                        out = s.getOutputStream();
                        String n = dev.getName();
                        deviceName = (n != null) ? n : addr;
                        prefs.edit().putString("addr", addr).apply();
                        return "ok";
                    } catch (Exception e) {
                        err = (e.getMessage() == null) ? e.toString() : e.getMessage();
                        try {
                            if (s != null) s.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            String bleRes = connectBle(dev);
            if ("ok".equals(bleRes)) {
                return "ok";
            }
            if (!err.isEmpty()) {
                return "تعذر الاتصال بالطابعة (SPP: " + err + " | BLE: " + bleRes + ")";
            }
            return bleRes;
        } catch (SecurityException e) {
            return "صلاحية البلوتوث غير ممنوحة";
        } catch (IllegalArgumentException e) {
            return "عنوان الطابعة غير صالح";
        }
    }

    private void showPicker() {
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (ad == null) {
            jsStatus("الجهاز لا يدعم البلوتوث");
            return;
        }
        if (!hasBtPermission()) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERM);
            jsStatus("اسمح بصلاحية البلوتوث للمتابعة...");
            return;
        }
        if (!ad.isEnabled()) {
            jsStatus("فعّل البلوتوث من إعدادات الجهاز");
            return;
        }
        Set<BluetoothDevice> bonded = ad.getBondedDevices();
        if (bonded == null || bonded.isEmpty()) {
            jsStatus("لا توجد أجهزة مقترنة. اقرن الطابعة من إعدادات بلوتوث الجهاز أولاً");
            return;
        }
        final ArrayList<BluetoothDevice> list = new ArrayList<>(bonded);
        String[] names = new String[list.size()];
        for (int i = 0; i < names.length; i++) {
            BluetoothDevice d = list.get(i);
            String n = d.getName();
            names[i] = ((n != null && !n.isEmpty()) ? n : "جهاز بدون اسم") + "\n" + d.getAddress();
        }
        new AlertDialog.Builder(this)
                .setTitle("اختر الطابعة")
                .setItems(names, (d, which) -> {
                    final String addr = list.get(which).getAddress();
                    jsStatus("جاري الاتصال...");
                    new Thread(() -> {
                        String r = connectTo(addr);
                        jsStatus("ok".equals(r) ? ("متصل: " + deviceName) : r);
                    }).start();
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    @SuppressWarnings("deprecation")
    private void writeAll(byte[] d) throws IOException {
        if (out != null) {
            int off = 0;
            while (off < d.length) {
                int n = Math.min(1024, d.length - off);
                out.write(d, off, n);
                off += n;
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ignored) {
                }
            }
            out.flush();
            return;
        }

        if (bleGatt != null && bleChar != null) {
            boolean noResp = (bleChar.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
            bleChar.setWriteType(noResp
                    ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);

            int off = 0;
            while (off < d.length) {
                int n = Math.min(bleChunkSize, d.length - off);
                byte[] part = Arrays.copyOfRange(d, off, off + n);
                bleWriteLatch = new CountDownLatch(1);
                bleChar.setValue(part);
                try {
                    if (!bleGatt.writeCharacteristic(bleChar)) {
                        throw new IOException("فشل إرسال حزمة BLE إلى الطابعة");
                    }
                    bleWriteLatch.await(500, TimeUnit.MILLISECONDS);
                    Thread.sleep(12);
                } catch (SecurityException e) {
                    throw new IOException("صلاحية البلوتوث غير ممنوحة");
                } catch (InterruptedException ignored) {
                }
                off += n;
            }
            return;
        }

        throw new IOException("الطابعة غير متصلة");
    }

    /** الجسر المتاح للصفحة باسم AndroidBT. */
    private class Bridge {

        @JavascriptInterface
        public String ensureConnected() {
            if ((socket != null && socket.isConnected() && out != null)
                    || (bleGatt != null && bleChar != null)) {
                return "ok";
            }
            String a = prefs.getString("addr", null);
            if (a == null) return "NO_DEVICE";
            return connectTo(a);
        }

        @JavascriptInterface
        public String deviceName() {
            return deviceName;
        }

        @JavascriptInterface
        public boolean isConnected() {
            return (socket != null && socket.isConnected()) || (bleGatt != null && bleChar != null);
        }

        @JavascriptInterface
        public void choose() {
            runOnUiThread(() -> showPicker());
        }

        @JavascriptInterface
        public void disconnect() {
            closeSocket();
        }

        @JavascriptInterface
        public String send(String b64) {
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                String r = ensureConnected();
                if ("NO_DEVICE".equals(r)) return "اختر الطابعة أولاً";
                if (!"ok".equals(r)) return r;
                try {
                    writeAll(data);
                } catch (IOException e) {
                    String r2 = connectTo(prefs.getString("addr", ""));
                    if (!"ok".equals(r2)) return r2;
                    writeAll(data);
                }
                return "ok";
            } catch (Exception e) {
                return "خطأ بالإرسال: " + e.getMessage();
            }
        }
    }
}
