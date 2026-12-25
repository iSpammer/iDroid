// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.telecom.TelecomManager;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

/**
 * Android's notifications in iOS's Notification Center: iOS has no push here, so a messenger's
 * Android app can stand in for it. Only the apps the user picks are passed on, and only while
 * iOS runs. Each is a file in iOS's /private/var/idroid/android-notifications, and a byte to
 * the daemon (guest/installer/notification_bridge.h) has it posted as iDroid Assistant's.
 */
public final class NotificationBridge extends NotificationListenerService {
    private static final String TAG = "iDroid", APPS = "notification-apps";
    private static final int TITLE = 200, TEXT = 2000;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** Whether the user gave iDroid Android's notification access. */
    static boolean granted(Context c) {
        String on = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        if (on != null) for (String name : on.split(":")) {
            ComponentName listener = ComponentName.unflattenFromString(name);
            if (listener != null && listener.getPackageName().equals(c.getPackageName())) return true;
        }
        return false;
    }

    static Set<String> chosen(Context c) {
        return new HashSet<>(c.getSharedPreferences("panel", MODE_PRIVATE).getStringSet(APPS, new HashSet<>()));
    }

    static void choose(Context c, String app, boolean on) {
        Set<String> now = chosen(c);
        if (on) now.add(app);
        else now.remove(app);
        c.getSharedPreferences("panel", MODE_PRIVATE).edit().putStringSet(APPS, now).apply();
    }

    /** The launcher's apps other than iDroid: package names by "label\npackage", in the labels' order. */
    static Map<String, String> apps(Context c) {
        PackageManager pm = c.getPackageManager();
        Map<String, String> apps = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo i : pm.queryIntentActivities(launcher, 0)) {
            String name = i.activityInfo.packageName;
            if (!name.equals(c.getPackageName()))
                apps.put(i.activityInfo.applicationInfo.loadLabel(pm) + "\n" + name, name);
        }
        return apps;
    }

    /** Sends iOS a notification of iDroid's own and says how that went: a string's id, and iOS's reason or "". */
    static void test(Context c, BiConsumer<Integer, String> done) {
        Context app = c.getApplicationContext();
        new Thread(() -> {
            Device device = Device.current(app);
            File answer = new File(dir(app, device), ".answer");
            answer.delete();
            int result = R.string.notify_test_off;
            String reason = "";
            try {
                if (pass(app, device, UUID.randomUUID().toString(), new JSONObject().put("test", true).put("app", "iDroid")
                        .put("title", app.getString(R.string.notify_title)).put("body", app.getString(R.string.notify_test_body)))) {
                    result = R.string.notify_test_silent;
                    // iOS may first ask the user whether iDroid Assistant may notify.
                    for (int i = 0; i < 120 && !answer.exists(); i++) Thread.sleep(500);
                    if (answer.exists()) {
                        reason = new String(Files.readAllBytes(answer.toPath()), StandardCharsets.UTF_8);
                        result = reason.isEmpty() ? R.string.notify_test_done : R.string.notify_test_failed;
                    }
                }
            } catch (IOException | JSONException e) {
                Log.w(TAG, "notification test", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            done.accept(result, reason);
        }, "notification-test").start();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        int skipped = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE
                | Notification.FLAG_GROUP_SUMMARY;
        if (!passes(sbn)) return;
        // A ringing call is ongoing too; answered, it is no longer news to iOS.
        boolean call = Notification.CATEGORY_CALL.equals(n.category), rings = call && n.fullScreenIntent != null;
        if ((n.flags & skipped) != 0 && !rings) {
            if (call) onNotificationRemoved(sbn);
            return;
        }
        Bundle extras = n.extras;
        if (extras.getInt(Notification.EXTRA_PROGRESS_MAX) > 0) return;
        String title = text(extras, Notification.EXTRA_TITLE, TITLE);
        String body = text(extras, Notification.EXTRA_TEXT, TEXT);
        if (title.isEmpty() && body.isEmpty()) return;
        try {
            send(sbn, new JSONObject().put("app", label(source(sbn))).put("title", title).put("body", body)
                    .put("quiet", (n.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0));
        } catch (JSONException e) {
            Log.w(TAG, "notification not passed on", e);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (!passes(sbn)) return;
        try {
            send(sbn, new JSONObject().put("remove", true));
        } catch (JSONException e) {
            Log.w(TAG, "notification not withdrawn", e);
        }
    }

    private boolean passes(StatusBarNotification sbn) {
        return !sbn.getPackageName().equals(getPackageName()) && chosen(this).contains(source(sbn));
    }

    /** The app the user knows it by: a call's may come from a part of the phone app that has no icon (Samsung's). */
    private String source(StatusBarNotification sbn) {
        String app = sbn.getPackageName();
        if (!Notification.CATEGORY_CALL.equals(sbn.getNotification().category)
                || getPackageManager().getLaunchIntentForPackage(app) != null) return app;
        String phone = getSystemService(TelecomManager.class).getDefaultDialerPackage();
        return phone != null ? phone : app;
    }

    private String label(String app) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationInfo(app, 0).loadLabel(pm).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return app;
        }
    }

    private static String text(Bundle extras, String key, int limit) {
        CharSequence s = extras.getCharSequence(key);
        if (s == null) return "";
        return s.subSequence(0, Math.min(s.length(), limit)).toString().trim();
    }

    private void send(StatusBarNotification sbn, JSONObject message) {
        // Android's key names the app and its tag: the file takes a name of fixed form. The same
        // key gives the same name, so an update replaces the notification iOS already shows.
        String id = UUID.nameUUIDFromBytes(sbn.getKey().getBytes(StandardCharsets.UTF_8)).toString();
        Context c = getApplicationContext();
        worker.execute(() -> {
            try {
                pass(c, Device.current(c), id, message);
            } catch (IOException e) {
                Log.w(TAG, "notification not passed on", e);
            }
        });
    }

    private static File dir(Context c, Device device) {
        return new File(device.home(c), "root/private/var/idroid/android-notifications");
    }

    /** False when iOS is not running: it is not to show an old message at its next start. */
    private static boolean pass(Context c, Device device, String id, JSONObject message) throws IOException {
        if (!device.ios() || !device.installed(c)) return false;
        File dir = dir(c, device), file = new File(dir, id), part = new File(dir, "." + id);
        Files.createDirectories(dir.toPath());
        Files.write(part.toPath(), message.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
        if (Installer.notificationsReady(c, device)) return true;
        file.delete();
        return false;
    }
}
