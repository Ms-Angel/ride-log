package tw.angel.ridelog;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;

/**
 * 前景服務：負責藍牙連線、接收單車資料、跑課表（換阻力）。
 * 因為是前景服務，切到別的 App 也會繼續運作。
 */
@SuppressLint("MissingPermission")
public class BikeService extends Service {

    static UUID u16(int v) { return UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", v)); }
    static final UUID FTMS = u16(0x1826), BIKE = u16(0x2AD2), CTRL = u16(0x2AD9), CCCD = u16(0x2902);
    static final String CH = "ride";

    interface Listener { void onJs(String js); }
    static volatile Listener listener;
    static volatile BikeService inst;

    Handler h;
    BluetoothAdapter adapter;
    BluetoothGatt gatt;
    BluetoothGattCharacteristic ctrl;
    BluetoothLeScanner scanner;
    boolean manual = false, connected = false, scanning = false;
    String devName = "";
    final LinkedList<Runnable> queue = new LinkedList<>();
    boolean busy = false;

    // 課表
    String progJson = null;
    int[] segSec, segLvl;
    String[] segName;
    boolean progRun = false, vib = true;
    double progT = 0;
    int progIdx = -1, warned = -1;
    // 計時用
    Integer lastEl = null;
    boolean hasEl = false;
    double spd = 0, cad = 0;
    long lastPkt = 0;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        inst = this;
        h = new Handler(Looper.getMainLooper());
        adapter = ((BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CH, "騎乘中", NotificationManager.IMPORTANCE_LOW);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(c);
        }
        h.postDelayed(tick, 1000);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = notif("準備連線單車…");
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(1, n);
        String a = intent == null ? null : intent.getAction();
        if ("CONNECT".equals(a)) { manual = false; connect(); }
        else if ("DISCONNECT".equals(a)) { manual = true; progRun = false; disconnect(); }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (gatt != null) { try { gatt.close(); } catch (Exception ignored) {} gatt = null; }
        inst = null;
        super.onDestroy();
    }

    // ---------- 通知 ----------
    Notification notif(String text) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        return b.setContentTitle("單車騎乘紀錄").setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_compass).setContentIntent(pi).setOngoing(true).build();
    }
    void updateNotif(String text) {
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(1, notif(text));
    }

    // ---------- 傳給網頁 ----------
    void js(String code) { Listener l = listener; if (l != null) l.onJs(code); }
    static String q(String s) { return JSONObject.quote(s == null ? "" : s); }
    void status(String s, String text) {
        js("window.onNative&&onNative({t:'status',s:" + q(s) + ",name:" + q(devName) + ",msg:" + q(text) + "})");
        if (text != null && !progRun) updateNotif(text);
    }

    // ---------- 連線 ----------
    void connect() {
        if (adapter == null || !adapter.isEnabled()) { status("error", "藍牙沒有打開"); return; }
        if (gatt != null && connected) { status("connected", "已連線 " + devName); return; }
        if (gatt != null) { try { gatt.close(); } catch (Exception ignored) {} gatt = null; }
        String addr = getSharedPreferences("bike", MODE_PRIVATE).getString("addr", null);
        if (addr != null) {
            status("connecting", "連線中…");
            BluetoothDevice d = adapter.getRemoteDevice(addr);
            gatt = d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE);
            h.postDelayed(() -> { if (!connected && !manual && !scanning) scan(); }, 10000);
        } else scan();
    }

    void scan() {
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { status("error", "藍牙沒有打開"); return; }
        if (gatt != null) { try { gatt.close(); } catch (Exception ignored) {} gatt = null; }
        scanning = true;
        status("scanning", "尋找單車中…踩幾下讓它醒來");
        List<ScanFilter> f = Collections.singletonList(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(FTMS)).build());
        ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        scanner.startScan(f, st, scanCb);
        h.postDelayed(() -> {
            if (scanning) { stopScan(); if (!manual) status("error", "找不到單車：踩幾下讓它醒來，並確認其他 App 沒有連著它"); }
        }, 20000);
    }

    void stopScan() {
        if (!scanning) return;
        scanning = false;
        try { scanner.stopScan(scanCb); } catch (Exception ignored) {}
    }

    final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            if (!scanning) return;
            stopScan();
            BluetoothDevice d = r.getDevice();
            getSharedPreferences("bike", MODE_PRIVATE).edit().putString("addr", d.getAddress()).apply();
            status("connecting", "找到單車，連線中…");
            gatt = d.connectGatt(BikeService.this, false, cb, BluetoothDevice.TRANSPORT_LE);
        }
    };

    void disconnect() {
        stopScan();
        if (gatt != null) { try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) {} gatt = null; }
        connected = false;
        status("off", "已中斷連線");
        stopForeground(true);
        stopSelf();
    }

    final Runnable reconnect = () -> { if (!manual && !connected) connect(); };

    // ---------- 寫入佇列（藍牙一次只能做一件事） ----------
    void enqueue(Runnable r) { synchronized (queue) { queue.add(r); } if (!busy) next(); }
    void next() {
        Runnable r;
        synchronized (queue) { r = queue.poll(); }
        if (r == null) { busy = false; return; }
        busy = true;
        h.post(r);
        h.postDelayed(watchdog, 3000);
    }
    final Runnable watchdog = () -> { if (busy) next(); };
    void done() { h.removeCallbacks(watchdog); h.post(this::next); }

    @SuppressWarnings("deprecation")
    void enableNotify(BluetoothGattCharacteristic c, boolean indicate) {
        enqueue(() -> {
            if (gatt == null) { done(); return; }
            gatt.setCharacteristicNotification(c, true);
            BluetoothGattDescriptor d = c.getDescriptor(CCCD);
            if (d == null) { done(); return; }
            d.setValue(indicate ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!gatt.writeDescriptor(d)) done();
        });
    }

    @SuppressWarnings("deprecation")
    void writeCtrl(byte[] v) {
        enqueue(() -> {
            if (gatt == null || ctrl == null) { done(); return; }
            ctrl.setValue(v);
            ctrl.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            if (!gatt.writeCharacteristic(ctrl)) done();
        });
    }

    void setRes(int level) {
        level = Math.max(1, Math.min(32, level));
        int v = level * 10;   // 單位 0.1；這台車測試過「阻力 10 → 送 100」有效
        if (v <= 255) writeCtrl(new byte[]{0x04, (byte) v});
        else writeCtrl(new byte[]{0x04, (byte) (v & 0xFF), (byte) ((v >> 8) & 0xFF)});
    }

    final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int st, int ns) {
            h.post(() -> {
                if (ns == BluetoothProfile.STATE_CONNECTED) {
                    connected = true;
                    devName = g.getDevice().getName() == null ? "單車" : g.getDevice().getName();
                    g.discoverServices();
                } else if (ns == BluetoothProfile.STATE_DISCONNECTED) {
                    connected = false;
                    try { g.close(); } catch (Exception ignored) {}
                    if (g == gatt) gatt = null;
                    ctrl = null;
                    synchronized (queue) { queue.clear(); }
                    busy = false;
                    if (!manual) {
                        status("lost", "連線中斷，回來踩一下會自動接上");
                        h.removeCallbacks(reconnect);
                        h.postDelayed(reconnect, 3000);
                    }
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int st) {
            h.post(() -> {
                BluetoothGattService s = g.getService(FTMS);
                if (s == null) { status("error", "這台單車沒有 FTMS 服務"); return; }
                BluetoothGattCharacteristic bike = s.getCharacteristic(BIKE);
                ctrl = s.getCharacteristic(CTRL);
                if (bike != null) enableNotify(bike, false);
                if (ctrl != null) {
                    enableNotify(ctrl, true);
                    writeCtrl(new byte[]{0x00});   // 取得控制權
                    writeCtrl(new byte[]{0x07});   // 開始
                }
                lastEl = null;
                status("connected", "已連線 " + devName);
                if (progRun && progIdx >= 0) setRes(segLvl[progIdx]);
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int st) { done(); }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int st) { done(); }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (!BIKE.equals(c.getUuid())) return;
            byte[] v = c.getValue();
            if (v == null) return;
            final byte[] copy = v.clone();
            h.post(() -> onBikeData(copy));
        }
    };

    // ---------- 解析單車資料（FTMS Indoor Bike Data） ----------
    static int u8(byte[] b, int i) { return b[i] & 0xFF; }
    static int u16le(byte[] b, int i) { return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8); }
    static int s16le(byte[] b, int i) { return (short) u16le(b, i); }

    void onBikeData(byte[] b) {
        try {
            JSONObject o = new JSONObject();
            int f = u16le(b, 0), i = 2;
            Integer el = null;
            if ((f & 1) == 0) { o.put("spd", u16le(b, i) / 100.0); i += 2; }
            if ((f & 2) != 0) i += 2;
            if ((f & 4) != 0) { o.put("cad", u16le(b, i) / 2.0); i += 2; }
            if ((f & 8) != 0) i += 2;
            if ((f & 16) != 0) { o.put("dist", u16le(b, i) | (u8(b, i + 2) << 16)); i += 3; }
            if ((f & 32) != 0) { o.put("res", s16le(b, i)); i += 2; }
            if ((f & 64) != 0) { o.put("pow", s16le(b, i)); i += 2; }
            if ((f & 128) != 0) i += 2;
            if ((f & 256) != 0) { o.put("kcal", u16le(b, i)); i += 5; }
            if ((f & 512) != 0) { o.put("hr", u8(b, i)); i += 1; }
            if ((f & 1024) != 0) i += 1;
            if ((f & 2048) != 0 && i + 1 < b.length) { el = u16le(b, i); o.put("el", el); i += 2; }

            if (o.has("spd")) spd = o.getDouble("spd");
            if (o.has("cad")) cad = o.getDouble("cad");
            lastPkt = System.currentTimeMillis();
            boolean pedal = spd > 0 || cad > 0;
            if (el != null) {
                if (lastEl != null) {
                    int d = el >= lastEl ? el - lastEl : el;
                    if (d > 0 && d < 3600 && pedal) { hasEl = true; if (progRun) progT += d; }
                }
                lastEl = el;
            }
            js("window.onNative&&onNative({t:'data',d:" + o + "})");
        } catch (Exception ignored) {}
    }

    // ---------- 課表 ----------
    void startProgram(String json) {
        try {
            JSONObject p = new JSONObject(json);
            JSONArray a = p.getJSONArray("segs");
            int n = a.length();
            segSec = new int[n]; segLvl = new int[n]; segName = new String[n];
            for (int k = 0; k < n; k++) {
                JSONObject s = a.getJSONObject(k);
                segSec[k] = s.getInt("sec"); segLvl[k] = s.getInt("lvl"); segName[k] = s.optString("name", "");
            }
            vib = p.optBoolean("vib", true);
            progJson = json;
            progT = 0; progIdx = -1; warned = -1; progRun = true;
            h.post(tick);
        } catch (Exception e) { status("error", "課表格式錯誤"); }
    }

    void stopProgram() {
        if (!progRun) return;
        progRun = false; progJson = null;
        setRes(2);
        updateNotif(connected ? "已連線 " + devName : "未連線");
    }

    void buzz(long... pattern) {
        if (!vib) return;
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v == null) return;
            if (pattern.length == 1) v.vibrate(VibrationEffect.createOneShot(pattern[0], VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(VibrationEffect.createWaveform(pattern, -1));
        } catch (Exception ignored) {}
    }

    static String mmss(double s) { int x = (int) Math.ceil(Math.max(0, s)); return String.format("%02d:%02d", x / 60, x % 60); }

    final Runnable tick = new Runnable() {
        @Override public void run() {
            h.removeCallbacks(this);
            h.postDelayed(this, 1000);
            if (!progRun || segSec == null) return;
            // 單車沒送經過時間的話，用手機時間（有踩才算）
            boolean fresh = System.currentTimeMillis() - lastPkt < 3500;
            if (!hasEl && fresh && (spd > 0 || cad > 0)) progT += 1;
            int total = 0; for (int s : segSec) total += s;
            if (progT >= total) {
                progRun = false; progJson = null;
                setRes(2);
                buzz(0, 300, 150, 300);
                updateNotif("課表完成！回到 App 按「結束並儲存」");
                js("window.onNative&&onNative({t:'prog',t2:" + total + ",idx:" + (segSec.length - 1) + ",done:true})");
                return;
            }
            int a = 0, i = 0;
            while (i < segSec.length - 1 && progT >= a + segSec[i]) { a += segSec[i]; i++; }
            if (i != progIdx) {
                if (progIdx >= 0) buzz(600);
                progIdx = i;
                setRes(segLvl[i]);
            }
            double rem = a + segSec[i] - progT;
            if (i < segSec.length - 1 && rem <= 5.5 && warned != i) { warned = i; buzz(300); }
            updateNotif((i + 1) + "/" + segSec.length + " " + segName[i] + "・阻力 " + segLvl[i] + "・本段剩 " + mmss(rem));
            js("window.onNative&&onNative({t:'prog',t2:" + progT + ",idx:" + i + ",done:false})");
        }
    };

    String state() {
        try {
            JSONObject o = new JSONObject();
            o.put("connected", connected);
            o.put("name", devName);
            o.put("progRun", progRun);
            o.put("progT", progT);
            o.put("progIdx", progIdx);
            if (progJson != null) o.put("prog", new JSONObject(progJson));
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }
}
