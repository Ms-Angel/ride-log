package tw.angel.ridelog;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 畫面就是原本的網頁工具（放在 App 裡），藍牙和課表交給 BikeService。 */
public class MainActivity extends Activity {

    WebView web;
    boolean pendingConnect = false;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        BikeService.listener = code -> runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); });
        try {
            InputStream in = getAssets().open("index.html");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            // 固定的網址當作資料的「家」，紀錄才會一直存在 App 裡
            web.loadDataWithBaseURL("https://ride-log.app/", out.toString("UTF-8"), "text/html", "UTF-8", null);
        } catch (Exception e) {
            web.loadData("讀取頁面失敗：" + e.getMessage(), "text/plain; charset=utf-8", "UTF-8");
        }
    }

    @Override protected void onDestroy() {
        BikeService.listener = null;
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }

    // ---------- 權限 ----------
    String[] needed() {
        List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) { p.add(Manifest.permission.BLUETOOTH_SCAN); p.add(Manifest.permission.BLUETOOTH_CONNECT); }
        else p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        List<String> miss = new ArrayList<>();
        for (String x : p) if (checkSelfPermission(x) != PackageManager.PERMISSION_GRANTED) miss.add(x);
        return miss.toArray(new String[0]);
    }

    void startConnect() {
        String[] miss = needed();
        if (miss.length > 0) { pendingConnect = true; requestPermissions(miss, 1); return; }
        Intent i = new Intent(this, BikeService.class).setAction("CONNECT");
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (!pendingConnect) return;
        pendingConnect = false;
        boolean bt = true;
        for (int k = 0; k < perms.length; k++)
            if (!perms[k].equals(Manifest.permission.POST_NOTIFICATIONS) && res[k] != PackageManager.PERMISSION_GRANTED) bt = false;
        if (bt) {
            Intent i = new Intent(this, BikeService.class).setAction("CONNECT");
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        } else {
            web.evaluateJavascript("window.onNative&&onNative({t:'status',s:'error',name:'',msg:'需要「附近的裝置」權限才能連單車'})", null);
        }
    }

    // ---------- 給網頁呼叫的功能 ----------
    class Bridge {
        @JavascriptInterface public void connect() { runOnUiThread(MainActivity.this::startConnect); }

        @JavascriptInterface public void disconnect() {
            runOnUiThread(() -> {
                if (BikeService.inst == null) return;
                Intent i = new Intent(MainActivity.this, BikeService.class).setAction("DISCONNECT");
                startService(i);
            });
        }

        @JavascriptInterface public void startProgram(String json) {
            runOnUiThread(() -> { BikeService s = BikeService.inst; if (s != null) s.startProgram(json); });
        }

        @JavascriptInterface public void stopProgram() {
            runOnUiThread(() -> { BikeService s = BikeService.inst; if (s != null) s.stopProgram(); });
        }

        /** 騎乘中按 − / ＋ 手動調阻力 */
        @JavascriptInterface public void setRes(int level) {
            runOnUiThread(() -> { BikeService s = BikeService.inst; if (s != null && s.connected) s.setRes(level); });
        }

        @JavascriptInterface public String state() {
            BikeService s = BikeService.inst;
            return s == null ? "{}" : s.state();
        }

        @JavascriptInterface public void keepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface public void copy(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("騎乘紀錄", text));
            });
        }

        /** 存到手機的「下載」資料夾，回傳結果文字 */
        @JavascriptInterface public String saveFile(String name, String content) {
            if (Build.VERSION.SDK_INT < 29) return "這支手機版本太舊，請改用「複製備份文字」。";
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                v.put(MediaStore.Downloads.MIME_TYPE, "text/csv");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return "存檔失敗";
                OutputStream o = getContentResolver().openOutputStream(uri);
                o.write(content.getBytes(StandardCharsets.UTF_8));
                o.close();
                return "已存到手機的「下載」資料夾：" + name;
            } catch (Exception e) { return "存檔失敗：" + e.getMessage(); }
        }
    }
}
