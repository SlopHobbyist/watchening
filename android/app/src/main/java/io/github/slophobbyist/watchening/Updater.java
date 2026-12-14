package io.github.slophobbyist.watchening;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates from GitHub: the newest release tagged android-v<version> (made by
 * .github/workflows/android.yml) that has an APK for this app's CPU type.
 *
 * Checked when the app comes to the front, at most every {@link #EVERY} ms,
 * and from the site's Settings (watchening-app:update). If it's newer, the
 * user picks Install, Later or Skip This Version. Install streams the APK
 * into Android's package installer, which replaces the app in place. Android
 * only does that when the APK is signed with the same key as this app, and
 * the session is limited to our own package name.
 *
 * Android 8+ also wants the user's OK for an app to install apps ("Install
 * unknown apps"). Without it we open that settings page first and carry on
 * when the user comes back.
 */
public final class Updater {
    private static final String TAG = "Watchening";
    private static final String TAG_PREFIX = "android-v";
    private static final long EVERY = 6 * 60 * 60 * 1000L;
    /** How long to wait for the user to come back from "Install unknown apps". */
    private static final long SETTINGS_WAIT = 15 * 60 * 1000L;

    private static final String PREF_CHECKED = "update_checked";
    private static final String PREF_SKIP = "update_skip";
    // the release waiting for the install permission (Android 11 restarts the app when it's granted)
    private static final String PREF_WAIT_URL = "update_wait_url";
    private static final String PREF_WAIT_VERSION = "update_wait_version";
    private static final String PREF_WAIT_SIZE = "update_wait_size";
    private static final String PREF_WAIT_SINCE = "update_wait_since";

    private final Activity mActivity;
    private final SharedPreferences mPrefs;
    /** Checking, asking or downloading: don't start another. */
    private boolean mBusy;

    private static final class Release {
        String version, notes, url;
        int code;
        long size;
    }

    Updater(Activity activity, SharedPreferences prefs) {
        mActivity = activity;
        mPrefs = prefs;
    }

    static boolean enabled() { return !BuildConfig.UPDATE_REPO.isEmpty(); }

    /** From onResume: finish an install that waited for the permission, or (mayCheck) check if it's time. */
    void onResume(boolean mayCheck) {
        if (resumeWaiting()) return;
        if (!mayCheck || !enabled() || mBusy) return;
        long now = System.currentTimeMillis(), last = mPrefs.getLong(PREF_CHECKED, 0);
        if (now - last < EVERY && now >= last) return;
        check(false);
    }

    /** Look for an update. manual: the user asked, so say when there's none or it failed, and ignore Skip. */
    void check(boolean manual) {
        if (!enabled()) {
            if (manual) toast("This build doesn't check for updates.");
            return;
        }
        if (mBusy) return;
        mBusy = true;
        if (manual) toast("Checking for updates…");
        new Thread(() -> {
            Release r = null;
            String error = null;
            try {
                r = latest();
            } catch (IOException | JSONException e) {
                Log.w(TAG, "update check failed", e);
                error = e.getMessage();
            }
            Release found = r;
            String failed = error;
            mActivity.runOnUiThread(() -> {
                mBusy = false;
                // a failure (no network yet after the box wakes) tries again at the next resume
                if (failed == null) mPrefs.edit().putLong(PREF_CHECKED, System.currentTimeMillis()).apply();
                if (gone()) return;
                if (found == null) {
                    if (failed != null && manual) toast("Couldn't check for updates: " + failed);
                    else if (manual) upToDate();
                    return;
                }
                Log.i(TAG, "release " + found.version + " (" + found.code + "), have " + BuildConfig.VERSION_CODE);
                if (found.code <= BuildConfig.VERSION_CODE) {
                    if (manual) upToDate();
                } else if (manual || mPrefs.getInt(PREF_SKIP, 0) != found.code) {
                    offer(found);
                }
            });
        }, "update-check").start();
    }

    private void upToDate() {
        new AlertDialog.Builder(mActivity)
                .setTitle("No update")
                .setMessage("You have the newest Watchening (" + BuildConfig.VERSION_NAME + ").")
                .setPositiveButton("OK", null)
                .show();
    }

    private void offer(Release r) {
        mBusy = true;
        // the release notes, without the install instructions after a --- line (for people on GitHub)
        String notes = r.notes.split("(?m)^-{3,}\\s*$", 2)[0].replace("\r", "").trim();
        if (notes.length() > 700) notes = notes.substring(0, 700).trim() + "…";
        StringBuilder msg = new StringBuilder()
                .append("Watchening ").append(r.version).append(" is out. You have ")
                .append(BuildConfig.VERSION_NAME).append(".");
        if (!notes.isEmpty()) msg.append("\n\n").append(notes);
        if (r.size > 0) msg.append("\n\nDownload: ").append(mb(r.size));
        boolean[] installing = { false };
        new AlertDialog.Builder(mActivity)
                .setTitle("Update available")
                .setMessage(msg)
                .setPositiveButton("Install", (d, w) -> { installing[0] = true; install(r); })
                .setNegativeButton("Later", null)
                .setNeutralButton("Skip This Version", (d, w) -> mPrefs.edit().putInt(PREF_SKIP, r.code).apply())
                .setOnDismissListener(d -> { if (!installing[0]) mBusy = false; })
                .show();
    }

    // ------------------------------------------------------------ GitHub

    /** The newest android-v* release with an APK for us, or null. */
    private Release latest() throws IOException, JSONException {
        HttpURLConnection c = open("https://api.github.com/repos/" + BuildConfig.UPDATE_REPO + "/releases?per_page=30");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        String body;
        try {
            int status = c.getResponseCode();
            if (status != 200) throw new IOException("GitHub answered " + status);
            body = read(c.getInputStream());
        } finally {
            c.disconnect();
        }
        String apk = "watchening-" + abi() + ".apk";
        Release best = null;
        JSONArray all = new JSONArray(body);
        for (int i = 0; i < all.length(); i++) {
            JSONObject rel = all.getJSONObject(i);
            String tag = rel.optString("tag_name");
            if (rel.optBoolean("draft") || rel.optBoolean("prerelease") || !tag.startsWith(TAG_PREFIX)) continue;
            String version = tag.substring(TAG_PREFIX.length());
            int code = code(version);
            if (code <= 0 || (best != null && code <= best.code)) continue;
            JSONArray assets = rel.optJSONArray("assets");
            for (int j = 0; assets != null && j < assets.length(); j++) {
                JSONObject a = assets.getJSONObject(j);
                if (!apk.equals(a.optString("name"))) continue;
                best = new Release();
                best.version = version;
                best.code = code;
                best.notes = rel.optString("body", "");
                best.url = a.getString("browser_download_url");
                best.size = a.optLong("size");
                break;
            }
        }
        return best;
    }

    /** "1.2.3" → 10203, as app/build.gradle.kts does for versionCode. 0 if it isn't a version. */
    static int code(String version) {
        Matcher m = Pattern.compile("(\\d+)\\.(\\d{1,2})(?:\\.(\\d{1,2}))?").matcher(version);
        if (!m.matches()) return 0;
        try {
            return Integer.parseInt(m.group(1)) * 10000 + Integer.parseInt(m.group(2)) * 100
                    + (m.group(3) == null ? 0 : Integer.parseInt(m.group(3)));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The CPU type this copy was built for (not just what the box can run: many 64-bit boxes run the 32-bit APK). */
    private String abi() {
        String dir = new File(mActivity.getApplicationInfo().nativeLibraryDir).getName();
        switch (dir) {
            case "arm": return "armeabi-v7a";
            case "arm64": return "arm64-v8a";
            case "x86_64": return "x86_64";
            case "x86": return "x86";
        }
        String[] abis = Process.is64Bit() ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
        return abis.length > 0 ? abis[0] : Build.SUPPORTED_ABIS[0];
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "WatcheningTV/" + BuildConfig.VERSION_NAME);
        return c;
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = i.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    // ----------------------------------------------------------- install

    private void install(Release r) {
        if (mActivity.getPackageManager().canRequestPackageInstalls()) {
            download(r);
            return;
        }
        mBusy = true;
        boolean[] asked = { false };
        new AlertDialog.Builder(mActivity)
                .setTitle("Allow updates")
                .setMessage("Android needs your OK before Watchening can install its update.\n\n"
                        + "On the next screen, turn on Watchening (\"Allow from this source\"), then press Back.")
                .setPositiveButton("Open Settings", (d, w) -> { asked[0] = true; askPermission(r); })
                .setNegativeButton("Cancel", null)
                .setOnDismissListener(d -> { if (!asked[0]) mBusy = false; })
                .show();
    }

    /** Open "Install unknown apps" for us, or the nearest settings page the box has. */
    private void askPermission(Release r) {
        mPrefs.edit()
                .putString(PREF_WAIT_URL, r.url)
                .putString(PREF_WAIT_VERSION, r.version)
                .putLong(PREF_WAIT_SIZE, r.size)
                .putLong(PREF_WAIT_SINCE, System.currentTimeMillis())
                .apply();
        Intent[] tries = {
                new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + mActivity.getPackageName())),
                new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
                new Intent(Settings.ACTION_SECURITY_SETTINGS),
        };
        for (Intent i : tries) {
            try {
                mActivity.startActivity(i);
                if (i != tries[0]) toast("Find Watchening under Install unknown apps, and allow it");
                return;
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.i(TAG, "no settings page for " + i.getAction());
            }
        }
        clearWaiting();
        mBusy = false;
        new AlertDialog.Builder(mActivity)
                .setTitle("Allow updates")
                .setMessage("This box has no settings page to open for that. Allow Watchening to install unknown apps "
                        + "in the box's own Settings (often under Security, Apps, or Developer options), then try again.")
                .setPositiveButton("OK", null)
                .show();
    }

    private boolean waiting() {
        long since = mPrefs.getLong(PREF_WAIT_SINCE, 0);
        return since != 0 && Math.abs(System.currentTimeMillis() - since) < SETTINGS_WAIT;
    }

    private void clearWaiting() {
        mPrefs.edit().remove(PREF_WAIT_URL).remove(PREF_WAIT_VERSION).remove(PREF_WAIT_SIZE).remove(PREF_WAIT_SINCE).apply();
    }

    /** Back from the settings page (or restarted by it): install if we're now allowed. */
    private boolean resumeWaiting() {
        if (!mPrefs.contains(PREF_WAIT_SINCE)) return false;
        boolean recent = waiting();
        Release r = new Release();
        r.url = mPrefs.getString(PREF_WAIT_URL, null);
        r.version = mPrefs.getString(PREF_WAIT_VERSION, "");
        r.size = mPrefs.getLong(PREF_WAIT_SIZE, 0);
        clearWaiting();
        mBusy = false;
        if (!recent || r.url == null) return false;
        if (mActivity.getPackageManager().canRequestPackageInstalls()) {
            download(r);
        } else {
            toast("Watchening isn't allowed to install apps, so the update wasn't installed.");
        }
        return true;
    }

    /** Stream the APK into a package installer session and commit it; Android takes it from there. */
    private void download(Release r) {
        mBusy = true;
        ProgressBar bar = new ProgressBar(mActivity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(r.size <= 0);
        FrameLayout box = new FrameLayout(mActivity);
        int pad = Math.round(24 * mActivity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(bar);
        boolean[] cancelled = { false };
        AlertDialog d = new AlertDialog.Builder(mActivity)
                .setTitle("Downloading Watchening " + r.version)
                .setMessage("Starting…")
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("Cancel", (x, w) -> cancelled[0] = true)
                .show();

        new Thread(() -> {
            PackageInstaller pi = mActivity.getPackageManager().getPackageInstaller();
            int id = -1;
            boolean committed = false;
            String error = null;
            try {
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(mActivity.getPackageName()); // only ever replaces this app
                if (r.size > 0) params.setSize(r.size);
                if (Build.VERSION.SDK_INT >= 31) {
                    // the user just said Install: once we installed the app, Android may skip asking again
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                }
                id = pi.createSession(params);
                HttpURLConnection c = open(r.url);
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    int status = c.getResponseCode();
                    if (status != 200) throw new IOException("GitHub answered " + status);
                    long total = c.getContentLengthLong() > 0 ? c.getContentLengthLong() : r.size;
                    try (InputStream in = c.getInputStream();
                         OutputStream out = s.openWrite("watchening.apk", 0, total > 0 ? total : -1)) {
                        byte[] buf = new byte[65536];
                        long done = 0, shown = 0;
                        for (int n; (n = in.read(buf)) > 0; ) {
                            if (cancelled[0]) throw new InterruptedIOException("cancelled");
                            out.write(buf, 0, n);
                            done += n;
                            long now = System.currentTimeMillis();
                            if (now - shown > 250) {
                                shown = now;
                                long got = done;
                                mActivity.runOnUiThread(() -> {
                                    if (total > 0) bar.setProgress((int) (got * 1000 / total));
                                    d.setMessage(total > 0 ? mb(got) + " of " + mb(total) : mb(got));
                                });
                            }
                        }
                        if (cancelled[0]) throw new InterruptedIOException("cancelled");
                        s.fsync(out);
                    }
                    Intent done = new Intent(mActivity, Status.class);
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT
                            | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    s.commit(PendingIntent.getBroadcast(mActivity, id, done, flags).getIntentSender());
                    committed = true;
                } finally {
                    c.disconnect();
                }
            } catch (IOException | RuntimeException e) {
                if (!cancelled[0]) Log.w(TAG, "update download failed", e);
                error = e.getMessage();
            }
            if (!committed && id != -1) {
                try { pi.abandonSession(id); } catch (RuntimeException ignored) { }
            }
            boolean ok = committed;
            String failed = error;
            mActivity.runOnUiThread(() -> {
                mBusy = false;
                if (d.isShowing() && !gone()) d.dismiss();
                if (cancelled[0] || gone()) return;
                if (ok) toast("Installing Watchening " + r.version + ". The app closes when it's done: open it again.");
                else new AlertDialog.Builder(mActivity)
                        .setTitle("Update failed")
                        .setMessage("Couldn't download the update" + (failed == null ? "." : ": " + failed))
                        .setPositiveButton("OK", null)
                        .show();
            });
        }, "update-download").start();
    }

    /**
     * The installer's answer. Not exported, so only the installer (through
     * our PendingIntent) can send it.
     */
    public static final class Status extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            Log.i(TAG, "install status " + status + " " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            switch (status) {
                case PackageInstaller.STATUS_PENDING_USER_ACTION: { // Android's "Install this update?" screen
                    Intent confirm = Build.VERSION.SDK_INT >= 33
                            ? i.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                            : legacyIntentExtra(i);
                    if (confirm == null) return;
                    try {
                        ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (ActivityNotFoundException | SecurityException e) {
                        Log.w(TAG, "can't show the install screen", e);
                        Toast.makeText(ctx, "Update not installed: Android wouldn't show its install screen", Toast.LENGTH_LONG).show();
                    }
                    return;
                }
                // Android has replaced us. It won't let an app that isn't on screen open
                // itself (background activity launch), so the user opens it again.
                case PackageInstaller.STATUS_SUCCESS:
                case PackageInstaller.STATUS_FAILURE_ABORTED: // the user said no
                    return;
                default: {
                    String why = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    if (status == PackageInstaller.STATUS_FAILURE_CONFLICT || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) {
                        why = "it's signed with a different key, or isn't for this box. Uninstall Watchening and install the new APK by hand.";
                    } else if (status == PackageInstaller.STATUS_FAILURE_STORAGE) {
                        why = "not enough storage space";
                    }
                    Toast.makeText(ctx, "Update not installed" + (why == null ? "" : ": " + why), Toast.LENGTH_LONG).show();
                }
            }
        }

        @SuppressWarnings("deprecation")
        private static Intent legacyIntentExtra(Intent i) { return i.getParcelableExtra(Intent.EXTRA_INTENT); }
    }

    // ------------------------------------------------------------ helpers

    private boolean gone() { return mActivity.isFinishing() || mActivity.isDestroyed(); }

    private void toast(String s) { Toast.makeText(mActivity, s, Toast.LENGTH_LONG).show(); }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.0f MB", bytes / 1e6);
    }
}
