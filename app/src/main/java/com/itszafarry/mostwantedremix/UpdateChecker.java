package com.itszafarry.mostwantedremix;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.json.JSONArray;
import org.json.JSONObject;

// Asks GitHub for the newest release of this app, off the main thread: at each launch, handing it over when it is
// newer than the one installed and the player has not skipped it, and from the options menu, where the answer is
// given whatever it is.
final class UpdateChecker {
    // owner/name of the GitHub repository that publishes this port's releases; empty asks nothing
    static final String REPO = "itszafarry/MostWanted-Remix";
    private static final String LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String TAG = "MostWantedUpdate";
    private static final int TIMEOUT_MS = 8000;

    private static final String PREFS = "updates";
    private static final String SKIPPED = "skipped_tag";

    static final class Release {
        String tag;      // v1.2.3
        String name;     // Most Wanted for Android v1.2.3
        String page;     // the release on GitHub
        String apk;      // the APK's download, or null
        String changes;  // the "What's Changed" list as plain text, or ""
    }

    interface Listener {
        // the newer release or null; failed when GitHub could not be asked
        void onResult(Release newer, boolean failed);
    }

    private UpdateChecker() {}

    // manual: asked from the menu, a skipped release counts too; the listener runs on the main thread
    static void check(Context context, boolean manual, Listener listener) {
        if (REPO.isEmpty()) return;
        Context app = context.getApplicationContext();
        SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String installed = installedVersion(app);
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Release newer = null;
            boolean failed = false;
            try {
                Release r = fetch();
                boolean skipped = r != null && !manual && r.tag.equals(prefs.getString(SKIPPED, null));
                if (r != null && !skipped && compare(r.tag, installed) > 0) {
                    Log.i(TAG, "update " + r.tag + " over " + installed);
                    newer = r;
                }
            } catch (Exception e) {
                Log.w(TAG, "no update check: " + e);  // offline, rate limited: try again next launch
                failed = true;
            }
            Release found = newer;
            boolean f = failed;
            main.post(() -> listener.onResult(found, f));
        }, "UpdateCheck").start();
    }

    static void skip(Context context, String tag) {
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(SKIPPED, tag).apply();
    }

    static String installedVersion(Context app) {
        try {
            return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "0";
        }
    }

    private static Release fetch() throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(LATEST).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "MostWanted-Android");
        try {
            int response = c.getResponseCode();

            if (response == 404) return null;

            if (response != 200) {
                throw new Exception("GitHub API HTTP " + response);
            }
            JSONObject j = new JSONObject(read(c.getInputStream()));
            Release r = new Release();
            r.tag = j.getString("tag_name");
            r.name = j.optString("name", r.tag);
            if (r.name.isEmpty()) r.name = r.tag;
            r.page = j.optString("html_url", "https://github.com/" + REPO + "/releases/latest");
            JSONArray assets = j.optJSONArray("assets");
            for (int i = 0; assets != null && i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (a.optString("name").equalsIgnoreCase(
                        "MostWanted-Remix-" + r.tag.replaceFirst("^v", "") + "-release.apk")) {
                    r.apk = a.optString("browser_download_url", null);
                    break;
                }
            }
            r.changes = changes(j.optString("body", ""));
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in) throws Exception {
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0;) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    // GitHub's generated "What's Changed" list, without the authors' links: "* fix: x by @a in https://…" → "• fix: x"
    private static String changes(String body) {
        int at = body.indexOf("## What's Changed");
        if (at < 0) return "";
        StringBuilder sb = new StringBuilder();
        int lines = 0;
        for (String line : body.substring(at).split("\r?\n")) {
            line = line.trim();
            if (line.startsWith("**Full Changelog**") || (line.startsWith("## ") && sb.length() > 0)) break;
            if (!line.startsWith("* ") && !line.startsWith("- ")) continue;
            line = line.substring(2).replaceAll(" by @\\S+ in https://\\S+$", "").replaceAll(" in https://\\S+$", "");
            if (++lines > 10) {
                sb.append("• …\n");
                break;
            }
            sb.append("• ").append(line).append('\n');
        }
        return sb.toString().trim();
    }

    // dotted numbers, "v" and anything after "-" left out: v1.2.10 > 1.2.9, 1.0 == 1.0.0
    static int compare(String a, String b) {
        if (a == null) a = "0";
        if (b == null) b = "0";

        a = a.trim().replaceFirst("^[vV]", "");
        b = b.trim().replaceFirst("^[vV]", "");

        String[] ax = a.split("-", 2);
        String[] bx = b.split("-", 2);

        int[] x = parts(ax[0]);
        int[] y = parts(bx[0]);

        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? x[i] : 0;
            int q = i < y.length ? y[i] : 0;

            if (p != q) return Integer.compare(p, q);
        }

        // Stable release is newer than prerelease
        if (ax.length == 1 && bx.length > 1) return 1;
        if (ax.length > 1 && bx.length == 1) return -1;

        if (ax.length > 1 && bx.length > 1) {
            return ax[1].compareTo(bx[1]);
        }

        return 0;
    }

    private static int[] parts(String v) {
        String[] s = v.split("\\.");
        int[] n = new int[s.length];

        for (int i = 0; i < s.length; i++) {
            try {
                n[i] = Integer.parseInt(s[i]);
            } catch (NumberFormatException e) {
                n[i] = 0;
            }
        }

        return n;
    }

}
