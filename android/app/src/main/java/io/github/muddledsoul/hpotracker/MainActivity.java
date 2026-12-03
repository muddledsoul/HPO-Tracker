package io.github.muddledsoul.hpotracker;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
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
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shell around the HPO Tracker web app.
 *
 * The app's files are packed inside the APK and served to the WebView from a private
 * https address that never leaves the phone, so everything works with no network.
 * Logged data stays in the WebView's own storage inside the app's private folder.
 */
public class MainActivity extends Activity {

    private static final String HOST = WebViewAssetLoader.DEFAULT_DOMAIN; // appassets.androidplatform.net
    private static final String START_URL = "https://" + HOST + "/www/index.html";
    private static final int REQ_FILE = 11;
    private static final int REQ_LOCATION = 12;
    private static final int REQ_RUN = 13;
    private static final int REQ_NOTIFY = 14;

    private static volatile MainActivity current;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;
    private File cameraFile;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;
    private Updater updater;
    private Sound sound;

    /** Run a line of script in the page, from any thread. Used by the run service and the updater. */
    static void js(final String code) {
        final MainActivity a = current;
        if (a == null) return;
        a.runOnUiThread(() -> {
            try {
                if (a.web != null) a.web.evaluateJavascript(code, null);
            } catch (Exception ignored) {
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = this;
        updater = new Updater(this);
        sound = new Sound(this);
        sound.warm();

        // Draw edge to edge on every Android version, then pad the page by the system bars and keyboard.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#E6E9E7"));
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout()
                    | WindowInsetsCompat.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), root);
        bars.setAppearanceLightStatusBars(true);
        bars.setAppearanceLightNavigationBars(true);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true); // lets the page read a photo or backup the user just picked
        s.setSupportMultipleWindows(false);
        s.setTextZoom(100);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        // Keep the page's process at full priority when the screen is off, so a tracked run keeps running.
        web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);

        final WebViewAssetLoader.AssetsPathHandler packed = new WebViewAssetLoader.AssetsPathHandler(this);
        final WebViewAssetLoader assets = new WebViewAssetLoader.Builder()
                .addPathHandler("/www/", path -> serve(packed, path))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assets.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) return false;
                // Anything that is not the app itself (exercise videos, searches) opens in the phone's browser.
                openExternal(u);
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (hasLocation()) {
                    callback.invoke(origin, true, false);
                    return;
                }
                geoOrigin = origin;
                geoCallback = callback;
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                return launchPicker(params);
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this).setMessage(message)
                        .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this).setMessage(message)
                        .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                        .setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                final EditText input = new EditText(MainActivity.this);
                input.setText(defaultValue);
                input.setSelectAllOnFocus(true);
                int pad = Math.round(20 * getResources().getDisplayMetrics().density);
                FrameLayout box = new FrameLayout(MainActivity.this);
                box.setPadding(pad, pad / 2, pad, 0);
                box.addView(input);
                new AlertDialog.Builder(MainActivity.this).setMessage(message).setView(box)
                        .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm(input.getText().toString()))
                        .setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel()).show();
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "HPONative");

        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) {
            web.loadUrl(START_URL);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        web.saveState(outState);
    }

    @Override
    public void onBackPressed() {
        // The app is a single page; Back sends it to the background instead of closing it mid-workout.
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        try {
            stopService(new Intent(this, RunService.class)); // no page left to deliver a run to
        } catch (Exception ignored) {
        }
        if (sound != null) sound.shutdown();
        if (web != null) {
            web.removeJavascriptInterface("HPONative");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- serving the app's pages

    /**
     * Pages come from the newest downloaded update if there is one, otherwise from the copy packed
     * in the APK. Either way the address is the same, so the logged data is the same.
     */
    private WebResourceResponse serve(WebViewAssetLoader.AssetsPathHandler packed, String path) {
        File dir = updater.activeDir();
        if (dir == null) return packed.handle("www/" + path);
        try {
            File f = new File(dir, path).getCanonicalFile();
            if (f.getPath().startsWith(dir.getCanonicalPath() + File.separator) && f.isFile()) {
                Map<String, String> headers = new HashMap<>();
                headers.put("Cache-Control", "no-store");
                String mime = mimeOf(path);
                boolean text = mime.startsWith("text/") || mime.equals("application/json");
                return new WebResourceResponse(mime, text ? "utf-8" : null, 200, "OK", headers, new FileInputStream(f));
            }
        } catch (Exception ignored) {
        }
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                new HashMap<String, String>(), new ByteArrayInputStream(new byte[0]));
    }

    private static String mimeOf(String path) {
        String p = path.toLowerCase(java.util.Locale.US);
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js")) return "text/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    // ---------------------------------------------------------------- updates

    void installApk(File apk) {
        final Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", apk);
        final Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        runOnUiThread(() -> {
            try {
                startActivity(i);
            } catch (Exception e) {
                toast("Could not open the installer");
            }
        });
    }

    // ---------------------------------------------------------------- GPS runs with the screen off

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void beginRun() {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            List<String> ask = new ArrayList<>();
            ask.add(Manifest.permission.ACCESS_FINE_LOCATION);
            ask.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                ask.add(Manifest.permission.POST_NOTIFICATIONS);
            }
            requestPermissions(ask.toArray(new String[0]), REQ_RUN);
            return;
        }
        SharedPreferences p = getSharedPreferences("hpo_run", 0);
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS) && !p.getBoolean("askedNotify", false)) {
            p.edit().putBoolean("askedNotify", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
        }
        startRun();
    }

    private void startRun() {
        try {
            startForegroundService(new Intent(this, RunService.class));
        } catch (Exception e) {
            js("window.hpoFixErr&&hpoFixErr(2)");
            return;
        }
        // Some phones put background apps to sleep. Ask once to be left alone during runs.
        try {
            SharedPreferences p = getSharedPreferences("hpo_run", 0);
            PowerManager pm = getSystemService(PowerManager.class);
            if (!p.getBoolean("askedBattery", false) && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                p.edit().putBoolean("askedBattery", true).apply();
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- location

    private boolean hasLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION && geoCallback != null) {
            geoCallback.invoke(geoOrigin, hasLocation(), false);
            geoCallback = null;
            geoOrigin = null;
        }
        if (requestCode == REQ_RUN) {
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) startRun();
            else js("window.hpoFixErr&&hpoFixErr(1)");
        }
    }

    // ---------------------------------------------------------------- picking photos and backups

    private boolean launchPicker(WebChromeClient.FileChooserParams params) {
        boolean wantsImage = false;
        String[] types = params.getAcceptTypes();
        if (types != null) {
            for (String t : types) {
                if (t != null && t.startsWith("image/")) wantsImage = true;
            }
        }
        Intent camera = wantsImage ? cameraIntent() : null;
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType(wantsImage ? "image/*" : "*/*");
        try {
            if (camera != null && params.isCaptureEnabled()) {
                // The page asked for the camera (morning photos): go straight to it.
                try {
                    startActivityForResult(camera, REQ_FILE);
                    return true;
                } catch (ActivityNotFoundException noCamera) {
                    // fall through to the picker
                }
            }
            Intent chooser = Intent.createChooser(pick, null);
            if (camera != null) chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{camera});
            startActivityForResult(chooser, REQ_FILE);
            return true;
        } catch (ActivityNotFoundException e) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
            toast("No app available to pick a file");
            return true;
        }
    }

    private Intent cameraIntent() {
        try {
            File dir = new File(getCacheDir(), "camera");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) f.delete();
            cameraFile = new File(dir, "photo-" + System.currentTimeMillis() + ".jpg");
            cameraUri = FileProvider.getUriForFile(this, getPackageName() + ".files", cameraFile);
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
            i.setClipData(ClipData.newRawUri("photo", cameraUri));
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return i;
        } catch (Exception e) {
            cameraFile = null;
            cameraUri = null;
            return null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE || fileCallback == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK) {
            if (data != null && data.getClipData() != null && data.getClipData().getItemCount() > 0
                    && data.getData() == null) {
                ClipData clip = data.getClipData();
                result = new Uri[clip.getItemCount()];
                for (int k = 0; k < clip.getItemCount(); k++) result[k] = clip.getItemAt(k).getUri();
            } else if (data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            } else if (cameraFile != null && cameraFile.length() > 0) {
                result = new Uri[]{cameraUri};
            }
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    // ---------------------------------------------------------------- helpers

    private void openExternal(Uri u) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            toast("No app available to open that link");
        }
    }

    private void toast(String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    private static String safeName(String name) {
        String n = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (n.isEmpty() || n.startsWith(".")) n = "file" + n;
        return n.length() > 120 ? n.substring(n.length() - 120) : n;
    }

    /**
     * What the web page can ask the phone to do. The WebView only ever loads the files packed in this
     * APK (every other address is handed to the browser), so nothing else can reach these methods.
     */
    private final class Bridge {
        private final Map<String, File> open = new HashMap<>();
        private final Map<String, String> mimes = new HashMap<>();
        private int next = 1;

        @JavascriptInterface
        public String version() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void keepAwake(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        /** Start receiving a file from the page. Returns a handle, or "" if it could not start. */
        @JavascriptInterface
        public synchronized String begin(String name, String mime) {
            try {
                File dir = new File(getCacheDir(), "out");
                if (!dir.exists() && !dir.mkdirs()) return "";
                if (open.isEmpty()) {
                    File[] old = dir.listFiles();
                    long cutoff = System.currentTimeMillis() - 60L * 60L * 1000L;
                    if (old != null) for (File f : old) if (f.lastModified() < cutoff) f.delete();
                }
                String id = String.valueOf(next++);
                File f = new File(dir, safeName(name));
                if (f.exists()) f.delete();
                open.put(id, f);
                mimes.put(id, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
                return id;
            } catch (Exception e) {
                return "";
            }
        }

        /** Add the next piece (base64). Pieces arrive in order. */
        @JavascriptInterface
        public synchronized boolean append(String id, String base64) {
            File f = open.get(id);
            if (f == null) return false;
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(Base64.decode(base64, Base64.DEFAULT));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** Finish the file. action: "save" to Downloads, "share" to the share sheet, "open" to preview a report. */
        @JavascriptInterface
        public synchronized boolean finish(String id, String action) {
            File f = open.remove(id);
            String mime = mimes.remove(id);
            if (f == null || !f.exists()) return false;
            try {
                if ("share".equals(action)) {
                    Uri uri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", f);
                    Intent send = new Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    send.setClipData(ClipData.newRawUri(f.getName(), uri));
                    runOnUiThread(() -> startActivity(Intent.createChooser(send, null)));
                    return true;
                }
                if ("open".equals(action)) {
                    Intent i = new Intent(MainActivity.this, PreviewActivity.class)
                            .putExtra(PreviewActivity.EXTRA_FILE, f.getAbsolutePath());
                    runOnUiThread(() -> startActivity(i));
                    return true;
                }
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, f.getName());
                v.put(MediaStore.Downloads.MIME_TYPE, mime);
                v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HPO Tracker");
                Uri dest = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (dest == null) return false;
                try (InputStream in = new FileInputStream(f);
                     OutputStream out = getContentResolver().openOutputStream(dest)) {
                    if (out == null) return false;
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                f.delete();
                toast("Saved to Downloads / HPO Tracker");
                return true;
            } catch (Exception e) {
                toast("Could not save the file");
                return false;
            }
        }

        /** Start tracking a run in the background service. Permission prompts, if needed, come first. */
        @JavascriptInterface
        public boolean runStart() {
            runOnUiThread(MainActivity.this::beginRun);
            return true;
        }

        @JavascriptInterface
        public void runStop() {
            runOnUiThread(() -> {
                try {
                    stopService(new Intent(MainActivity.this, RunService.class));
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void runNote(String text) {
            RunService.note(text);
        }

        /** Speak a cue with the phone's voice. False means there is no voice, so the page should beep. */
        @JavascriptInterface
        public boolean say(String text) {
            return sound.say(text);
        }

        @JavascriptInterface
        public void tone(double freq, int ms, int delayMs, double vol) {
            sound.tone(freq, ms, delayMs, vol);
        }

        @JavascriptInterface
        public void bootOk() {
            updater.bootOk();
        }

        @JavascriptInterface
        public void updateCheck() {
            updater.check();
        }

        @JavascriptInterface
        public void updateApply(String kind) {
            updater.apply(kind);
        }

        /** Reload the page after an update was unpacked, so the new copy is the one running. */
        @JavascriptInterface
        public void updateRestart() {
            runOnUiThread(() -> {
                web.clearCache(true);
                web.loadUrl(START_URL);
            });
        }

        @JavascriptInterface
        public void shareText(String title, String text) {
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, text);
            runOnUiThread(() -> startActivity(Intent.createChooser(send, null)));
        }
    }
}
