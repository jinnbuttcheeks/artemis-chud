package com.limelight.utils;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.format.Formatter;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import com.limelight.BuildConfig;
import com.limelight.LimeLog;
import com.limelight.R;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-app updater for artemis-chud release builds: finds the newest chud-v* release on GitHub,
 * shows its version and notes, downloads the APK for this device, checks its SHA-256 against the
 * release's SHA256SUMS.txt and that it is a newer build of this app, then hands it to the Android
 * installer. Android itself refuses an APK signed with a different key than the installed app, so
 * only builds signed with artemis-chud's release key can install over it.
 */
public final class ChudUpdater {
    /** The release app ID; debug and root builds have other IDs and never update themselves. */
    private static final String RELEASE_PACKAGE = "com.limelight.chud";
    private static final long CHECK_EVERY_MS = 6L * 60 * 60 * 1000;
    private static final long MAX_TEXT_BYTES = 1024 * 1024;
    private static final long MAX_APK_BYTES = 512L * 1024 * 1024;
    private static final String PREFS = "chud_updater";
    private static final String PREF_LAST_CHECK = "last_check";
    private static final String UPDATE_DIR = "chud-updates";
    private static final String APK_FILE = "artemis-chud-update.apk";

    private static final AtomicBoolean busy = new AtomicBoolean(false);

    private ChudUpdater() {
    }

    public static boolean isEnabled(Context context) {
        return BuildConfig.CHUD_UPDATER && RELEASE_PACKAGE.equals(context.getPackageName());
    }

    /** Automatic check at launch, at most every six hours; quiet unless an update is found. */
    public static void checkOnLaunch(Activity activity) {
        if (!isEnabled(activity)) {
            return;
        }
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long last = prefs.getLong(PREF_LAST_CHECK, 0);
        long now = System.currentTimeMillis();
        if (now >= last && now - last < CHECK_EVERY_MS) {
            return;
        }
        check(activity, false);
    }

    /** Manual check from Settings: reports "up to date" and errors too. */
    public static void checkNow(Context context) {
        Activity activity = findActivity(context);
        if (activity == null) {
            return;
        }
        if (!isEnabled(activity)) {
            Toast.makeText(activity, R.string.chud_update_release_only, Toast.LENGTH_LONG).show();
            return;
        }
        check(activity, true);
    }

    private static void check(final Activity activity, final boolean manual) {
        if (!busy.compareAndSet(false, true)) {
            if (manual) {
                Toast.makeText(activity, R.string.chud_update_busy, Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (manual) {
            Toast.makeText(activity, R.string.chud_update_checking, Toast.LENGTH_SHORT).show();
        }
        final Context app = activity.getApplicationContext();
        new Thread(() -> {
            try {
                ChudReleases.Candidate release = ChudReleases.pickRelease(fetchText(ChudReleases.RELEASES_API, true));
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putLong(PREF_LAST_CHECK, System.currentTimeMillis()).apply();
                ChudReleases.Update update = release == null ? null
                        : ChudReleases.readUpdate(fetchText(release.updateJsonUrl, false), Build.SUPPORTED_ABIS);
                long installed = installedVersionCode(app);
                if (release == null || update == null || update.versionCode <= installed) {
                    busy.set(false);
                    if (manual) {
                        ui(activity, () -> Toast.makeText(activity, R.string.chud_update_none, Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                busy.set(false);
                ui(activity, () -> offer(activity, release, update));
            } catch (Exception e) {
                busy.set(false);
                LimeLog.warning("Update check failed: " + e);
                if (manual) {
                    ui(activity, () -> Toast.makeText(activity,
                            activity.getString(R.string.chud_update_failed, String.valueOf(e.getMessage())),
                            Toast.LENGTH_LONG).show());
                }
            }
        }).start();
    }

    private static void offer(final Activity activity, final ChudReleases.Candidate release, final ChudReleases.Update update) {
        String notes = release.notes.isEmpty() ? activity.getString(R.string.chud_update_no_notes) : release.notes;
        if (notes.length() > 3000) {
            notes = notes.substring(0, 3000) + "…";
        }
        long size = release.assetSize(update.apkName);
        StringBuilder message = new StringBuilder();
        message.append(activity.getString(R.string.chud_update_versions, currentVersionName(activity), update.versionName));
        if (size > 0) {
            message.append('\n').append(activity.getString(R.string.chud_update_size, Formatter.formatShortFileSize(activity, size)));
        }
        message.append("\n\n").append(notes);

        new AlertDialog.Builder(activity)
                .setTitle(R.string.chud_update_available)
                .setMessage(message.toString())
                .setPositiveButton(R.string.chud_update_install, (d, w) -> download(activity, release, update))
                .setNegativeButton(R.string.chud_update_later, null)
                .show();
    }

    private static void download(final Activity activity, final ChudReleases.Candidate release, final ChudReleases.Update update) {
        final String apkUrl = release.assetUrl(update.apkName);
        if (apkUrl == null) {
            Toast.makeText(activity, R.string.chud_update_bad_link, Toast.LENGTH_LONG).show();
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            Toast.makeText(activity, R.string.chud_update_busy, Toast.LENGTH_SHORT).show();
            return;
        }

        final ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(true);
        int pad = (int) (24 * activity.getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad / 2, pad, pad / 2);
        final AlertDialog progress = new AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.chud_update_downloading, update.versionName))
                .setView(bar)
                .setCancelable(false)
                .show();

        final Context app = activity.getApplicationContext();
        new Thread(() -> {
            try {
                String expected = ChudReleases.checksumFor(fetchText(release.checksumsUrl, false), update.apkName);
                if (expected == null) {
                    throw new IOException(app.getString(R.string.chud_update_no_checksum));
                }
                File apk = updateFile(app);
                downloadTo(apkUrl, apk, percent -> ui(activity, () -> {
                    bar.setIndeterminate(false);
                    bar.setProgress(percent);
                }));
                String actual = sha256(apk);
                if (!expected.equals(actual)) {
                    //noinspection ResultOfMethodCallIgnored
                    apk.delete();
                    throw new IOException(app.getString(R.string.chud_update_checksum_mismatch));
                }
                verifyPackage(app, apk);
                ui(activity, () -> {
                    dismiss(progress);
                    install(activity, apk);
                });
            } catch (Exception e) {
                LimeLog.warning("Update download failed: " + e);
                ui(activity, () -> {
                    dismiss(progress);
                    new AlertDialog.Builder(activity)
                            .setTitle(R.string.chud_update_error_title)
                            .setMessage(String.valueOf(e.getMessage()))
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                });
            } finally {
                busy.set(false);
            }
        }).start();
    }

    /** Opens the installer, or first asks the user to allow installs from this app. */
    private static void install(final Activity activity, final File apk) {
        if (canInstall(activity)) {
            launchInstaller(activity, apk);
            return;
        }
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.chud_update_allow_title)
                .setMessage(R.string.chud_update_allow_message)
                .setNeutralButton(R.string.chud_update_allow_open, null)
                .setPositiveButton(R.string.chud_update_install, null)
                .setNegativeButton(R.string.chud_update_later, null)
                .show();
        // Neutral and positive keep the dialog open, so the user can come back from Settings and install.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> openInstallSettings(activity));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (canInstall(activity)) {
                dialog.dismiss();
                launchInstaller(activity, apk);
            } else {
                Toast.makeText(activity, R.string.chud_update_allow_still_off, Toast.LENGTH_LONG).show();
            }
        });
    }

    private static void launchInstaller(Activity activity, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            LimeLog.warning("Couldn't open the installer: " + e);
            Toast.makeText(activity, activity.getString(R.string.chud_update_failed, String.valueOf(e.getMessage())),
                    Toast.LENGTH_LONG).show();
        }
    }

    private static boolean canInstall(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.getPackageManager().canRequestPackageInstalls();
    }

    private static void openInstallSettings(Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        // Not every device has every settings screen: some Android TV and Google TV builds
        // lack the per-app page or the security page. Try each in turn, and if none opens,
        // tell the user where to find the switch instead of crashing.
        Intent[] screens = {
                new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())),
                new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
                new Intent(Settings.ACTION_SECURITY_SETTINGS),
                new Intent(Settings.ACTION_SETTINGS),
        };
        for (Intent screen : screens) {
            try {
                activity.startActivity(screen);
                return;
            } catch (Exception e) {
                LimeLog.warning("Couldn't open " + screen.getAction() + ": " + e);
            }
        }
        Toast.makeText(activity, R.string.chud_update_allow_manual, Toast.LENGTH_LONG).show();
    }

    private static void verifyPackage(Context context, File apk) throws IOException {
        PackageManager pm = context.getPackageManager();
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        if (archive == null) {
            throw new IOException(context.getString(R.string.chud_update_not_apk));
        }
        if (!context.getPackageName().equals(archive.packageName)) {
            throw new IOException(context.getString(R.string.chud_update_wrong_app));
        }
        if (versionCode(archive) <= installedVersionCode(context)) {
            throw new IOException(context.getString(R.string.chud_update_not_newer));
        }
    }

    private static File updateFile(Context context) {
        // The app's FileProvider shares the whole cache folder (res/xml/provider_file_paths.xml).
        File dir = new File(context.getCacheDir(), UPDATE_DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            LimeLog.warning("Couldn't make " + dir);
        }
        return new File(dir, APK_FILE);
    }

    interface Progress {
        void percent(int percent);
    }

    private static HttpURLConnection open(String start, boolean api) throws IOException {
        String location = start;
        for (int hop = 0; hop < 6; hop++) {
            URL url = new URL(location);
            if (!"https".equals(url.getProtocol())) {
                throw new IOException("Download left HTTPS");
            }
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setRequestProperty("User-Agent", "artemis-chud-updater");
            connection.setRequestProperty("Accept", api ? "application/vnd.github+json" : "application/octet-stream");
            int code = connection.getResponseCode();
            if (code >= 300 && code < 400) {
                String header = connection.getHeaderField("Location");
                connection.disconnect();
                if (header == null) {
                    throw new IOException("Redirect without a location");
                }
                location = new URL(url, header).toString();
                continue;
            }
            if (code != 200) {
                connection.disconnect();
                throw new IOException("HTTP " + code);
            }
            return connection;
        }
        throw new IOException("Too many redirects");
    }

    private static String fetchText(String url, boolean api) throws IOException {
        HttpURLConnection connection = open(url, api);
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                if (out.size() > MAX_TEXT_BYTES) {
                    throw new IOException("Response too large");
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }

    private static void downloadTo(String url, File target, Progress progress) throws IOException {
        HttpURLConnection connection = open(url, false);
        long total = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                ? connection.getContentLengthLong() : connection.getContentLength();
        File partial = new File(target.getParentFile(), target.getName() + ".part");
        try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(partial)) {
            byte[] buffer = new byte[64 * 1024];
            long done = 0;
            int last = -1;
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                done += read;
                if (done > MAX_APK_BYTES) {
                    throw new IOException("Download too large");
                }
                if (total > 0) {
                    int percent = (int) (done * 100 / total);
                    if (percent != last) {
                        last = percent;
                        progress.percent(percent);
                    }
                }
            }
        } finally {
            connection.disconnect();
        }
        if (target.exists() && !target.delete()) {
            throw new IOException("Couldn't replace the old download");
        }
        if (!partial.renameTo(target)) {
            throw new IOException("Couldn't save the download");
        }
    }

    private static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                md.update(buffer, 0, read);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) {
            hex.append(String.format(Locale.ROOT, "%02x", b));
        }
        return hex.toString();
    }

    private static long installedVersionCode(Context context) {
        try {
            return versionCode(context.getPackageManager().getPackageInfo(context.getPackageName(), 0));
        } catch (PackageManager.NameNotFoundException e) {
            return Long.MAX_VALUE;
        }
    }

    private static String currentVersionName(Context context) {
        try {
            String name = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
            return name == null ? "?" : name;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    @SuppressWarnings("deprecation")
    private static long versionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
    }

    private static void ui(Activity activity, Runnable action) {
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing() && !(Build.VERSION.SDK_INT >= 17 && activity.isDestroyed())) {
                action.run();
            }
        });
    }

    private static void dismiss(AlertDialog dialog) {
        try {
            dialog.dismiss();
        } catch (Exception ignored) {
        }
    }

    private static Activity findActivity(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) {
                return (Activity) context;
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }
}
