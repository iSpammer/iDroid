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
            Device device = Device.current(c);
            if (!device.ios() || !device.installed(c)) return;
            File dir = new File(device.home(c), "root/private/var/idroid/android-notifications");
            File file = new File(dir, id);
            try {
                Files.createDirectories(dir.toPath());
                File part = new File(dir, "." + id);
                Files.write(part.toPath(), message.toString().getBytes(StandardCharsets.UTF_8));
                Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Log.w(TAG, "notification not passed on", e);
                return;
            }
            // iOS is not running: it is not to show an old message at its next start.
            if (!Installer.notificationsReady(c, device)) file.delete();
        });
    }
}
