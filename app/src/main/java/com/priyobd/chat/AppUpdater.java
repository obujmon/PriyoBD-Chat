package com.priyobd.chat;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * In-app update: checks https://priyobd.com/app/version.json
 *   {"versionCode":8,"versionName":"1.4.0",
 *    "apkUrl":"https://priyobd.com/app/PriyoBD-Chat.apk",
 *    "changelog":"...","sha256":"<optional hex>"}
 * If newer than installed, shows changelog dialog, downloads the
 * APK (verifying sha256 when present) and launches the installer
 * via ApkProvider content URI.
 */
public class AppUpdater {

    private static final String VERSION_URL =
            "https://priyobd.com/app/version.json";
    private static final String DEFAULT_APK_URL =
            "https://priyobd.com/app/PriyoBD-Chat.apk";
    private static boolean checkedThisProcess;

    /** Silent check on app start (once per process). */
    public static void checkOnStart(final Activity activity) {
        if (checkedThisProcess) return;
        checkedThisProcess = true;
        check(activity, false);
    }

    /** Manual check from menu: always reports the result. */
    public static void checkManual(final Activity activity) {
        check(activity, true);
    }

    private static int currentVersionCode(Activity a) {
        try {
            PackageInfo pi = a.getPackageManager()
                    .getPackageInfo(a.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) {
                return (int) pi.getLongVersionCode();
            }
            return pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private static String currentVersionName(Activity a) {
        try {
            return a.getPackageManager()
                    .getPackageInfo(a.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private static void check(final Activity activity,
                              final boolean manual) {
        if (manual) {
            Toast.makeText(activity, "Checking for update…",
                    Toast.LENGTH_SHORT).show();
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String body = httpGet(VERSION_URL);
                    JSONObject json = new JSONObject(body);
                    final int remoteCode = json.optInt("versionCode", 0);
                    final String remoteName =
                            json.optString("versionName", "");
                    String apkUrl = json.optString("apkUrl",
                            DEFAULT_APK_URL);
                    if (apkUrl == null
                            || !apkUrl.startsWith("https://priyobd.com/")) {
                        apkUrl = DEFAULT_APK_URL;
                    }
                    final String url = apkUrl;
                    final String changelog =
                            json.optString("changelog", "");
                    final String sha256 =
                            json.optString("sha256", "").trim().toLowerCase();
                    final int localCode = currentVersionCode(activity);
                    activity.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (activity.isFinishing()) return;
                            if (remoteCode > localCode) {
                                showUpdateDialog(activity, remoteName,
                                        remoteCode, changelog, url, sha256);
                            } else if (manual) {
                                new AlertDialog.Builder(activity)
                                        .setTitle("PriyoBD Chat is up to date")
                                        .setMessage("You have version "
                                                + currentVersionName(activity)
                                                + " (" + localCode + ").")
                                        .setPositiveButton("OK", null)
                                        .show();
                            }
                        }
                    });
                } catch (final Exception e) {
                    if (manual) {
                        activity.runOnUiThread(new Runnable() {
                            @Override public void run() {
                                if (activity.isFinishing()) return;
                                new AlertDialog.Builder(activity)
                                        .setTitle("Update check failed")
                                        .setMessage("Could not check for "
                                                + "update. Please check your "
                                                + "internet connection and "
                                                + "try again.\n\n"
                                                + e.getMessage())
                                        .setPositiveButton("OK", null)
                                        .show();
                            }
                        });
                    }
                    // Silent on start: no dialog when offline etc.
                }
            }
        }, "priyobd-update-check").start();
    }

    private static void showUpdateDialog(final Activity activity,
            final String remoteName, final int remoteCode,
            final String changelog, final String apkUrl,
            final String sha256) {
        String msg = "Version " + remoteName + " (" + remoteCode
                + ") is available. You have "
                + currentVersionName(activity) + " ("
                + currentVersionCode(activity) + ").";
        if (changelog != null && !changelog.trim().isEmpty()) {
            msg += "\n\nWhat's new:\n" + changelog.trim();
        }
        new AlertDialog.Builder(activity)
                .setTitle("Update available")
                .setMessage(msg)
                .setPositiveButton("Download & install",
                        new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    android.content.DialogInterface d, int w) {
                                downloadAndInstall(activity, apkUrl, sha256);
                            }
                        })
                .setNegativeButton("Later", null)
                .show();
    }

    private static void downloadAndInstall(final Activity activity,
            final String apkUrl, final String sha256) {
        // Android 8+: user must allow installs from this app.
        if (Build.VERSION.SDK_INT >= 26
                && !activity.getPackageManager()
                        .canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity)
                    .setTitle("Allow app installs")
                    .setMessage("To update PriyoBD Chat, allow "
                            + "\"Install unknown apps\" for PriyoBD Chat "
                            + "on the next screen, then tap Check for "
                            + "update again.")
                    .setPositiveButton("Open settings",
                            new android.content.DialogInterface.OnClickListener() {
                                @Override public void onClick(
                                        android.content.DialogInterface d,
                                        int w) {
                                    try {
                                        Intent i = new Intent(Settings
                                                .ACTION_MANAGE_UNKNOWN_APP_SOURCES);
                                        i.setData(Uri.parse("package:"
                                                + activity.getPackageName()));
                                        activity.startActivity(i);
                                    } catch (Exception ignored) { }
                                }
                            })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        final ProgressDialog progress = new ProgressDialog(activity);
        progress.setTitle("Downloading update");
        progress.setMessage("PriyoBD Chat…");
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setMax(100);
        progress.setCancelable(false);
        progress.show();

        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    File out = ApkProvider.updateFile(activity);
                    download(apkUrl, out, new ProgressListener() {
                        @Override public void onProgress(final int pct) {
                            activity.runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    progress.setProgress(pct);
                                }
                            });
                        }
                    });
                    if (sha256 != null && !sha256.isEmpty()) {
                        String actual = sha256Hex(out);
                        if (!sha256.equals(actual)) {
                            out.delete();
                            throw new Exception("Downloaded file check "
                                    + "failed (sha256 mismatch). "
                                    + "Please try again.");
                        }
                    }
                    activity.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            progress.dismiss();
                            install(activity);
                        }
                    });
                } catch (final Exception e) {
                    activity.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            progress.dismiss();
                            if (activity.isFinishing()) return;
                            new AlertDialog.Builder(activity)
                                    .setTitle("Update download failed")
                                    .setMessage(String.valueOf(
                                            e.getMessage()))
                                    .setPositiveButton("OK", null)
                                    .show();
                        }
                    });
                }
            }
        }, "priyobd-update-download").start();
    }

    private static void install(Activity activity) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(ApkProvider.updateUri(),
                    "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            // Some installers (Android 11+ package visibility /
            // OEM) only honour the URI grant via ClipData.
            intent.setClipData(android.content.ClipData.newRawUri(
                    "PriyoBD Chat update", ApkProvider.updateUri()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(activity, "Could not open installer: "
                    + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private interface ProgressListener { void onProgress(int pct); }

    private static void download(String url, File out,
                                 ProgressListener listener)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("User-Agent", "PriyoBD-Chat-Android");
        int code = conn.getResponseCode();
        if (code != 200) {
            throw new Exception("Server returned HTTP " + code
                    + " for update download.");
        }
        long total = conn.getContentLength();
        InputStream in = conn.getInputStream();
        FileOutputStream fos = new FileOutputStream(out);
        try {
            byte[] buf = new byte[8192];
            long done = 0;
            int n;
            int lastPct = -1;
            while ((n = in.read(buf)) != -1) {
                fos.write(buf, 0, n);
                done += n;
                if (total > 0 && listener != null) {
                    int pct = (int) (done * 100 / total);
                    if (pct != lastPct) {
                        lastPct = pct;
                        listener.onProgress(pct);
                    }
                }
            }
            fos.flush();
        } finally {
            try { fos.close(); } catch (Exception ignored) { }
            try { in.close(); } catch (Exception ignored) { }
            conn.disconnect();
        }
        if (out.length() == 0) {
            throw new Exception("Downloaded update file is empty.");
        }
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(url).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("User-Agent", "PriyoBD-Chat-Android");
        conn.setRequestProperty("Cache-Control", "no-cache");
        int code = conn.getResponseCode();
        if (code != 200) {
            throw new Exception("Server returned HTTP " + code
                    + " for version check.");
        }
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) sb.append(line);
        reader.close();
        conn.disconnect();
        return sb.toString();
    }

    private static String sha256Hex(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }
}
