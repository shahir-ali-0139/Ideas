package com.gamesstudio.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native GitHub Release in-app updater for Games Studio.
 * Checks version.json on the rolling "latest-apk" release, guides the user through
 * Android's "Install unknown apps" permission, downloads the APK with progress + SHA-256
 * verification, and launches the native Android package installer for in-place upgrade.
 */
final class AppUpdater {

    private static final String VERSION_JSON_URL =
            "https://github.com/shahir-ali-0139/Ideas/releases/latest/download/version.json";
    private static final String RELEASE_API_URL =
            "https://api.github.com/repos/shahir-ali-0139/Ideas/releases/tags/latest-apk";
    private static final String FALLBACK_APK_URL =
            "https://github.com/shahir-ali-0139/Ideas/releases/latest/download/GamesStudio.apk";
    private static final String UPDATE_DIR_NAME = "updates";
    private static final String UPDATE_APK_NAME = "GamesStudio-update.apk";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    private final Activity activity;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean checking = new AtomicBoolean(false);
    private final AtomicBoolean downloading = new AtomicBoolean(false);
    private final AtomicBoolean downloadCancelled = new AtomicBoolean(false);

    private UpdateInfo pendingInstallUpdate;
    private boolean awaitingInstallPermission = false;
    private File downloadedReadyApk;
    private AlertDialog progressDialog;

    AppUpdater(Activity activity) {
        this.activity = activity;
        cleanupOldDownloads();
    }

    void checkForUpdates(boolean userInitiated) {
        if (downloading.get()) {
            if (userInitiated) {
                Toast.makeText(activity, "Update download already in progress…", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (!checking.compareAndSet(false, true)) {
            return;
        }
        if (userInitiated) {
            Toast.makeText(activity, "Checking for updates…", Toast.LENGTH_SHORT).show();
        }

        executor.execute(() -> {
            try {
                UpdateInfo info = fetchLatestUpdateInfo();
                mainHandler.post(() -> {
                    checking.set(false);
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    if (info == null) {
                        if (userInitiated) {
                            Toast.makeText(activity, "Could not check for updates right now.", Toast.LENGTH_SHORT).show();
                        }
                        return;
                    }
                    if (info.versionCode > BuildConfig.VERSION_CODE) {
                        showUpdateAvailableDialog(info);
                    } else if (userInitiated) {
                        Toast.makeText(
                                activity,
                                "Games Studio v" + BuildConfig.VERSION_NAME + " is up to date!",
                                Toast.LENGTH_SHORT
                        ).show();
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    checking.set(false);
                    if (userInitiated && !activity.isFinishing() && !activity.isDestroyed()) {
                        Toast.makeText(activity, "Update check failed (offline?).", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    void onResume() {
        if (!awaitingInstallPermission) return;
        awaitingInstallPermission = false;
        if (canRequestPackageInstalls()) {
            if (downloadedReadyApk != null && downloadedReadyApk.exists()) {
                launchPackageInstaller(downloadedReadyApk);
            } else if (pendingInstallUpdate != null) {
                UpdateInfo info = pendingInstallUpdate;
                pendingInstallUpdate = null;
                startDownload(info);
            }
        } else {
            pendingInstallUpdate = null;
            Toast.makeText(
                    activity,
                    "Install permission not granted. You can enable it later to update.",
                    Toast.LENGTH_LONG
            ).show();
        }
    }

    void shutdown() {
        downloadCancelled.set(true);
        dismissProgressDialog();
        executor.shutdownNow();
    }

    private UpdateInfo fetchLatestUpdateInfo() {
        try {
            String json = httpGetString(VERSION_JSON_URL);
            if (json != null && !json.isEmpty()) {
                JSONObject obj = new JSONObject(json);
                int code = obj.optInt("versionCode", 0);
                String name = obj.optString("versionName", "1.0." + code);
                String url = obj.optString("apkUrl", FALLBACK_APK_URL);
                long size = obj.optLong("apkSize", -1L);
                String sha256 = obj.optString("sha256", "");
                String notes = obj.optString("notes", "");
                if (code > 0 && isTrustedUrl(url)) {
                    return new UpdateInfo(code, name, url, size, sha256, notes);
                }
            }
        } catch (Exception ignored) {
            // Fall through to GitHub Releases API check.
        }

        try {
            String json = httpGetString(RELEASE_API_URL);
            if (json == null || json.isEmpty()) return null;
            JSONObject obj = new JSONObject(json);
            String title = obj.optString("name", "");
            int code = extractTrailingBuildNumber(title);
            String apkUrl = FALLBACK_APK_URL;
            long size = -1L;
            String sha256 = "";

            JSONArray assets = obj.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) continue;
                    if ("GamesStudio.apk".equalsIgnoreCase(asset.optString("name"))) {
                        apkUrl = asset.optString("browser_download_url", FALLBACK_APK_URL);
                        size = asset.optLong("size", -1L);
                        String digest = asset.optString("digest", "");
                        if (digest.startsWith("sha256:")) {
                            sha256 = digest.substring("sha256:".length());
                        }
                        break;
                    }
                }
            }
            if (code > 0 && isTrustedUrl(apkUrl)) {
                return new UpdateInfo(code, "1.0." + code, apkUrl, size, sha256, title);
            }
        } catch (Exception ignored) {
            // Offline or API rate limited.
        }
        return null;
    }

    private static int extractTrailingBuildNumber(String title) {
        int idx = title.lastIndexOf('#');
        if (idx < 0 || idx + 1 >= title.length()) return 0;
        StringBuilder digits = new StringBuilder();
        for (int i = idx + 1; i < title.length(); i++) {
            char c = title.charAt(i);
            if (Character.isDigit(c)) digits.append(c);
            else break;
        }
        try {
            return digits.length() > 0 ? Integer.parseInt(digits.toString()) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean isTrustedUrl(String url) {
        if (url == null) return false;
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (!"https".equalsIgnoreCase(scheme) || host == null) return false;
        String lower = host.toLowerCase(Locale.US);
        return lower.equals("github.com")
                || lower.equals("api.github.com")
                || lower.endsWith(".githubusercontent.com");
    }

    private void showUpdateAvailableDialog(UpdateInfo info) {
        String sizeText = info.apkSize > 0
                ? String.format(Locale.US, " (%.1f MB)", info.apkSize / (1024.0 * 1024.0))
                : "";
        StringBuilder msg = new StringBuilder();
        msg.append("A new build of Games Studio is available!\n\n")
                .append("Installed: v").append(BuildConfig.VERSION_NAME)
                .append(" (Build #").append(BuildConfig.VERSION_CODE).append(")\n")
                .append("Latest: v").append(info.versionName)
                .append(" (Build #").append(info.versionCode).append(")")
                .append(sizeText);
        if (info.notes != null && !info.notes.trim().isEmpty()) {
            msg.append("\n\n").append(info.notes.trim());
        }

        new AlertDialog.Builder(activity)
                .setTitle("Update Available")
                .setMessage(msg.toString())
                .setCancelable(true)
                .setNegativeButton("Later", null)
                .setPositiveButton("Update Now", (dialog, which) -> beginUpdateFlow(info))
                .show();
    }

    private void beginUpdateFlow(UpdateInfo info) {
        if (!canRequestPackageInstalls()) {
            showInstallPermissionDialog(info, null);
            return;
        }
        startDownload(info);
    }

    private boolean canRequestPackageInstalls() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return activity.getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    private void showInstallPermissionDialog(UpdateInfo info, File readyApk) {
        new AlertDialog.Builder(activity)
                .setTitle("Allow App Updates")
                .setMessage("To install updates directly inside Games Studio, enable \"Install unknown apps\" for Games Studio on the next screen.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open Settings", (dialog, which) -> {
                    pendingInstallUpdate = info;
                    downloadedReadyApk = readyApk;
                    awaitingInstallPermission = true;
                    openUnknownAppSourcesSettings();
                })
                .show();
    }

    private void openUnknownAppSourcesSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())
                );
                activity.startActivity(intent);
            } catch (Exception e) {
                awaitingInstallPermission = false;
                Toast.makeText(activity, "Unable to open install permission settings.", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void startDownload(UpdateInfo info) {
        if (!downloading.compareAndSet(false, true)) return;
        downloadCancelled.set(false);

        int pad = dp(20);
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, pad, pad, dp(12));

        TextView statusText = new TextView(activity);
        statusText.setText("Starting download…");
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusText.setPadding(0, 0, 0, dp(12));

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setIndeterminate(true);

        TextView detailText = new TextView(activity);
        detailText.setGravity(Gravity.END);
        detailText.setTextColor(Color.GRAY);
        detailText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        detailText.setPadding(0, dp(6), 0, 0);

        container.addView(statusText);
        container.addView(progressBar);
        container.addView(detailText);

        progressDialog = new AlertDialog.Builder(activity)
                .setTitle("Downloading v" + info.versionName)
                .setView(container)
                .setCancelable(false)
                .setNegativeButton("Cancel", (d, w) -> downloadCancelled.set(true))
                .create();
        progressDialog.show();

        executor.execute(() -> {
            File targetFile = getUpdateApkFile();
            try {
                File parent = targetFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                if (targetFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    targetFile.delete();
                }

                HttpURLConnection conn = openFollowingRedirects(info.apkUrl);
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                    throw new IllegalStateException("HTTP " + conn.getResponseCode());
                }
                long totalBytes = conn.getContentLengthLong();
                if (totalBytes <= 0 && info.apkSize > 0) {
                    totalBytes = info.apkSize;
                }

                long downloaded = 0L;
                int lastPercent = -1;
                byte[] buffer = new byte[16 * 1024];

                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(targetFile)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (downloadCancelled.get()) {
                            conn.disconnect();
                            //noinspection ResultOfMethodCallIgnored
                            targetFile.delete();
                            mainHandler.post(() -> {
                                downloading.set(false);
                                dismissProgressDialog();
                                Toast.makeText(activity, "Update cancelled.", Toast.LENGTH_SHORT).show();
                            });
                            return;
                        }
                        out.write(buffer, 0, read);
                        downloaded += read;

                        if (totalBytes > 0) {
                            int pct = (int) Math.min(100, (downloaded * 100L) / totalBytes);
                            if (pct != lastPercent) {
                                lastPercent = pct;
                                long dl = downloaded;
                                long tot = totalBytes;
                                mainHandler.post(() -> {
                                    progressBar.setIndeterminate(false);
                                    progressBar.setProgress(pct);
                                    statusText.setText("Downloading update… " + pct + "%");
                                    detailText.setText(String.format(
                                            Locale.US,
                                            "%.2f / %.2f MB",
                                            dl / (1024.0 * 1024.0),
                                            tot / (1024.0 * 1024.0)
                                    ));
                                });
                            }
                        }
                    }
                    out.flush();
                } finally {
                    conn.disconnect();
                }

                if (info.sha256 != null && !info.sha256.trim().isEmpty()) {
                    mainHandler.post(() -> {
                        progressBar.setIndeterminate(true);
                        statusText.setText("Verifying update integrity…");
                    });
                    String actual = sha256Hex(targetFile);
                    if (!info.sha256.trim().equalsIgnoreCase(actual)) {
                        //noinspection ResultOfMethodCallIgnored
                        targetFile.delete();
                        throw new SecurityException("Checksum mismatch");
                    }
                }

                mainHandler.post(() -> {
                    downloading.set(false);
                    dismissProgressDialog();
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    if (!canRequestPackageInstalls()) {
                        showInstallPermissionDialog(info, targetFile);
                    } else {
                        launchPackageInstaller(targetFile);
                    }
                });
            } catch (Exception e) {
                if (targetFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    targetFile.delete();
                }
                mainHandler.post(() -> {
                    downloading.set(false);
                    dismissProgressDialog();
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        Toast.makeText(
                                activity,
                                "Update download failed: " + e.getMessage(),
                                Toast.LENGTH_LONG
                        ).show();
                    }
                });
            }
        });
    }

    private void launchPackageInstaller(File apkFile) {
        try {
            Uri uri = FileProvider.getUriForFile(
                    activity,
                    activity.getPackageName() + ".fileprovider",
                    apkFile
            );
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(activity, "Could not launch installer: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private File getUpdateApkFile() {
        return new File(new File(activity.getCacheDir(), UPDATE_DIR_NAME), UPDATE_APK_NAME);
    }

    private void cleanupOldDownloads() {
        File dir = new File(activity.getCacheDir(), UPDATE_DIR_NAME);
        if (!dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private void dismissProgressDialog() {
        if (progressDialog != null) {
            try {
                if (progressDialog.isShowing()) {
                    progressDialog.dismiss();
                }
            } catch (Exception ignored) {
                // Window already detached
            }
            progressDialog = null;
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                activity.getResources().getDisplayMetrics()
        ));
    }

    private static String httpGetString(String urlStr) throws Exception {
        HttpURLConnection conn = openFollowingRedirects(urlStr);
        try {
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
                return sb.toString();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openFollowingRedirects(String urlStr) throws Exception {
        String current = urlStr;
        for (int redirects = 0; redirects < 6; redirects++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "GamesStudio-Android/" + BuildConfig.VERSION_NAME);
            conn.setRequestProperty("Accept", "application/json, application/vnd.android.package-archive, */*");
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String next = conn.getHeaderField("Location");
                conn.disconnect();
                if (next == null || !isTrustedUrl(next)) {
                    throw new SecurityException("Blocked untrusted redirect");
                }
                current = next;
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("Too many redirects");
    }

    private static String sha256Hex(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static final class UpdateInfo {
        final int versionCode;
        final String versionName;
        final String apkUrl;
        final long apkSize;
        final String sha256;
        final String notes;

        UpdateInfo(int versionCode, String versionName, String apkUrl, long apkSize, String sha256, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.apkSize = apkSize;
            this.sha256 = sha256;
            this.notes = notes;
        }
    }
}
