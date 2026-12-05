package com.apkstudio.shell;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

public class Main extends Activity {
    static final int REQ_FILE = 11, REQ_NOTIF = 12;
    static final String CHANNEL = "apk_alerts";
    static final String NOTIF_PERMISSION = "android.permission.POST_NOTIFICATIONS";

    WebView web;
    ValueCallback<Uri[]> picker;
    boolean keep = false;
    int nid = 100;
    OutputStream saveOut;
    String saveName;
    Uri saveUri;
    File saveFile;
    String saveMime;
    Uri pendingInstall;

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
            public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript("(function(){window.__apkDl=window.__apkDl||{};if(window.__apkDlHook)return;window.__apkDlHook=1;"
                    + "document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[download]'):null;"
                    + "if(a&&a.href)window.__apkDl[a.href]=a.getAttribute('download')||''},true)})()", null);
            }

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

        web.setDownloadListener((url, ua, cd, mime, len) -> handleDownload(url, ua, cd, mime));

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
    protected void onResume() {
        super.onResume();
        if (pendingInstall != null) {
            Uri u = pendingInstall;
            pendingInstall = null;
            if (Build.VERSION.SDK_INT >= 26 && getPackageManager().canRequestPackageInstalls()) launchInstall(u);
        }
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


    // ---- downloads (blob: files are streamed out of the page in chunks and saved to Downloads)
    static String q(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "").replace("\r", "") + "'";
    }

    void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(Main.this, msg, Toast.LENGTH_LONG).show());
    }

    void handleDownload(String url, String ua, String cd, String mime) {
        if (mime == null || mime.length() == 0) mime = "application/octet-stream";
        String name = URLUtil.guessFileName(url, cd, mime);
        if (url.startsWith("blob:")) {
            final String js = "(function(){var N=(window.__apkDl&&window.__apkDl[" + q(url) + "])||" + q(name) + ",M=" + q(mime) + ";"
                + "var x=new XMLHttpRequest();x.open('GET'," + q(url) + ");x.responseType='blob';"
                + "x.onload=function(){var b=x.response,C=524288,o=0;"
                + "try{ApkShell.saveBegin(N,M);"
                + "(function next(){if(o>=b.size){ApkShell.saveEnd(true);return}"
                + "var r=new FileReader();"
                + "r.onload=function(){ApkShell.saveChunk(String(r.result).split(',')[1]);o+=C;next()};"
                + "r.onerror=function(){ApkShell.saveEnd(false)};"
                + "r.readAsDataURL(b.slice(o,o+C))})()"
                + "}catch(e){try{ApkShell.saveEnd(false)}catch(_){}}};"
                + "x.onerror=function(){try{ApkShell.saveEnd(false)}catch(_){}};x.send()})()";
            web.post(() -> web.evaluateJavascript(js, null));
        } else if (url.startsWith("http:") || url.startsWith("https:")) {
            try {
                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                r.setMimeType(mime);
                if (ua != null) r.addRequestHeader("User-Agent", ua);
                r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
                toast("بدأ التنزيل: " + name);
            } catch (Exception e) {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { }
            }
        }
    }

    synchronized void saveBegin(String name, String mime) {
        saveAbort();
        try {
            if (name == null || name.length() == 0) name = "download";
            name = name.replace("/", "_").replace("\\", "_");
            saveName = name;
            saveMime = mime;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                saveUri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                saveOut = getContentResolver().openOutputStream(saveUri);
            } else {
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                dir.mkdirs();
                saveFile = new File(dir, name);
                saveOut = new FileOutputStream(saveFile);
            }
        } catch (Exception e) {
            saveAbort();
            toast("تعذّر حفظ الملف");
        }
    }

    synchronized void saveChunk(String b64) {
        if (saveOut == null) return;
        try {
            saveOut.write(Base64.decode(b64, Base64.DEFAULT));
        } catch (Exception e) {
            saveAbort();
            toast("تعذّر حفظ الملف");
        }
    }

    synchronized void saveEnd(boolean ok) {
        if (saveOut == null) return;
        try {
            saveOut.close();
            saveOut = null;
            if (ok) {
                final Uri done = saveUri;
                final String nm = saveName;
                toast("تم الحفظ في التنزيلات: " + nm);
                saveUri = null;
                saveFile = null;
                if (done != null && nm != null && nm.toLowerCase().endsWith(".apk")) {
                    runOnUiThread(() -> offerInstall(done));
                }
            } else {
                saveAbort();
                toast("تعذّر حفظ الملف");
            }
        } catch (Exception e) {
            saveAbort();
            toast("تعذّر حفظ الملف");
        }
    }

    // ---- open the system installer right after an .apk was saved (needs REQUEST_INSTALL_PACKAGES in the manifest)
    boolean declaresInstall() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_PERMISSIONS);
            if (pi.requestedPermissions != null) {
                for (String p : pi.requestedPermissions) {
                    if ("android.permission.REQUEST_INSTALL_PACKAGES".equals(p)) return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }

    void launchInstall(Uri uri) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("افتح الملف من مجلد التنزيلات لتثبيته");
        }
    }

    void offerInstall(Uri uri) {
        if (Build.VERSION.SDK_INT < 26 || !declaresInstall()) return;
        if (getPackageManager().canRequestPackageInstalls()) {
            launchInstall(uri);
        } else {
            pendingInstall = uri;
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                toast("اسمح لهذا التطبيق بتثبيت التطبيقات ثم ارجع إليه");
            } catch (Exception e) {
                pendingInstall = null;
            }
        }
    }

    synchronized void saveAbort() {
        try { if (saveOut != null) saveOut.close(); } catch (Exception ignored) { }
        saveOut = null;
        try { if (saveUri != null) getContentResolver().delete(saveUri, null, null); } catch (Exception ignored) { }
        try { if (saveFile != null) saveFile.delete(); } catch (Exception ignored) { }
        saveUri = null;
        saveFile = null;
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
                if (on) KeepAlive.reset();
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
        public void saveBegin(String name, String mime) { Main.this.saveBegin(name, mime); }

        @JavascriptInterface
        public void saveChunk(String b64) { Main.this.saveChunk(b64); }

        @JavascriptInterface
        public void saveEnd(boolean ok) { Main.this.saveEnd(ok); }

        // title/text of the background notification; endMs > 0 shows a live countdown until that time (epoch ms)
        @JavascriptInterface
        public void setNotice(final String title, final String text, final long endMs) {
            runOnUiThread(() -> KeepAlive.update(Main.this, title, text, endMs));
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
