package io.github.muddledsoul.hpotracker;

import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * In-app updates from the project's GitHub release.
 *
 * Most updates only change the app's pages. Those are downloaded as one zip, checked against the
 * published SHA-256, unpacked into the app's private folder and served instead of the copy packed
 * in the APK. Nothing is reinstalled and the logged data, which lives in separate storage, is not
 * touched. When the Android shell itself changed, the new APK is downloaded, checked the same way
 * and handed to the system installer, which only accepts it if it is signed with the same key.
 */
final class Updater {

    private static final String BASE = "https://github.com/muddledsoul/HPO-Tracker/releases/download/apk/";
    private static final long MAX_WEB = 80L * 1024 * 1024;
    private static final long MAX_APK = 200L * 1024 * 1024;

    private final MainActivity act;
    private final File root;
    private volatile File active; // null = use the copy packed in the APK
    private volatile int activeBuild;
    private int bundledBuild;
    private volatile JSONObject offer;
    private volatile boolean busy;

    Updater(MainActivity a) {
        act = a;
        root = new File(a.getFilesDir(), "web");
        select();
    }

    private SharedPreferences prefs() {
        return act.getSharedPreferences("hpo_update", 0);
    }

    /** Decide at start-up which copy of the pages to serve. */
    private void select() {
        bundledBuild = bundled();
        activeBuild = bundledBuild;
        SharedPreferences p = prefs();
        int wb = p.getInt("webBuild", 0);
        File dir = new File(root, "b" + wb);
        if (wb > bundledBuild && new File(dir, "index.html").isFile()) {
            int boots = p.getInt("pendingBoots", 0) + 1;
            if (boots > 2) {
                discard(); // it never finished loading: go back to the copy in the APK
            } else {
                p.edit().putInt("pendingBoots", boots).apply();
                active = dir;
                activeBuild = wb;
            }
        } else if (root.exists()) {
            discard(); // the APK is as new or newer
        }
        File[] kids = root.listFiles();
        if (kids != null) {
            for (File k : kids) if (active == null || !k.equals(active)) deleteTree(k);
        }
    }

    private int bundled() {
        try (InputStream in = act.getAssets().open("www/build.json")) {
            return new JSONObject(new String(readAll(in, 1 << 16), StandardCharsets.UTF_8)).optInt("build", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    private void discard() {
        active = null;
        activeBuild = bundledBuild;
        prefs().edit().remove("webBuild").remove("pendingBoots").apply();
        deleteTree(root);
    }

    File activeDir() {
        return active;
    }

    /** The page loaded all the way: the downloaded copy is good. */
    void bootOk() {
        prefs().edit().putInt("pendingBoots", 0).apply();
    }

    void check() {
        if (busy) return;
        busy = true;
        new Thread(() -> {
            try {
                JSONObject u = new JSONObject(new String(fetch(BASE + "update.json"), StandardCharsets.UTF_8));
                int build = u.getInt("build");
                String kind = build <= activeBuild ? "none"
                        : BuildConfig.SHELL_ID.equals(u.optString("shell")) ? "web" : "apk";
                offer = u;
                emit(new JSONObject().put("state", "result").put("kind", kind).put("version", u.optString("version")));
            } catch (Exception e) {
                fail("Could not reach GitHub. Check the connection and try again.");
            } finally {
                busy = false;
            }
        }, "hpo-update-check").start();
    }

    void apply(final String kind) {
        final JSONObject u = offer;
        if (busy) return;
        if (u == null) {
            fail("Check for an update first.");
            return;
        }
        busy = true;
        new Thread(() -> {
            try {
                if ("apk".equals(kind)) applyApk(u);
                else applyWeb(u);
            } catch (Exception e) {
                fail("The update did not download cleanly. Nothing was changed. Try again.");
            } finally {
                busy = false;
            }
        }, "hpo-update-apply").start();
    }

    private void applyWeb(JSONObject u) throws Exception {
        JSONObject w = u.getJSONObject("web");
        int build = u.getInt("build");
        File zip = new File(act.getCacheDir(), "web-update.zip");
        download(BASE + "web.zip", zip, w.getLong("size"), MAX_WEB);
        if (!sha256(zip).equalsIgnoreCase(w.getString("sha256"))) throw new SecurityException("hash");
        File tmp = new File(root, "tmp");
        deleteTree(tmp);
        unzip(zip, tmp);
        zip.delete();
        File info = new File(tmp, "build.json");
        if (!new File(tmp, "index.html").isFile() || !info.isFile()) throw new IllegalStateException("incomplete");
        try (InputStream in = new FileInputStream(info)) {
            if (new JSONObject(new String(readAll(in, 1 << 16), StandardCharsets.UTF_8)).optInt("build", -1) != build) {
                throw new IllegalStateException("mismatch");
            }
        }
        File dst = new File(root, "b" + build);
        deleteTree(dst);
        if (!tmp.renameTo(dst)) throw new IllegalStateException("rename");
        prefs().edit().putInt("webBuild", build).putInt("pendingBoots", 0).commit();
        active = dst;
        activeBuild = build;
        emit(new JSONObject().put("state", "ready").put("kind", "web"));
    }

    private void applyApk(JSONObject u) throws Exception {
        JSONObject a = u.getJSONObject("apk");
        File dir = new File(act.getCacheDir(), "out");
        if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("dir");
        File apk = new File(dir, "HPO-Tracker-update.apk");
        download(BASE + "HPO-Tracker.apk", apk, a.getLong("size"), MAX_APK);
        if (!sha256(apk).equalsIgnoreCase(a.getString("sha256"))) throw new SecurityException("hash");
        emit(new JSONObject().put("state", "install"));
        act.installApk(apk);
    }

    // ---------------------------------------------------------------- plumbing

    private void emit(JSONObject o) {
        MainActivity.js("window.hpoUpdate&&hpoUpdate(" + o + ")");
    }

    private void fail(String msg) {
        try {
            emit(new JSONObject().put("state", "error").put("msg", msg));
        } catch (Exception ignored) {
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setUseCaches(false);
        c.setRequestProperty("Cache-Control", "no-cache");
        c.setRequestProperty("Accept", "application/octet-stream");
        int code = c.getResponseCode();
        if (code != 200) {
            c.disconnect();
            throw new IllegalStateException("http " + code);
        }
        return c;
    }

    private static byte[] fetch(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            return readAll(in, 1 << 20);
        } finally {
            c.disconnect();
        }
    }

    private void download(String url, File to, long size, long max) throws Exception {
        if (size <= 0 || size > max) throw new IllegalStateException("size");
        HttpURLConnection c = open(url);
        long got = 0;
        int lastPct = -1;
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                got += n;
                if (got > size) throw new IllegalStateException("too long");
                out.write(buf, 0, n);
                int pct = (int) (got * 100 / size);
                if (pct >= lastPct + 10) {
                    lastPct = pct;
                    emit(new JSONObject().put("state", "progress").put("pct", pct));
                }
            }
        } finally {
            c.disconnect();
        }
        if (got != size) throw new IllegalStateException("short");
    }

    private static void unzip(File zip, File into) throws Exception {
        if (!into.mkdirs()) throw new IllegalStateException("mkdir");
        String base = into.getCanonicalPath() + File.separator;
        long total = 0;
        int count = 0;
        try (ZipInputStream z = new ZipInputStream(new FileInputStream(zip))) {
            ZipEntry e;
            byte[] buf = new byte[65536];
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                if (++count > 1000) throw new IllegalStateException("too many files");
                File f = new File(into, e.getName()).getCanonicalFile();
                if (!f.getPath().startsWith(base)) throw new SecurityException("path"); // no escaping the folder
                File parent = f.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IllegalStateException("mkdir");
                try (OutputStream out = new FileOutputStream(f)) {
                    int n;
                    while ((n = z.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_WEB) throw new IllegalStateException("too big");
                        out.write(buf, 0, n);
                    }
                }
            }
        }
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static byte[] readAll(InputStream in, int max) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() + n > max) throw new IllegalStateException("too big");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }
}
