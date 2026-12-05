package com.apkstudio.shell;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class Main extends Activity {
    static final int REQ_FILE = 11, REQ_NOTIF = 12;
    static final String CHANNEL = "apk_alerts";
    static final String NOTIF_PERMISSION = "android.permission.POST_NOTIFICATIONS";

    WebView web;
    ValueCallback<Uri[]> picker;
    boolean keep = false;
    int nid = 100;

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        setContentView(web, new ViewGroup.LayoutParams(-1, -1));

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        try {
            s.setAllowFileAccessFromFileURLs(true);
            s.setAllowUniversalAccessFromFileURLs(true);
        } catch (Throwable ignored) { }

        web.addJavascriptInterface(new Bridge(), "ApkShell");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                if (url.startsWith("file:") || url.startsWith("http:") || url.startsWith("https:")) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (picker != null) picker.onReceiveValue(null);
                picker = cb;
                try {
                    startActivityForResult(p.createIntent(), REQ_FILE);
                } catch (Exception e) {
                    picker = null;
                    return false;
                }
                return true;
            }
        });

        createChannel();
        web.loadUrl("file:///android_asset/www/index.html");
    }

    // ---- back button: go back in the page, else leave (or hide if running in background mode)
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else if (keep) moveTaskToBack(true);
        else super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_FILE && picker != null) {
            picker.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            picker = null;
        }
        super.onActivityResult(req, res, data);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        if (req == REQ_NOTIF) {
            callJs(results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED);
        }
        super.onRequestPermissionsResult(req, perms, results);
    }

    @Override
    protected void onDestroy() {
        if (!keep && web != null) web.destroy();
        super.onDestroy();
    }

    // ---- helpers
    void callJs(final boolean ok) {
        web.post(() -> web.evaluateJavascript("window.__apkPerm&&window.__apkPerm(" + ok + ")", null));
    }

    boolean hasNotifPermission() {
        return Build.VERSION.SDK_INT < 33 || checkSelfPermission(NOTIF_PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            CharSequence label = getApplicationInfo().loadLabel(getPackageManager());
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, label, NotificationManager.IMPORTANCE_HIGH));
        }
    }

    void post(String title, String body) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Intent open = new Intent(this, Main.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        nb.setSmallIcon(getApplicationInfo().icon)
          .setContentTitle(title)
          .setContentText(body)
          .setAutoCancel(true)
          .setContentIntent(pi);
        if (Build.VERSION.SDK_INT < 26) nb.setPriority(Notification.PRIORITY_HIGH);
        nm.notify(nid++, nb.build());
    }

    // ---- bridge exposed to the page as window.ApkShell
    class Bridge {
        @JavascriptInterface
        public boolean hasPermission() { return hasNotifPermission(); }

        @JavascriptInterface
        public void requestPermission() {
            runOnUiThread(() -> {
                if (hasNotifPermission()) callJs(true);
                else requestPermissions(new String[]{NOTIF_PERMISSION}, REQ_NOTIF);
            });
        }

        @JavascriptInterface
        public void notify(final String title, final String body) {
            runOnUiThread(() -> post(title, body));
        }

        @JavascriptInterface
        public void keepAlive(final boolean on) {
            runOnUiThread(() -> {
                keep = on;
                Intent i = new Intent(Main.this, KeepAlive.class);
                if (on) {
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                    else startService(i);
                } else {
                    stopService(i);
                }
            });
        }

        @JavascriptInterface
        public boolean isKeepAlive() { return keep; }

        @JavascriptInterface
        public void minimize() { runOnUiThread(() -> moveTaskToBack(true)); }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(() -> {
                keep = false;
                stopService(new Intent(Main.this, KeepAlive.class));
                if (Build.VERSION.SDK_INT >= 21) finishAndRemoveTask();
                else finish();
            });
        }
    }
}
